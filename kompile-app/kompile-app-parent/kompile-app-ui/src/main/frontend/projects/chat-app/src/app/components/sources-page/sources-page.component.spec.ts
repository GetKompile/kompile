/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
import { HttpClientTestingModule, HttpTestingController } from '@angular/common/http/testing';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { NoopAnimationsModule } from '@angular/platform-browser/animations';
import { ActivatedRoute, convertToParamMap } from '@angular/router';
import { BehaviorSubject } from 'rxjs';
import { SourcesPageComponent } from './sources-page.component';
import { PeerListenerStatus } from './sources-page.service';

describe('SourcesPageComponent', () => {
  let fixture: ComponentFixture<SourcesPageComponent>;
  let component: SourcesPageComponent;
  let http: HttpTestingController;

  beforeEach(async () => {
    await TestBed.configureTestingModule({
      imports: [SourcesPageComponent, HttpClientTestingModule, NoopAnimationsModule]
    }).compileComponents();

    fixture = TestBed.createComponent(SourcesPageComponent);
    component = fixture.componentInstance;
    http = TestBed.inject(HttpTestingController);
  });

  afterEach(() => {
    fixture.destroy();
    http.verify();
  });

  function flushInitialLoad(): void {
    fixture.detectChanges();
    http.expectOne('/api/agents/chat/sources').flush({
      ok: true,
      configuredCount: 1,
      discoveredUnattachedCount: 1,
      sources: [{
        name: 'blob-team',
        enabled: true,
        type: 'blob-store',
        ref: 'team-r2',
        mode: 'read-write',
        priority: 100,
        autoIncludeInSearch: true,
        components: ['memories', 'transcripts', 'skills']
      }],
      discovered: [{
        suggestedName: 'peer-gpu',
        type: 'peer',
        ref: 'gpu',
        mode: 'read-write',
        detail: 'TLS peer gpu',
        alreadyAttached: false,
        components: ['memories', 'transcripts']
      }]
    });
    http.expectOne('/api/agents/chat/sources/peers').flush({
      ok: true,
      localIdentityInitialized: true,
      localFingerprint: 'deadbeef1234',
      localTokenFile: '/home/u/.kompile/peer/identity/token',
      peers: [{ name: 'gpu', address: 'tls://10.0.0.5:7337' }]
    });
    http.expectOne('/api/agents/chat/sources/peers/listener').flush({
      ok: true,
      listening: false,
      localIdentityInitialized: true
    });
    http.expectOne('/api/agents/chat/sources/blob-stores').flush({
      ok: true,
      count: 1,
      stores: [{ name: 'team-r2', enabled: true, provider: 's3', readOnly: false, endpoint: 'https://r2.example' }]
    });
    fixture.detectChanges();
  }

  it('loads sources, discovered backends, peers, and blob stores on init', () => {
    flushInitialLoad();
    expect(component.sources.length).toBe(1);
    expect(component.discovered.length).toBe(1);
    expect(component.peers?.length).toBe(1);
    expect(component.localFingerprint).toBe('deadbeef1234');
    // A broadcasting (or not yet started) listener is paired via discovery; only a private listener
    // needs the fingerprint and token file in the command.
    expect(component.localPeerPairingCommand).toBe('kompile peer add <name> --address tls://<this-host>:7337 --yes');
    component.peerListener = { ok: true, listening: true, port: 7447, broadcast: false } as PeerListenerStatus;
    expect(component.localPeerPairingCommand).toContain('tls://<this-host>:7447 --fingerprint deadbeef1234 --token-file');
    component.peerListener = null;
    expect(component.blobStores.length).toBe(1);
    expect(component.browseSource).toBe('blob-team');
  });

  it('browses items with pagination, reads content, and pulls a component into local home', () => {
    flushInitialLoad();

    component.loadBrowseItems();
    http.expectOne('/api/agents/chat/sources/blob-team/items?component=memories&offset=0&limit=100').flush({
      ok: true,
      source: 'blob-team',
      sourceType: 'blob-store',
      component: 'memories',
      count: 1,
      totalCount: 150,
      offset: 0,
      limit: 100,
      hasMore: true,
      items: [{ path: 'rule.md', size: 42 }]
    });
    expect(component.browseItems.length).toBe(1);
    expect(component.browseTotalCount).toBe(150);
    expect(component.browseHasMore).toBeTrue();

    component.nextBrowsePage();
    http.expectOne('/api/agents/chat/sources/blob-team/items?component=memories&offset=100&limit=100').flush({
      ok: true,
      source: 'blob-team',
      sourceType: 'blob-store',
      component: 'memories',
      count: 1,
      totalCount: 150,
      offset: 100,
      limit: 100,
      hasMore: false,
      items: [{ path: 'rule2.md', size: 12 }]
    });
    expect(component.browseOffset).toBe(100);
    expect(component.browseHasMore).toBeFalse();

    component.readItem('rule.md');
    http.expectOne('/api/agents/chat/sources/blob-team/read?component=memories&path=rule.md&offset=1&limit=200').flush({
      ok: true,
      source: 'blob-team',
      sourceType: 'blob-store',
      component: 'memories',
      path: 'rule.md',
      offset: 1,
      returnedLines: 2,
      totalLines: 2,
      truncated: false,
      content: '# Rule\nUse sources'
    });
    expect(component.selectedItem?.content).toContain('Use sources');

    component.pullItems('blob-team', ['memories'], ['rule.md'], true);
    const pullReq = http.expectOne('/api/agents/chat/sources/blob-team/pull');
    expect(pullReq.request.body).toEqual({ components: ['memories'], paths: ['rule.md'], apply: true });
    pullReq.flush({ ok: true, direction: 'pull', source: 'blob-team', dryRun: false, itemCount: 1, items: [] });
    expect(component.lastTransfer?.itemCount).toBe(1);
  });

  it('runs federated search and pairs a new TLS peer', () => {
    flushInitialLoad();

    component.searchQuery = 'quantum';
    component.runSearch();
    const searchReq = http.expectOne(r => r.url === '/api/agents/chat/sources/search' && r.params.get('query') === 'quantum');
    searchReq.flush({
      ok: true,
      query: 'quantum',
      hitCount: 1,
      sourcesQueried: ['local', 'blob-team'],
      hits: [{ source: 'blob-team', sourceType: 'blob-store', component: 'memories', path: 'rule.md', title: 'Rule', snippet: 'quantum', line: 1, score: 1.5 }]
    });
    expect(component.searchResult?.hitCount).toBe(1);

    component.peerName = 'box2';
    component.peerAddress = 'tls://10.0.0.9:7337';
    component.peerFingerprint = 'abcd';
    component.peerTokenFile = '/home/u/.kompile/peer/box2.token';
    component.peerAutoAttach = true;
    component.connectPeer();
    const addReq = http.expectOne('/api/agents/chat/sources/peers');
    expect(addReq.request.method).toBe('POST');
    expect(addReq.request.body.autoAttachSource).toBeTrue();
    addReq.flush({ ok: true });
    // connectPeer triggers refreshAll()
    http.expectOne('/api/agents/chat/sources').flush({ ok: true, configuredCount: 1, discoveredUnattachedCount: 0, sources: [], discovered: [] });
    http.expectOne('/api/agents/chat/sources/peers').flush({ ok: true, localIdentityInitialized: true, peers: [] });
    http.expectOne('/api/agents/chat/sources/peers/listener').flush({ ok: true, listening: false, localIdentityInitialized: true });
    http.expectOne('/api/agents/chat/sources/blob-stores').flush({ ok: true, count: 0, stores: [] });
  });

  it('starts and stops the local TLS peer listener and updates pairing command port', () => {
    flushInitialLoad();

    component.listenerBind = '0.0.0.0';
    component.listenerPort = 7447;
    component.listenerAllowArtifacts = true;
    component.startPeerListener();

    const startReq = http.expectOne('/api/agents/chat/sources/peers/listener/start');
    expect(startReq.request.method).toBe('POST');
    expect(startReq.request.body.bind).toBe('0.0.0.0');
    expect(startReq.request.body.port).toBe(7447);
    expect(startReq.request.body.allowArtifacts).toBeTrue();
    startReq.flush({
      ok: true,
      listening: true,
      pid: 9876,
      bind: '0.0.0.0',
      port: 7447,
      components: ['skills', 'memories', 'roles', 'transcripts'],
      allowSearch: true,
      allowArtifacts: true,
      localIdentityInitialized: true,
      localFingerprint: 'deadbeef1234',
      logTail: 'Peer listener started'
    });
    expect(component.peerListener?.listening).toBeTrue();
    expect(component.localPeerPairingCommand).toContain(':7447');

    component.stopPeerListener();
    const stopReq = http.expectOne('/api/agents/chat/sources/peers/listener/stop');
    expect(stopReq.request.method).toBe('POST');
    stopReq.flush({ ok: true, listening: false, stopped: true, note: 'Stopped peer listener (PID 9876).' });
    expect(component.peerListener?.listening).toBeFalse();
  });

  it('probes paired peer reachability automatically when opening the Peers & Stores tab', () => {
    component.autoRefresh = false;
    flushInitialLoad();

    component.onTabChange(3);
    const statusReq = http.expectOne('/api/agents/chat/sources/peers/gpu/status');
    statusReq.flush({ ok: true });
    expect(component.peerStatusMap['gpu']?.ok).toBeTrue();
  });

  it('scans LAN peers and connects with 1-click without requiring manual fingerprint or tokenFile', () => {
    component.autoRefresh = false;
    flushInitialLoad();

    component.scanLanPeers(false);
    const discReq = http.expectOne('/api/agents/chat/sources/peers/discover?timeoutMs=1200');
    discReq.flush({
      ok: true,
      count: 1,
      discovered: [{
        suggestedName: 'bazzite',
        hostname: 'bazzite',
        host: '192.168.1.42',
        port: 7337,
        address: 'tls://192.168.1.42:7337',
        alreadyPaired: false,
        components: ['skills', 'memories']
      }]
    });
    expect(component.discoveredPeers.length).toBe(1);

    component.connectDiscoveredPeer(component.discoveredPeers[0]);
    const addReq = http.expectOne('/api/agents/chat/sources/peers');
    expect(addReq.request.method).toBe('POST');
    expect(addReq.request.body).toEqual({
      name: 'bazzite',
      address: 'tls://192.168.1.42:7337',
      autoAttachSource: true
    });
    addReq.flush({ ok: true, autoDiscovered: true });

    // refreshAll + silent re-scan
    http.expectOne('/api/agents/chat/sources').flush({ ok: true, configuredCount: 1, discoveredUnattachedCount: 0, sources: [], discovered: [] });
    http.expectOne('/api/agents/chat/sources/peers').flush({ ok: true, localIdentityInitialized: true, peers: [] });
    http.expectOne('/api/agents/chat/sources/peers/listener').flush({ ok: true, listening: false, localIdentityInitialized: true });
    http.expectOne('/api/agents/chat/sources/blob-stores').flush({ ok: true, count: 0, stores: [] });
    http.expectOne('/api/agents/chat/sources/peers/discover?timeoutMs=1200').flush({ ok: true, count: 1, discovered: [] });
  });

  it('inspects peer backend capabilities and pulls/pushes native runtime and plugins', () => {
    component.autoRefresh = false;
    flushInitialLoad();

    component.openPeerDistribution('gpu');
    const probeReq = http.expectOne('/api/agents/chat/sources/peers/gpu/artifacts');
    expect(probeReq.request.method).toBe('GET');
    probeReq.flush({
      ok: true,
      peer: 'gpu',
      local: {
        platform: 'linux-x86_64',
        backendProfile: 'cpu',
        installedFamilies: ['cli-harness'],
        installedBackends: [],
        installedPlugins: [],
        files: []
      },
      remote: {
        platform: 'linux-x86_64',
        backendProfile: 'cuda-12.9',
        allowArtifacts: true,
        installedFamilies: ['local-runtime', 'backend-libs', 'plugins'],
        installedBackends: ['cuda-12.9'],
        installedPlugins: ['hello@1.0.0'],
        files: []
      },
      availableFamilies: ['local-runtime', 'backend-libs', 'plugins']
    });
    expect(component.peerArtifactsInfo?.remote.backendProfile).toBe('cuda-12.9');
    expect(component.peerBackendLabel({ name: 'gpu' })).toBe('linux-x86_64 · cuda-12.9');

    component.selectedArtifactFamilies['local-runtime'] = true;
    component.selectedArtifactFamilies['plugins'] = true;
    component.artifactBackendOverride = 'cuda-12.9';
    component.transferPeerArtifacts('pull', false);

    const transferReq = http.expectOne('/api/agents/chat/sources/peers/gpu/artifacts/transfer');
    expect(transferReq.request.method).toBe('POST');
    expect(transferReq.request.body).toEqual({
      direction: 'pull',
      artifacts: ['local-runtime', 'plugins'],
      backend: 'cuda-12.9',
      apply: false
    });
    transferReq.flush({
      ok: true,
      dryRun: true,
      artifacts: {
        direction: 'pull',
        strategy: 'DIRECT_COPY',
        targetPlatform: 'linux-x86_64',
        targetBackend: 'cuda-12.9',
        items: [{ family: 'local-runtime', dest: 'lib/kompile-local-runtime.jar', source: 'peer:lib/kompile-local-runtime.jar' }]
      }
    });
    expect(component.lastArtifactTransfer?.artifacts?.direction).toBe('pull');
  });

  it('browses source artifact catalog and installs a runtime or extension from S3/GitHub sources', () => {
    component.autoRefresh = false;
    flushInitialLoad();

    expect(component.sourceTypes).toContain('github-releases');
    component.openSourceCatalog('blob-team');
    const catReq = http.expectOne('/api/agents/chat/sources/blob-team/catalog');
    expect(catReq.request.method).toBe('GET');
    catReq.flush({
      ok: true,
      source: 'blob-team',
      sourceType: 'blob-store',
      sourceRef: 'team-r2',
      writable: true,
      kind: 'all',
      localPlatform: 'linux-x86_64',
      localBackendProfile: 'cuda-12.9',
      count: 1,
      availableKinds: ['local-runtime', 'backend-libs', 'extension', 'distribution'],
      items: [{
        id: 'hello-ext-1.2.0',
        kind: 'extension',
        name: 'hello-ext',
        version: '1.2.0',
        platform: 'any',
        backend: 'any',
        sizeBytes: 4096,
        hasSha256: true,
        sha256: 'abcdef1234567890',
        downloadRef: 'extensions/hello-ext/1.2.0/hello-ext-1.2.0.zip',
        compatible: true
      }]
    });
    expect(component.filteredCatalogItems.length).toBe(1);

    component.installCatalogItem(component.filteredCatalogItems[0], false);
    const instReq = http.expectOne('/api/agents/chat/sources/blob-team/install');
    expect(instReq.request.method).toBe('POST');
    expect(instReq.request.body).toEqual({
      artifactId: 'hello-ext-1.2.0',
      kind: 'extension',
      backend: 'auto',
      replace: true,
      apply: false
    });
    instReq.flush({
      ok: true,
      source: 'blob-team',
      sourceType: 'blob-store',
      dryRun: true,
      targetInstallRoot: '/home/u/.kompile',
      item: component.filteredCatalogItems[0],
      message: 'Preview install extension hello-ext-1.2.0'
    });
    expect(component.lastSourceInstall?.dryRun).toBeTrue();

    // Incompatible platform item must be blocked from apply-install without issuing HTTP POST
    component.installCatalogItem({
      id: 'local-runtime/0.3.0/macosx-arm64/cpu/kompile-local-runtime.jar',
      kind: 'local-runtime',
      name: 'kompile-local-runtime.jar',
      version: '0.3.0',
      platform: 'macosx-arm64',
      backend: 'cpu',
      sizeBytes: 1024,
      compatible: false
    }, true);
    http.expectNone('/api/agents/chat/sources/blob-team/install');
    expect(component.error).toContain('incompatible');
  });

  it('loads local and peer models on Tab 5 and searches/downloads from HuggingFace', () => {
    fixture.detectChanges();
    flushInitialLoad();

    component.onTabChange(4);
    const stReq = http.expectOne('/api/agents/chat/sources/local-models/status');
    stReq.flush({
      ok: true,
      hostPlatform: 'linux-x86_64',
      detectedBackend: 'cuda-12.9',
      effectiveBackend: 'cuda-12.9',
      localRuntimeInstalled: true,
      modelServingInstalled: true,
      stagingUrl: 'http://127.0.0.1:8090',
      stagingHealthy: false,
      installedCount: 1,
      runningServers: []
    });
    const lsReq = http.expectOne('/api/agents/chat/sources/local-models/list');
    lsReq.flush({
      ok: true,
      count: 1,
      models: [{
        id: 'Qwen/Qwen2.5-0.5B-Instruct-GGUF',
        source: 'huggingface-cache',
        sizeBytes: 400000000,
        removable: true,
        serving: false
      }]
    });
    const diagReq = http.expectOne('/api/agents/chat/sources/local-models/diagnostics');
    diagReq.flush({
      ok: true,
      configFile: '/home/test/.kompile/config/nd4j-environment-config.json',
      diagnostics: {
        dspDiagnostics: '',
        dspDiagnosticsLevel: 'full',
        opTiming: false,
        tritonVerbose: false,
        debug: false,
        verbose: false,
        javacppLoggerDebug: false
      },
      recentLogs: [{
        label: 'Local model server (model-serving-8095.log)',
        logId: 'subprocess:model-serving-8095.log',
        path: '/home/test/.kompile/logs/subprocesses/model-serving-8095.log'
      }]
    });
    http.expectOne('/api/agents/chat/sources/local-models/downloads').flush({ ok: true, count: 0, downloads: [] });
    const pmReq = http.expectOne('/api/agents/chat/sources/peers/models');
    pmReq.flush({
      ok: true,
      count: 1,
      models: [{
        id: 'Qwen/Qwen2.5-0.5B-Instruct-GGUF',
        peer: 'gpu-box',
        remoteModelId: 'Qwen/Qwen2.5-0.5B-Instruct-GGUF',
        qualifiedId: 'gpu-box/Qwen/Qwen2.5-0.5B-Instruct-GGUF',
        serving: true
      }]
    });
    expect(component.localModels.length).toBe(1);
    expect(component.peerModels.length).toBe(1);

    component.hfQuery = 'Qwen2.5';
    component.searchHuggingFace();
    const hfReq = http.expectOne('/api/agents/chat/sources/local-models/search?ggufOnly=true&limit=20&q=Qwen2.5');
    hfReq.flush({
      ok: true,
      query: 'Qwen2.5',
      ggufOnly: true,
      count: 1,
      models: [{
        id: 'Qwen/Qwen2.5-1.5B-Instruct-GGUF',
        downloads: 90000,
        likes: 300,
        ggufReady: true,
        cachedLocally: false
      }]
    });
    expect(component.hfResults.length).toBe(1);
  });

  it('toggles remote defaultWriteFor overrides, surfaces offline storage notice, and resets to local disk', () => {
    component.autoRefresh = false;
    flushInitialLoad();

    const src = component.sources[0];
    expect(component.canOverrideWrites(src)).toBeTrue();
    expect(component.isDefaultWriteTarget(src, 'memories')).toBeFalse();

    component.toggleDefaultWrite(src, 'memories');
    const cfgReq = http.expectOne('/api/agents/chat/sources/blob-team');
    expect(cfgReq.request.method).toBe('PUT');
    expect(cfgReq.request.body).toEqual({ defaultWriteFor: ['memories'] });
    cfgReq.flush({
      ok: true,
      offlineStorageNotice: 'Remote write override active: memories -> source blob-team. For offline chat switch back to local.'
    });

    // refreshAll updates sources & offlineStorageNotice
    http.expectOne('/api/agents/chat/sources').flush({
      ok: true,
      configuredCount: 1,
      discoveredUnattachedCount: 0,
      defaultWriteTargets: { memories: 'blob-team' },
      offlineStorageNotice: 'Remote write overrides active (memories -> blob-team). For offline chat (e.g. local model) reset to local.',
      sources: [{ ...src, defaultWriteFor: ['memories'] }],
      discovered: []
    });
    http.expectOne('/api/agents/chat/sources/peers').flush({ ok: true, localIdentityInitialized: true, peers: [] });
    http.expectOne('/api/agents/chat/sources/peers/listener').flush({ ok: true, listening: false, localIdentityInitialized: true });
    http.expectOne('/api/agents/chat/sources/blob-stores').flush({ ok: true, count: 0, stores: [] });
    fixture.detectChanges();

    expect(component.offlineStorageNotice).toContain('offline chat');
    expect(component.isDefaultWriteTarget(component.sources[0], 'memories')).toBeTrue();
    expect(fixture.nativeElement.querySelector('[data-testid="remote-storage-notice"]').textContent).toContain('offline chat');

    component.resetDefaultWrites(component.sources[0]);
    const resetReq = http.expectOne('/api/agents/chat/sources/blob-team');
    expect(resetReq.request.method).toBe('PUT');
    expect(resetReq.request.body).toEqual({ defaultWriteFor: [] });
    resetReq.flush({ ok: true });
    http.expectOne('/api/agents/chat/sources').flush({
      ok: true, configuredCount: 1, discoveredUnattachedCount: 0, sources: [src], discovered: []
    });
    http.expectOne('/api/agents/chat/sources/peers').flush({ ok: true, localIdentityInitialized: true, peers: [] });
    http.expectOne('/api/agents/chat/sources/peers/listener').flush({ ok: true, listening: false, localIdentityInitialized: true });
    http.expectOne('/api/agents/chat/sources/blob-stores').flush({ ok: true, count: 0, stores: [] });
    expect(component.offlineStorageNotice).toBe('');
  });

  it('loads, saves, and resets slim ND4J/DSP diagnostics config and links to raw logs', () => {
    fixture.detectChanges();
    flushInitialLoad();

    component.refreshLocalDiagnostics(false);
    const getReq = http.expectOne('/api/agents/chat/sources/local-models/diagnostics');
    getReq.flush({
      ok: true,
      configFile: '/home/test/.kompile/config/nd4j-environment-config.json',
      diagnostics: {
        dspDiagnostics: '',
        dspDiagnosticsLevel: 'full',
        opTiming: false,
        tritonVerbose: false,
        debug: false,
        verbose: false,
        javacppLoggerDebug: false
      },
      recentLogs: [{
        label: 'Local model server (model-serving-8095.log)',
        logId: 'subprocess:model-serving-8095.log',
        path: '/home/test/.kompile/logs/subprocesses/model-serving-8095.log'
      }]
    });

    expect(component.localDiagnosticsSummary).toBe('Off (default)');
    expect(component.rawLogUrl('subprocess:model-serving-8095.log', false))
      .toContain('/api/agents/chat/processes/logs/raw?logId=subprocess%3Amodel-serving-8095.log');
    expect(component.rawLogUrl('subprocess:model-serving-8095.log', false)).toContain('tail=2000');
    const downloadRawUrl = component.rawLogUrl('subprocess:model-serving-8095.log', true);
    expect(downloadRawUrl).toContain('/api/agents/chat/processes/logs/raw?logId=subprocess%3Amodel-serving-8095.log');
    expect(downloadRawUrl).toContain('download=true');
    expect(downloadRawUrl).not.toContain('tail=');
    expect(component.peerLogsUrl()).toBe('#/logs');
    expect(component.peerLogsUrl('spark')).toBe('#/logs?peer=spark');

    component.applyDspDiagnosticPreset('GRAPH_REPLAY,SEGMENT');
    component.localDiagServingLogLevel = 'INFO';
    component.localDiagTritonVerbose = true;
    component.saveLocalDiagnostics(false);

    const postReq = http.expectOne('/api/agents/chat/sources/local-models/diagnostics');
    expect(postReq.request.method).toBe('POST');
    expect(postReq.request.body).toEqual(jasmine.objectContaining({
      dspDiagnostics: 'GRAPH_REPLAY,SEGMENT',
      dspDiagnosticsLevel: 'full',
      servingLogLevel: 'INFO',
      tritonVerbose: true,
      reset: false
    }));
    postReq.flush({
      ok: true,
      recycledServers: 1,
      message: 'Updated ND4J/DSP diagnostics and recycled 1 running server(s).',
      diagnostics: {
        dspDiagnostics: 'GRAPH_REPLAY,SEGMENT',
        dspDiagnosticsLevel: 'full',
        servingLogLevel: 'INFO',
        opTiming: false,
        tritonVerbose: true,
        debug: false,
        verbose: false,
        javacppLoggerDebug: false
      },
      recentLogs: []
    });

    // saveLocalDiagnostics refreshes local models status/list/diagnostics
    http.expectOne('/api/agents/chat/sources/local-models/status').flush({ ok: true, runningServers: [] });
    http.expectOne('/api/agents/chat/sources/local-models/list').flush({ ok: true, count: 0, models: [] });
    http.expectOne('/api/agents/chat/sources/local-models/diagnostics').flush({
      ok: true,
      diagnostics: {
        dspDiagnostics: 'GRAPH_REPLAY,SEGMENT',
        dspDiagnosticsLevel: 'full',
        servingLogLevel: 'INFO',
        opTiming: false,
        tritonVerbose: true,
        debug: false,
        verbose: false,
        javacppLoggerDebug: false
      },
      recentLogs: []
    });
    http.expectOne('/api/agents/chat/sources/local-models/downloads').flush({ ok: true, count: 0, downloads: [] });

    expect(component.localDiagnosticsSummary).toContain('DSP=GRAPH_REPLAY,SEGMENT (full)');
    expect(component.localDiagnosticsSummary).toContain('Serving=INFO');
    expect(component.localDiagnosticsSummary).toContain('Triton verbose');
  });

  it('shows logging drift banner and triggers restart for stale running local servers', () => {
    fixture.detectChanges();
    flushInitialLoad();
    component.activeTab = 4;
    component.localModelsStatus = {
      ok: true,
      hostPlatform: 'linux-arm64',
      detectedBackend: 'cuda-13.1',
      effectiveBackend: 'cuda-13.1',
      localRuntimeInstalled: true,
      modelServingInstalled: true,
      stagingUrl: 'http://127.0.0.1:8090',
      stagingHealthy: false,
      installedCount: 1,
      hasDiagnosticsDrift: true,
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
    };
    fixture.detectChanges();

    const banner = fixture.nativeElement.querySelector('[data-testid="local-diagnostics-drift-banner"]');
    expect(banner).toBeTruthy();
    expect(banner.textContent).toContain('Restart required');
    expect(banner.textContent).toContain('LiquidAI/LFM2.5-1.2B-Instruct-GGUF');

    component.restartLocalModels();
    const restartReq = http.expectOne('/api/agents/chat/sources/local-models/restart');
    expect(restartReq.request.method).toBe('POST');
    expect(restartReq.request.body).toEqual({});
    restartReq.flush({ ok: true, restartedCount: 1, message: 'Restarted 1 server.' });

    http.expectOne('/api/agents/chat/sources/local-models/status').flush({
      ok: true,
      hasDiagnosticsDrift: false,
      runningServers: []
    });
    http.expectOne('/api/agents/chat/sources/local-models/list').flush({ ok: true, count: 0, models: [] });
    http.expectOne('/api/agents/chat/sources/local-models/diagnostics').flush({
      ok: true,
      diagnostics: {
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
    expect(component.staleLoggingServers.length).toBe(0);
  });

  it('deep-links to Local & Peer Models tab and opens DSP & Native Diagnostics Logging from query params', () => {
    const queryParams$ = new BehaviorSubject(convertToParamMap({ tab: 'local-models', section: 'diagnostics' }));
    TestBed.resetTestingModule();
    TestBed.configureTestingModule({
      imports: [SourcesPageComponent, HttpClientTestingModule, NoopAnimationsModule],
      providers: [{
        provide: ActivatedRoute,
        useValue: { queryParamMap: queryParams$.asObservable() }
      }]
    });
    fixture = TestBed.createComponent(SourcesPageComponent);
    component = fixture.componentInstance;
    component.autoRefresh = false;
    http = TestBed.inject(HttpTestingController);

    flushInitialLoad();
    http.expectOne('/api/agents/chat/sources/local-models/status').flush({
      ok: true,
      hasDiagnosticsDrift: false,
      runningServers: []
    });
    http.expectOne('/api/agents/chat/sources/local-models/list').flush({ ok: true, count: 0, models: [] });
    http.expectOne('/api/agents/chat/sources/local-models/diagnostics').flush({
      ok: true,
      diagnostics: {
        dspDiagnostics: '',
        dspDiagnosticsLevel: 'full',
        servingLogLevel: 'INFO',
        opTiming: false,
        tritonVerbose: false,
        debug: false,
        verbose: false,
        javacppLoggerDebug: false
      },
      recentLogs: []
    });
    http.expectOne('/api/agents/chat/sources/local-models/downloads').flush({ ok: true, count: 0, downloads: [] });
    http.expectOne('/api/agents/chat/sources/peers/models').flush({ ok: true, count: 0, models: [] });

    fixture.detectChanges();
    expect(component.activeTab).toBe(4);
    expect(component.localDiagDetailsOpen).toBeTrue();
    const details: HTMLDetailsElement | null = fixture.nativeElement.querySelector(
      '[data-testid="local-diagnostics-details"]'
    );
    expect(details).toBeTruthy();
    expect(details?.open).toBeTrue();
  });

  it('displays live HuggingFace download progress bar from SSE stream, refreshes on complete, and supports cancel', () => {
    component.autoRefresh = false;
    flushInitialLoad();
    component.activeTab = 4;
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
    expect(startReq.request.method).toBe('POST');
    expect(startReq.request.body).toEqual({
      repository: 'Qwen/Qwen2.5-1.5B-Instruct-GGUF',
      revision: undefined
    });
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

    // Panel and indeterminate progress bar render immediately before totalBytes is known
    const panel = fixture.nativeElement.querySelector('[data-testid="hf-downloads-panel"]');
    expect(panel).toBeTruthy();
    expect(panel.textContent).toContain('Qwen/Qwen2.5-1.5B-Instruct-GGUF');
    expect(panel.textContent).toContain('Resolving…');
    expect(component.downloadProgressMode(component.visibleHfDownloads[0])).toBe('indeterminate');
    expect(fixture.nativeElement.querySelector('[data-testid="hf-row-progress"]')).toBeTruthy();

    // Stream determinate byte progress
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

    expect(component.downloadProgressMode(component.visibleHfDownloads[0])).toBe('determinate');
    expect(component.downloadProgressValue(component.visibleHfDownloads[0])).toBe(50);
    const pctEl = fixture.nativeElement.querySelector('[data-testid="hf-download-percent"]');
    expect(pctEl?.textContent).toContain('50%');
    const metaEl = fixture.nativeElement.querySelector('[data-testid="hf-download-meta"]');
    expect(metaEl?.textContent).toContain('qwen2.5-1.5b-instruct-q4_k_m.gguf');
    expect(metaEl?.textContent).toContain('file 1/2');
    expect(metaEl?.textContent).toContain('250.0 MB / 500.0 MB');
    expect(metaEl?.textContent).toContain('25.0 MB/s');
    expect(metaEl?.textContent).toContain('~10s left');

    // Complete event marks cachedLocally, closes SSE, and refreshes local models
    listeners['complete'].forEach(cb => cb({
      data: JSON.stringify({
        ok: true,
        jobId: 'dl-abc123456789',
        repository: 'Qwen/Qwen2.5-1.5B-Instruct-GGUF',
        status: 'completed',
        phase: 'completed',
        active: false,
        bytesDownloaded: 500 * 1024 * 1024,
        totalBytes: 500 * 1024 * 1024,
        percent: 100.0,
        message: 'Downloaded Qwen/Qwen2.5-1.5B-Instruct-GGUF'
      })
    }));
    http.expectOne('/api/agents/chat/sources/local-models/status').flush({ ok: true, runningServers: [] });
    http.expectOne('/api/agents/chat/sources/local-models/list').flush({ ok: true, count: 1, models: [] });
    http.expectOne('/api/agents/chat/sources/local-models/diagnostics').flush({
      ok: true,
      diagnostics: {
        dspDiagnostics: '', dspDiagnosticsLevel: 'full', opTiming: false,
        tritonVerbose: false, debug: false, verbose: false, javacppLoggerDebug: false
      },
      recentLogs: []
    });
    http.expectOne('/api/agents/chat/sources/local-models/downloads').flush({ ok: true, count: 1, downloads: [] });
    fixture.detectChanges();

    expect(fakeEs.close).toHaveBeenCalled();
    expect(component.hfResults[0].cachedLocally).toBeTrue();
    expect(component.downloadProgressValue(component.visibleHfDownloads[0])).toBe(100);

    // Dismiss removes completed entry from panel
    component.dismissHuggingFaceDownload('dl-abc123456789');
    fixture.detectChanges();
    expect(component.visibleHfDownloads.length).toBe(0);

    // Cancel flow sends POST cancel and clears active state
    component.downloadHuggingFaceModel('Org/Cancel-GGUF');
    http.expectOne('/api/agents/chat/sources/local-models/downloads').flush({
      ok: true,
      jobId: 'dl-cancel999',
      repository: 'Org/Cancel-GGUF',
      status: 'downloading',
      active: true,
      bytesDownloaded: 1024,
      totalBytes: 4096,
      percent: 25
    });
    component.cancelHuggingFaceDownload('dl-cancel999');
    const cancelReq = http.expectOne('/api/agents/chat/sources/local-models/downloads/dl-cancel999/cancel');
    expect(cancelReq.request.method).toBe('POST');
    cancelReq.flush({
      ok: true,
      jobId: 'dl-cancel999',
      repository: 'Org/Cancel-GGUF',
      status: 'cancelled',
      active: false,
      message: 'Download cancelled'
    });
    fixture.detectChanges();
    expect(component.isRepoDownloading('Org/Cancel-GGUF')).toBeFalse();
    expect(component.visibleHfDownloads[0].status).toBe('cancelled');
  });

  it('surfaces ok=false local-model start and restart failures as errors instead of success toasts', () => {
    component.autoRefresh = false;
    flushInitialLoad();
    const notifySpy = spyOn<any>(component, 'notify');

    component.startLocalModel('qwen3.8-flash-next');
    const startReq = http.expectOne('/api/agents/chat/sources/local-models/start');
    expect(startReq.request.method).toBe('POST');
    startReq.flush({
      ok: false,
      error: 'GGUF staging conversion failed (exit 1) (log: /home/test/.kompile/logs/subprocesses/model-convert/run1.log)'
    });

    // Failure still refreshes real server status + recent logs (including model-convert log)
    http.expectOne('/api/agents/chat/sources/local-models/status').flush({ ok: true, runningServers: [] });
    http.expectOne('/api/agents/chat/sources/local-models/list').flush({ ok: true, count: 0, models: [] });
    http.expectOne('/api/agents/chat/sources/local-models/diagnostics').flush({
      ok: true,
      diagnostics: {
        dspDiagnostics: '', dspDiagnosticsLevel: 'full', opTiming: false,
        tritonVerbose: false, debug: false, verbose: false, javacppLoggerDebug: false
      },
      recentLogs: [{
        label: 'Model conversion (run1.log)',
        logId: 'subprocess:model-convert/run1.log',
        path: '/home/test/.kompile/logs/subprocesses/model-convert/run1.log'
      }]
    });
    http.expectOne('/api/agents/chat/sources/local-models/downloads').flush({ ok: true, count: 0, downloads: [] });

    expect(notifySpy).not.toHaveBeenCalled();
    expect(component.error).toContain('GGUF staging conversion failed');
    expect(component.localDiagRecentLogs[0]?.logId).toBe('subprocess:model-convert/run1.log');

    component.restartLocalModels('qwen3.8-flash-next');
    const restartReq = http.expectOne('/api/agents/chat/sources/local-models/restart');
    restartReq.flush({ ok: false, error: 'Restart failed during conversion' });
    http.expectOne('/api/agents/chat/sources/local-models/status').flush({ ok: true, runningServers: [] });
    http.expectOne('/api/agents/chat/sources/local-models/list').flush({ ok: true, count: 0, models: [] });
    http.expectOne('/api/agents/chat/sources/local-models/diagnostics').flush({
      ok: true,
      diagnostics: {
        dspDiagnostics: '', dspDiagnosticsLevel: 'full', opTiming: false,
        tritonVerbose: false, debug: false, verbose: false, javacppLoggerDebug: false
      },
      recentLogs: []
    });
    http.expectOne('/api/agents/chat/sources/local-models/downloads').flush({ ok: true, count: 0, downloads: [] });

    expect(notifySpy).not.toHaveBeenCalled();
    expect(component.error).toBe('Restart failed during conversion');
  });

  it('inspects HuggingFace repository quantizations and downloads the selected quant', () => {
    component.autoRefresh = false;
    flushInitialLoad();
    component.activeTab = 4;
    component.hfCustomRepo = 'unsloth/Qwen3.8-Flash-Next-GGUF';
    fixture.detectChanges();

    component.inspectHuggingFaceRepo('unsloth/Qwen3.8-Flash-Next-GGUF');
    const inspectReq = http.expectOne(
      '/api/agents/chat/sources/local-models/inspect?repository=unsloth/Qwen3.8-Flash-Next-GGUF'
    );
    expect(inspectReq.request.method).toBe('GET');
    inspectReq.flush({
      ok: true,
      repository: 'unsloth/Qwen3.8-Flash-Next-GGUF',
      revision: 'main',
      candidateCount: 2,
      candidates: [
        {
          candidateId: 'unsloth/Qwen3.8-Flash-Next-GGUF@main::UD-Q2_K_XL/model-00001-of-00002.gguf',
          path: 'UD-Q2_K_XL/model-00001-of-00002.gguf',
          size: 80 * 1024 * 1024 * 1024,
          format: 'gguf',
          quantization: 'UD-Q2_K_XL',
          shardCount: 2,
          recommended: false
        },
        {
          candidateId: 'unsloth/Qwen3.8-Flash-Next-GGUF@main::UD-Q4_K_XL/model-00001-of-00003.gguf',
          path: 'UD-Q4_K_XL/model-00001-of-00003.gguf',
          size: 111 * 1024 * 1024 * 1024,
          format: 'gguf',
          quantization: 'UD-Q4_K_XL',
          shardCount: 3,
          recommended: true
        }
      ]
    });
    fixture.detectChanges();

    const panel = fixture.nativeElement.querySelector('[data-testid="hf-inspect-panel"]');
    expect(panel).toBeTruthy();
    expect(panel.textContent).toContain('UD-Q2_K_XL');
    expect(panel.textContent).toContain('2 shards');
    expect(panel.textContent).toContain('UD-Q4_K_XL');
    expect(panel.textContent).toContain('recommended');

    const dlButtons = fixture.nativeElement.querySelectorAll('[data-testid="hf-quant-download-btn"]');
    expect(dlButtons.length).toBe(2);
    spyOn<any>(component, 'createEventSource').and.returnValue({
      addEventListener: jasmine.createSpy('addEventListener'),
      close: jasmine.createSpy('close')
    } as unknown as EventSource);
    dlButtons[0].click();

    const dlReq = http.expectOne('/api/agents/chat/sources/local-models/downloads');
    expect(dlReq.request.method).toBe('POST');
    expect(dlReq.request.body).toEqual({
      repository: 'unsloth/Qwen3.8-Flash-Next-GGUF',
      revision: undefined,
      quant: 'UD-Q2_K_XL'
    });
    dlReq.flush({
      ok: true,
      jobId: 'dl-q2kxl',
      repository: 'unsloth/Qwen3.8-Flash-Next-GGUF',
      quantization: 'UD-Q2_K_XL',
      status: 'resolving',
      active: true
    });
  });

  it('presents sharded safetensors with shard numbers, GB sizes, total size, and companion GGUF repo link', () => {
    component.autoRefresh = false;
    flushInitialLoad();
    component.activeTab = 4;
    fixture.detectChanges();

    expect(component.formatBytes(343344.9 * 1024 * 1024)).toContain('GB');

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
    expect(panel.textContent).toContain('360.00 GB total');
    expect(panel.textContent).toContain('#1/3');
    expect(panel.textContent).toContain('#3/3');
    expect(panel.textContent).toContain('120.00 GB');
    expect(panel.textContent).toContain('unsloth/Qwen3.8-Flash-Next-GGUF');
  });

  it('never renders stale 500MB/19.6MB or 100% mid-shard and displays per-shard progress bar', () => {
    component.autoRefresh = false;
    flushInitialLoad();
    component.activeTab = 4;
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
      totalBytes: 19.6 * 1024 * 1024, // stale denominator smaller than bytesDownloaded
      fileIndex: 1,
      totalFiles: 7,
      percent: 100
    }];
    fixture.detectChanges();

    const dl = component.visibleHfDownloads[0];
    expect(component.hasValidTotalBytes(dl)).toBeFalse();
    expect(component.downloadProgressValue(dl)).toBeLessThan(15);
    const metaEl = fixture.nativeElement.querySelector('[data-testid="hf-download-meta"]');
    expect(metaEl.textContent).not.toContain('19.6 MB');
    expect(metaEl.textContent).toContain('500.0 MB downloaded');
    expect(metaEl.textContent).toContain('file 1/7');
    expect(fixture.nativeElement.querySelector('[data-testid="hf-download-shard-badge"]')?.textContent)
      .toContain('Shard 1/7');
    expect(fixture.nativeElement.querySelector('[data-testid="hf-download-shard-bar"]')).toBeTruthy();
  });

  it('uses fileTotalBytes for determinate progress and size display when single-file download omits totalBytes', () => {
    component.autoRefresh = false;
    flushInitialLoad();
    component.activeTab = 4;
    component.hfDownloads = [{
      ok: true,
      jobId: 'dl-single-1',
      repository: 'org/single-file-model',
      status: 'downloading',
      phase: 'downloading',
      active: true,
      fileName: 'model.safetensors',
      fileBytesDownloaded: 250 * 1024 * 1024,
      fileTotalBytes: 1000 * 1024 * 1024,
      bytesDownloaded: 250 * 1024 * 1024,
      bytesPerSecond: 50 * 1024 * 1024
    }];
    fixture.detectChanges();

    const dl = component.visibleHfDownloads[0];
    expect(component.downloadProgressMode(dl)).toBe('determinate');
    expect(component.downloadProgressValue(dl)).toBe(25);
    expect(component.formatDownloadEta(dl)).toContain('15s left');
    const metaEl = fixture.nativeElement.querySelector('[data-testid="hf-download-meta"]');
    expect(metaEl.textContent).toContain('250.0 MB / 1000.0 MB');
    expect(metaEl.textContent).not.toContain('downloaded');
  });
});

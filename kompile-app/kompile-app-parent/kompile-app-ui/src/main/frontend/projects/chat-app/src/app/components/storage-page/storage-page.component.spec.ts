/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
import { HttpClientTestingModule, HttpTestingController } from '@angular/common/http/testing';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { NoopAnimationsModule } from '@angular/platform-browser/animations';
import { StoragePageComponent } from './storage-page.component';
import { StorageBrowseResponse, StorageOverviewResponse } from './storage-page.service';

describe('StoragePageComponent', () => {
  let fixture: ComponentFixture<StoragePageComponent>;
  let component: StoragePageComponent;
  let http: HttpTestingController;

  const mockOverview: StorageOverviewResponse = {
    ok: true,
    kompileHome: '/home/dev/.kompile',
    generatedAt: '2026-12-01T00:00:00Z',
    filesystem: {
      available: true,
      name: '/dev/nvme0n1p2',
      type: 'ext4',
      totalBytes: 1_000_000_000,
      totalFormatted: '953.7 MiB',
      usableBytes: 400_000_000,
      usableFormatted: '381.5 MiB',
      usedBytes: 600_000_000,
      usedFormatted: '572.2 MiB',
      usedPercent: 60.0
    },
    kompileHomeBytes: 20_000_000,
    kompileHomeFormatted: '19.1 MiB',
    projectKompileBytes: 0,
    projectKompileFormatted: '0 B',
    totalScannedBytes: 20_000_000,
    totalScannedFormatted: '19.1 MiB',
    totalReclaimableBytes: 4_000_000,
    totalReclaimableFormatted: '3.8 MiB',
    hasFailures: false,
    categories: [
      {
        id: 'models-runtime',
        label: 'Models & Runtimes',
        color: '#6366f1',
        bytes: 12_000_000,
        formatted: '11.4 MiB',
        percentOfTotal: 60.0,
        entryCount: 1,
        topEntries: [
          { name: 'models', relativePath: 'models', type: 'dir', sizeBytes: 12_000_000, sizeFormatted: '11.4 MiB', gcTargetId: 'models' }
        ],
        targets: ['models']
      },
      {
        id: 'conversations',
        label: 'Conversations & Sessions',
        color: '#0ea5e9',
        bytes: 8_000_000,
        formatted: '7.6 MiB',
        percentOfTotal: 40.0,
        entryCount: 1,
        topEntries: [
          { name: 'conversations', relativePath: 'conversations', type: 'dir', sizeBytes: 8_000_000, sizeFormatted: '7.6 MiB', gcTargetId: 'chats' }
        ],
        targets: ['chats']
      }
    ],
    topDirectories: [
      { name: 'models', relativePath: 'models', type: 'dir', sizeBytes: 12_000_000, sizeFormatted: '11.4 MiB', percentOfTotal: 60.0, categoryId: 'models-runtime', gcTargetId: 'models' }
    ],
    cacheBreakdown: [
      { name: 'dsp', relativePath: 'cache/dsp', type: 'dir', sizeBytes: 2_000_000, sizeFormatted: '1.9 MiB', percentOfCache: 100.0 }
    ],
    targets: [
      {
        id: 'chats',
        description: 'Archive idle chat sessions and gzip the archives',
        category: 'conversations',
        reversible: true,
        defaultSelected: true,
        reportOnly: false,
        purgeTarget: false,
        cliDelegated: false,
        dryRun: true,
        scannedBytes: 8_000_000,
        scannedFormatted: '7.6 MiB',
        reclaimedBytes: 2_000_000,
        reclaimedFormatted: '1.9 MiB',
        items: 2,
        failed: false,
        notes: ['would archive 2 session(s)'],
        failures: []
      },
      {
        id: 'trash',
        description: 'Permanently delete archived chats past the grace period',
        category: 'conversations',
        reversible: false,
        defaultSelected: false,
        reportOnly: false,
        purgeTarget: true,
        cliDelegated: false,
        dryRun: true,
        scannedBytes: 1_000_000,
        scannedFormatted: '976.6 KiB',
        reclaimedBytes: 1_000_000,
        reclaimedFormatted: '976.6 KiB',
        items: 1,
        failed: false,
        notes: ['would purge 1 archive'],
        failures: []
      },
      {
        id: 'models',
        description: 'Downloaded and staged models (report only)',
        category: 'models-runtime',
        reversible: true,
        defaultSelected: false,
        reportOnly: true,
        purgeTarget: false,
        cliDelegated: false,
        dryRun: true,
        scannedBytes: 12_000_000,
        scannedFormatted: '11.4 MiB',
        reclaimedBytes: 0,
        reclaimedFormatted: '0 B',
        items: 0,
        failed: false,
        notes: ['report only'],
        failures: []
      }
    ],
    config: {
      configPath: '/home/dev/.kompile/config/gc-config.json',
      exists: true,
      chatMaxAgeDays: 30,
      chatMaxTotalMb: 0,
      chatMaxPerSource: 0,
      trashGraceDays: 7,
      sessionTmpMaxIdleDays: 7,
      processOutputMaxIdleDays: 7,
      auxMaxAgeDays: 30,
      memoryBackupsKeep: 5,
      libBackupsKeep: 2,
      autoArchiveAtStartup: true
    },
    logRetention: {
      configPath: '/home/dev/.kompile/config/log-retention.json',
      exists: true,
      maxAgeDays: 30,
      maxTotalMb: 2048,
      maxFilesPerAgent: 100,
      archiveEnabled: true,
      coldRetentionDays: 90
    },
    hotSessions: [
      {
        sessionId: 'sess-1',
        title: 'Build Audit',
        sizeBytes: 5_000_000,
        sizeFormatted: '4.8 MiB',
        scratchBytes: 512_000,
        scratchFormatted: '500.0 KiB',
        lastModified: '2026-12-01T00:00:00Z',
        pinned: false,
        protected: false
      }
    ],
    sessionScratch: [
      {
        sessionId: 'sess-1',
        sizeBytes: 512_000,
        sizeFormatted: '500.0 KiB',
        lastModified: '2026-12-01T00:00:00Z',
        protected: false
      }
    ],
    archivedSessions: [
      {
        sessionId: 'sess-archived',
        sizeBytes: 1_000_000,
        sizeFormatted: '976.6 KiB',
        archiveCount: 1,
        packed: true,
        pinned: false,
        latestArchivedAt: '2026-11-20T00:00:00Z'
      }
    ]
  };

  const mockBrowseRoot: StorageBrowseResponse = {
    ok: true,
    root: 'kompile-home',
    rootPath: '/home/dev/.kompile',
    relativePath: '',
    exists: true,
    breadcrumbs: [{ label: '~/.kompile', path: '' }],
    totalBytes: 20_000_000,
    totalFormatted: '19.1 MiB',
    entryCount: 2,
    truncated: false,
    entries: [
      {
        name: 'models',
        relativePath: 'models',
        type: 'dir',
        sizeBytes: 12_000_000,
        sizeFormatted: '11.4 MiB',
        percentOfParent: 60.0,
        itemCount: 3,
        lastModified: '2026-12-01T00:00:00Z',
        gcTargetId: 'models',
        canClearScratch: false,
        canRestore: false
      },
      {
        name: 'conversations',
        relativePath: 'conversations',
        type: 'dir',
        sizeBytes: 8_000_000,
        sizeFormatted: '7.6 MiB',
        percentOfParent: 40.0,
        itemCount: 2,
        lastModified: '2026-12-01T00:00:00Z',
        gcTargetId: 'chats',
        canClearScratch: false,
        canRestore: false
      }
    ]
  };

  beforeEach(async () => {
    await TestBed.configureTestingModule({
      imports: [StoragePageComponent, HttpClientTestingModule, NoopAnimationsModule]
    }).compileComponents();

    http = TestBed.inject(HttpTestingController);
    fixture = TestBed.createComponent(StoragePageComponent);
    component = fixture.componentInstance;
    fixture.detectChanges();

    http.expectOne('/api/agents/chat/storage').flush(mockOverview);
    http.expectOne('/api/agents/chat/storage/browse?root=kompile-home').flush(mockBrowseRoot);
    fixture.detectChanges();
  });

  afterEach(() => {
    http.verify();
  });

  it('loads overview, renders aspect breakdown and browse table', () => {
    const el: HTMLElement = fixture.nativeElement;
    expect(el.textContent).toContain('19.1 MiB');
    expect(el.textContent).toContain('Models & Runtimes');
    expect(el.textContent).toContain('Conversations & Sessions');
    expect(el.querySelectorAll('[data-testid="aspect-card"]').length).toBe(2);
    expect(component.selectedTargets.has('chats')).toBeTrue();
    expect(component.selectedTargets.has('trash')).toBeFalse();
  });

  it('drills into subdirectories when browsing', () => {
    component.openBrowseEntry(mockBrowseRoot.entries[0]);
    const req = http.expectOne('/api/agents/chat/storage/browse?root=kompile-home&path=models');
    req.flush({
      ...mockBrowseRoot,
      relativePath: 'models',
      breadcrumbs: [{ label: '~/.kompile', path: '' }, { label: 'models', path: 'models' }],
      entries: []
    });
    expect(component.browsePath).toBe('models');
  });

  it('requires explicit confirmation before applying irreversible purge and then executes', () => {
    component.runQuickAction('purge', true);
    expect(component.pendingConfirmation).not.toBeNull();
    expect(component.pendingConfirmation?.irreversibleIds).toContain('trash');

    component.confirmPendingGc();
    const gcReq = http.expectOne('/api/agents/chat/storage/gc');
    expect(gcReq.request.method).toBe('POST');
    expect(gcReq.request.body.action).toBe('purge');
    expect(gcReq.request.body.apply).toBeTrue();
    expect(gcReq.request.body.confirmIrreversible).toBeTrue();
    gcReq.flush({
      ok: true,
      action: 'purge',
      cliCommand: 'kompile gc purge --yes',
      dryRun: false,
      applied: true,
      totalScannedBytes: 1_000_000,
      totalScannedFormatted: '976.6 KiB',
      totalReclaimedBytes: 1_000_000,
      totalReclaimedFormatted: '976.6 KiB',
      hasFailures: false,
      renderedText: 'trash purged 976.6 KiB',
      results: [],
      filesystem: mockOverview.filesystem
    });

    // Applied run triggers refreshAll()
    http.expectOne('/api/agents/chat/storage').flush(mockOverview);
    http.expectOne('/api/agents/chat/storage/browse?root=kompile-home').flush(mockBrowseRoot);
    expect(component.gcOutput?.renderedText).toContain('trash purged');
  });

  it('pins, restores, clears scratch, and persists retention policies', () => {
    component.togglePin('sess-1', false);
    const pinReq = http.expectOne('/api/agents/chat/storage/sessions/sess-1/pin');
    expect(pinReq.request.body).toEqual({ pinned: true });
    pinReq.flush({ ok: true, sessionId: 'sess-1', pinned: true });
    http.expectOne('/api/agents/chat/storage').flush(mockOverview);
    http.expectOne('/api/agents/chat/storage/browse?root=kompile-home').flush(mockBrowseRoot);

    component.restoreArchived('sess-archived');
    const restoreReq = http.expectOne('/api/agents/chat/storage/sessions/sess-archived/restore');
    restoreReq.flush({ ok: true, sessionId: 'sess-archived', restored: true });
    http.expectOne('/api/agents/chat/storage').flush(mockOverview);
    http.expectOne('/api/agents/chat/storage/browse?root=kompile-home').flush(mockBrowseRoot);

    component.clearScratch('sess-1');
    const tmpReq = http.expectOne('/api/agents/chat/storage/sessions/sess-1/tmp');
    expect(tmpReq.request.method).toBe('DELETE');
    tmpReq.flush({ ok: true, sessionId: 'sess-1', reclaimedBytes: 512_000, reclaimedFormatted: '500.0 KiB' });
    http.expectOne('/api/agents/chat/storage').flush(mockOverview);
    http.expectOne('/api/agents/chat/storage/browse?root=kompile-home').flush(mockBrowseRoot);

    component.gcConfigDraft.chatMaxAgeDays = 14;
    component.saveGcConfig(false);
    const cfgReq = http.expectOne('/api/agents/chat/storage/config');
    expect(cfgReq.request.method).toBe('PUT');
    expect(cfgReq.request.body.chatMaxAgeDays).toBe(14);
    cfgReq.flush({ ok: true, config: { ...mockOverview.config, chatMaxAgeDays: 14 } });
    http.expectOne('/api/agents/chat/storage').flush(mockOverview);

    component.logRetentionDraft.maxAgeDays = 15;
    component.saveLogRetention(false);
    const logReq = http.expectOne('/api/agents/chat/storage/log-retention');
    expect(logReq.request.method).toBe('PUT');
    expect(logReq.request.body.maxAgeDays).toBe(15);
    logReq.flush({ ok: true, logRetention: { ...mockOverview.logRetention, maxAgeDays: 15 } });
    http.expectOne('/api/agents/chat/storage').flush(mockOverview);
  });

  it('surfaces low-disk banner, tmp summary, and clears managed/external caches with confirmation', () => {
    const vulkanCache = {
      id: 'cache:vulkan',
      scope: 'kompile-cache' as const,
      name: 'vulkan',
      label: 'Vulkan Shader & Pipeline Cache',
      description: 'Compiled Vulkan caches',
      path: '/home/dev/.kompile/cache/vulkan',
      browseRoot: 'kompile-home',
      browsePath: 'cache/vulkan',
      type: 'dir' as const,
      sizeBytes: 100_000_000,
      sizeFormatted: '95.4 MiB',
      itemCount: 1,
      lastModified: '2026-12-01T00:00:00Z',
      cleanable: true,
      regenerable: true,
      children: [
        { name: 'pipeline_cache', subpath: 'pipeline_cache', type: 'dir' as const, sizeBytes: 100_000_000, sizeFormatted: '95.4 MiB', percentOfParent: 100 }
      ]
    };
    const nd4jCache = {
      id: 'ext:nd4j',
      scope: 'external' as const,
      name: '.nd4j',
      label: 'ND4J / OpenVINO Cache (~/.nd4j)',
      description: 'ND4J runtime caches',
      path: '/home/dev/.nd4j',
      browseRoot: 'ext:nd4j',
      browsePath: '',
      type: 'dir' as const,
      sizeBytes: 50_000_000,
      sizeFormatted: '47.7 MiB',
      itemCount: 1,
      lastModified: '2026-12-01T00:00:00Z',
      cleanable: true,
      regenerable: true,
      children: []
    };
    const richOverview: StorageOverviewResponse = {
      ...mockOverview,
      filesystem: { ...mockOverview.filesystem, usedPercent: 96.5, usableFormatted: '4.3 GiB' },
      managedCachesTotalBytes: 150_000_000,
      managedCachesTotalFormatted: '143.1 MiB',
      externalCachesTotalBytes: 50_000_000,
      externalCachesTotalFormatted: '47.7 MiB',
      managedCaches: [vulkanCache, nd4jCache],
      tmpSummary: {
        totalBytes: 2_000_000,
        totalFormatted: '1.9 MiB',
        sharedTmpPath: '/home/dev/.kompile/tmp',
        sharedTmpBytes: 500_000,
        sharedTmpFormatted: '488.3 KiB',
        sharedTmpItems: 2,
        sessionScratchBytes: 1_000_000,
        sessionScratchFormatted: '976.6 KiB',
        sessionScratchCount: 1,
        truncatedOutputsPath: '/home/dev/.kompile/truncated-outputs',
        truncatedOutputsBytes: 0,
        truncatedOutputsFormatted: '0 B',
        truncatedOutputsItems: 0,
        runStagingPath: '/home/dev/.kompile/run',
        runStagingBytes: 0,
        runStagingFormatted: '0 B',
        runStagingItems: 0,
        systemTmpDir: '/tmp',
        systemTmpBytes: 500_000,
        systemTmpFormatted: '488.3 KiB',
        systemTmpEntries: [
          { name: 'serving-subprocess-javacpp-1', path: '/tmp/serving-subprocess-javacpp-1', type: 'dir', sizeBytes: 500_000, sizeFormatted: '488.3 KiB', lastModified: '2026-12-01T00:00:00Z' }
        ]
      }
    };

    component.overview = richOverview;
    fixture.detectChanges();

    const el: HTMLElement = fixture.nativeElement;
    expect(component.isLowDisk).toBeTrue();
    expect(el.querySelector('[data-testid="low-disk-banner"]')).not.toBeNull();
    expect(el.textContent).toContain('External Caches');
    expect(el.textContent).toContain('All Kompile Tmp');

    // Request clear on cache child and confirm
    component.requestClearCache(vulkanCache, vulkanCache.children[0]);
    expect(component.pendingCacheClear?.cacheId).toBe('cache:vulkan');
    expect(component.pendingCacheClear?.subpath).toBe('pipeline_cache');

    component.confirmPendingCacheClear();
    const clearReq = http.expectOne('/api/agents/chat/storage/caches/clear');
    expect(clearReq.request.method).toBe('POST');
    expect(clearReq.request.body).toEqual({
      cacheId: 'cache:vulkan',
      subpath: 'pipeline_cache',
      confirmIrreversible: true,
      workingDirectory: null
    });
    clearReq.flush({
      ok: true,
      cacheId: 'cache:vulkan',
      subpath: 'pipeline_cache',
      label: vulkanCache.label,
      path: vulkanCache.path,
      reclaimedBytes: 100_000_000,
      reclaimedFormatted: '95.4 MiB',
      items: 1,
      failures: [],
      filesystem: mockOverview.filesystem
    });
    http.expectOne('/api/agents/chat/storage').flush(richOverview);
    http.expectOne('/api/agents/chat/storage/browse?root=kompile-home').flush(mockBrowseRoot);

    // Clear system tmp leftovers
    component.requestClearSystemTmp();
    component.confirmPendingCacheClear();
    const sysReq = http.expectOne('/api/agents/chat/storage/tmp/system/clear');
    expect(sysReq.request.method).toBe('POST');
    expect(sysReq.request.body).toEqual({ confirmIrreversible: true });
    sysReq.flush({
      ok: true,
      tmpDir: '/tmp',
      reclaimedBytes: 500_000,
      reclaimedFormatted: '488.3 KiB',
      items: 1,
      failures: [],
      filesystem: mockOverview.filesystem
    });
    http.expectOne('/api/agents/chat/storage').flush(richOverview);
    http.expectOne('/api/agents/chat/storage/browse?root=kompile-home').flush(mockBrowseRoot);
  });
});

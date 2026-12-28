/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { HttpClientTestingModule, HttpTestingController } from '@angular/common/http/testing';
import { NoopAnimationsModule } from '@angular/platform-browser/animations';
import { EvalsPageComponent } from './evals-page.component';
import { EvalCatalogResponse, EvalJobsResponse, EvalReportsResponse } from './evals-page.service';

describe('EvalsPageComponent', () => {
  let fixture: ComponentFixture<EvalsPageComponent>;
  let component: EvalsPageComponent;
  let httpMock: HttpTestingController;

  const mockCatalog: EvalCatalogResponse = {
    ok: true,
    evalsAvailable: true,
    evalsDir: '/repo/evals',
    workingDirectory: '/repo',
    totalSuites: 2,
    matchedSuites: 2,
    families: [
      { id: 'core', label: 'Core & Grounding', description: 'Core', defaultRunsSubdir: 'runs', suiteCount: 1 },
      { id: 'multihop', label: 'Multi-Hop', description: 'Multi-hop', defaultRunsSubdir: 'multihop/runs', suiteCount: 1 }
    ],
    suites: [
      {
        id: 'graph',
        aliases: [],
        family: 'core',
        label: 'Graph Symbolic & Grounding',
        description: 'In-process symbolic PSL verification',
        defaultArms: ['no-kb', 'symbolic-kb'],
        availableArms: ['no-kb', 'symbolic-kb'],
        defaultRunsSubdir: 'graph/runs',
        supportsCrawlCorpus: false,
        supportsInProcess: true,
        supportsMode: true,
        availableModes: ['symbolic', 'grounding'],
        supportsRagbenchDomain: false,
        supportsJudgeModel: false,
        defaultLimit: 20
      },
      {
        id: 'hotpotqa',
        aliases: [],
        family: 'multihop',
        label: 'HotpotQA',
        description: 'Multi-hop Wikipedia reasoning',
        defaultArms: ['no-kb', 'rag', 'oracle-docs'],
        availableArms: ['no-kb', 'rag', 'graph-rag', 'kompile-kb-agent', 'oracle-docs'],
        defaultRunsSubdir: 'multihop/runs',
        supportsCrawlCorpus: true,
        supportsInProcess: false,
        supportsMode: false,
        availableModes: [],
        supportsRagbenchDomain: false,
        supportsJudgeModel: false,
        defaultLimit: 12
      }
    ],
    presets: [
      {
        id: 'hotpotqa-paired',
        label: 'HotpotQA Paired RAG (N=12)',
        description: 'Paired RAG comparison',
        suite: 'hotpotqa',
        arms: ['no-kb', 'rag', 'oracle-docs'],
        limit: 12,
        inProcess: false,
        crawlCorpus: true
      }
    ],
    ragbenchDomains: ['delucionqa'],
    providers: ['anthropic', 'openai', 'kompile-local']
  };

  const emptyJobs: EvalJobsResponse = {
    ok: true,
    total: 0,
    running: 0,
    completed: 0,
    failed: 0,
    cancelled: 0,
    jobs: []
  };

  const mockReports: EvalReportsResponse = {
    ok: true,
    total: 1,
    reports: [
      {
        reportId: 'hotpotqa-smoke',
        track: 'hotpotqa',
        family: 'multihop',
        baseline: 'oracle-docs',
        jsonPath: '/repo/evals/multihop/runs/hotpotqa-smoke-compare.json',
        hasMarkdown: true,
        modifiedAt: '2026-12-17T00:00:00Z',
        totalCases: 12,
        totalErrors: 0,
        primaryMetricName: 'Token F1',
        bestArm: 'rag',
        bestScore: 0.85,
        arms: [{ arm: 'rag', totalCases: 12, errors: 0, primaryScore: 0.85, primaryMetricName: 'Token F1' }]
      }
    ]
  };

  beforeEach(async () => {
    await TestBed.configureTestingModule({
      imports: [EvalsPageComponent, HttpClientTestingModule, NoopAnimationsModule]
    }).compileComponents();

    fixture = TestBed.createComponent(EvalsPageComponent);
    component = fixture.componentInstance;
    httpMock = TestBed.inject(HttpTestingController);
    fixture.detectChanges();

    httpMock.expectOne('/api/agents/chat/evals/catalog').flush(mockCatalog);
    httpMock.expectOne('/api/agents/chat/evals/jobs?status=all').flush(emptyJobs);
    httpMock.expectOne('/api/agents/chat/evals/reports?limit=150').flush(mockReports);
    httpMock.expectOne('/api/agents/chat/evals/models').flush({
      ok: true,
      localModels: [
        {
          id: 'qwen2.5-7b-local',
          label: 'qwen2.5-7b-local (running local)',
          kind: 'local',
          provider: 'kompile-serving',
          runner: 'kompile-serving',
          running: true,
          apiBase: 'http://127.0.0.1:8080/v1',
          kvCacheQuantFormat: 'FP8_E4M3'
        }
      ],
      remoteModels: [
        {
          id: 'opus',
          label: 'Claude Opus (Anthropic)',
          kind: 'remote',
          provider: 'anthropic',
          auth: 'oauth',
          inputPricePer1M: 15.0,
          outputPricePer1M: 75.0
        }
      ],
      tcoPresets: [
        {
          id: 'b300-8x-kv100-lowpower',
          label: '8x B300 + 4x KV100',
          remoteApiMode: false,
          gpuServerCapexUsd: 320000,
          kvOffloadCapexUsd: 96000,
          amortizationMonths: 36,
          gpuPowerKw: 12.0,
          kvOffloadPowerKw: 2.4,
          pue: 1.25,
          electricityUsdPerKwh: 0.08,
          gpuRackU: 8,
          kvOffloadRackU: 8,
          coloUsdPerUMonth: 90,
          utilization: 0.70,
          premiumSellPricePer1M: 3.0
        }
      ]
    });
    fixture.detectChanges();
  });

  afterEach(() => {
    fixture.destroy();
    httpMock.verify();
  });

  it('loads catalog, presets, and saved reports on init', () => {
    expect(component.totalSuites).toBe(2);
    expect(component.reports.length).toBe(1);
    expect(component.selectedSuiteId).toBe('graph');
  });

  it('applies a preset, previews command, and launches an eval job', () => {
    component.applyPreset(mockCatalog.presets[0]);
    expect(component.selectedSuiteId).toBe('hotpotqa');
    expect(component.crawlCorpus).toBeTrue();

    component.previewCommand();
    const dryReq = httpMock.expectOne('/api/agents/chat/evals/run');
    expect(dryReq.request.method).toBe('POST');
    expect(dryReq.request.body.dryRun).toBeTrue();
    expect(dryReq.request.body.suite).toBe('hotpotqa');
    dryReq.flush({ ok: true, dryRun: true, commandLine: 'evals/run.sh hotpotqa --limit 12' });
    expect(component.dryRunCommand).toContain('evals/run.sh hotpotqa');

    component.runEval();
    const runReq = httpMock.expectOne('/api/agents/chat/evals/run');
    expect(runReq.request.body.dryRun).toBeUndefined();
    runReq.flush({
      ok: true,
      job: {
        jobId: 'hotpotqa-1',
        suite: 'hotpotqa',
        family: 'multihop',
        status: 'running',
        pid: 4242,
        startedAt: '2026-12-17T00:00:00Z'
      }
    });
    expect(component.activeTabIndex).toBe(1);
    httpMock.expectOne('/api/agents/chat/evals/jobs?status=all').flush({
      ...emptyJobs,
      total: 1,
      running: 1,
      jobs: [{
        jobId: 'hotpotqa-1',
        suite: 'hotpotqa',
        family: 'multihop',
        status: 'running',
        pid: 4242,
        startedAt: '2026-12-17T00:00:00Z'
      }]
    });
    httpMock.expectOne('/api/agents/chat/evals/jobs/hotpotqa-1?tail=150').flush({
      ok: true,
      job: {
        jobId: 'hotpotqa-1',
        suite: 'hotpotqa',
        family: 'multihop',
        status: 'running',
        pid: 4242,
        startedAt: '2026-12-17T00:00:00Z',
        logTail: 'Evaluating 1/12'
      }
    });
    expect(component.selectedJob?.logTail).toContain('Evaluating 1/12');
  });

  it('opens a saved report detail', () => {
    component.openReport('hotpotqa-smoke');
    const req = httpMock.expectOne('/api/agents/chat/evals/reports/hotpotqa-smoke');
    req.flush({
      ok: true,
      reportId: 'hotpotqa-smoke',
      jsonPath: '/repo/evals/multihop/runs/hotpotqa-smoke-compare.json',
      modifiedAt: '2026-12-17T00:00:00Z',
      markdown: '# HotpotQA Report',
      report: {
        track: 'hotpotqa',
        arms: [{ arm: 'rag', totalCases: 12, errors: 0, primaryScore: 0.85, primaryMetricName: 'Token F1' }]
      }
    });
    expect(component.activeTabIndex).toBe(2);
    expect(component.selectedReport?.markdown).toContain('HotpotQA Report');
  });

  it('picks local or remote models and builds long-context economics extraArgs', () => {
    component.selectedSuiteId = 'long-context-economics';
    expect(component.isLongContextSuite).toBeTrue();

    component.onPickModel(component.modelOptionKey(component.localModels[0]));
    expect(component.model).toBe('qwen2.5-7b-local');
    expect(component.provider).toBe('kompile-serving');
    expect(component.apiBase).toBe('http://127.0.0.1:8080/v1');

    const req = component.buildRunRequest(true);
    expect(req.extraArgs).toContain('--context-buckets');
    expect(req.extraArgs).toContain('--slo-ttft-ms');
    expect(req.extraArgs).toContain('--quality-floor');
    expect(req.extraArgs).toContain('--tco-preset');

    component.onPickModel(component.modelOptionKey(component.remoteModels[0]));
    expect(component.model).toBe('opus');
    expect(component.provider).toBe('anthropic');
    expect(component.lcTcoPreset).toBe('remote-api');
  });

  it('computes live what-if TCO, margin, and Pareto points for long-context economics reports', () => {
    component.openReport('lc-smoke');
    httpMock.expectOne('/api/agents/chat/evals/reports/lc-smoke').flush({
      ok: true,
      reportId: 'lc-smoke',
      jsonPath: '/repo/evals/long-context/runs/lc-smoke-compare.json',
      modifiedAt: '2026-12-22T00:00:00Z',
      report: { track: 'long-context-economics', arms: [] },
      economics: {
        schema: 'kompile-long-context-economics/1',
        suite: 'long-context-economics',
        generatedAt: '2026-12-22T00:00:00Z',
        baselineArm: 'bf16-baseline',
        targetModel: 'qwen2.5-7b-local',
        targetProvider: 'kompile-serving',
        targetRunner: 'kompile-serving',
        contextBuckets: [4096, 32768],
        concurrencyLevels: [1, 4],
        sloTtftMs: 2500,
        sloTpotMs: 50,
        qualityFloorRatio: 0.98,
        tcoConfig: {
          id: 'b300-8x-kv100-lowpower',
          label: '8x B300 + 4x KV100',
          remoteApiMode: false,
          gpuServerCapexUsd: 320000,
          kvOffloadCapexUsd: 96000,
          amortizationMonths: 36,
          gpuPowerKw: 12,
          kvOffloadPowerKw: 2.4,
          pue: 1.25,
          electricityUsdPerKwh: 0.08,
          gpuRackU: 8,
          kvOffloadRackU: 8,
          coloUsdPerUMonth: 90,
          utilization: 0.7,
          premiumSellPricePer1M: 3.0
        },
        qualityByContext: [
          {
            arm: 'bf16-baseline', contextTokens: 4096, rulerNiahScore: 1, rulerVtScore: 1,
            mrcrScore: 1, longBenchV2Score: 1, compositeQuality: 1, klAvailable: true,
            meanKlDivergence: 0, p95KlDivergence: 0, perplexityDriftPct: 0, top1AgreementRate: 1,
            meetsQualityFloor: true, evaluatedCases: 4, errors: 0
          },
          {
            arm: 'bf16-baseline', contextTokens: 32768, rulerNiahScore: 0.99, rulerVtScore: 0.99,
            mrcrScore: 0.99, longBenchV2Score: 0.99, compositeQuality: 0.99, klAvailable: true,
            meanKlDivergence: 0, p95KlDivergence: 0, perplexityDriftPct: 0, top1AgreementRate: 1,
            meetsQualityFloor: true, evaluatedCases: 4, errors: 0
          }
        ],
        goodputMatrix: [],
        armEconomics: [
          {
            arm: 'bf16-baseline', maxContextTokens: 32768, qualityAtMaxContext: 0.99,
            meanQualityAcrossBuckets: 0.995, meetsQualityFloorAtMaxContext: true,
            peakValidGoodputTokPerSec: 12000, peakInteractivityTokPerSec: 80,
            meanKlDivergence: 0, perplexityDriftPct: 0, bestCostPer1MValidSlaTokensUsd: 0.62,
            grossMarginUsdPer1M: 2.38, grossMarginPct: 79.3, roiMultipleVsBaseline: 1.0,
            capexPerHourUsd: 15.8, powerOpexPerHourUsd: 1.44, coloOpexPerHourUsd: 1.97,
            kvChassisDragPerHourUsd: 4.88, totalHourlyCostUsd: 19.21,
            kvCacheQuantFormat: 'NONE', hostSwapEnabled: false, peakKvPoolUtilization: 0.45
          }
        ],
        paretoQualityCost: [
          {
            id: 'bf16@32K/c4', arm: 'bf16-baseline', contextTokens: 32768, concurrency: 4,
            qualityScore: 0.99, interactivityTokPerSec: 80, costPer1MValidSlaTokensUsd: 0.62,
            meetsQualityFloor: true, paretoOptimal: true
          }
        ],
        paretoInteractivityCost: [
          {
            id: 'bf16@32K/c4', arm: 'bf16-baseline', contextTokens: 32768, concurrency: 4,
            qualityScore: 0.99, interactivityTokPerSec: 80, costPer1MValidSlaTokensUsd: 0.62,
            meetsQualityFloor: true, paretoOptimal: true
          }
        ]
      }
    });
    fixture.detectChanges();
    const econ = component.selectedReport!.economics!;
    expect(component.qualityCurveSeries(econ).length).toBe(1);
    expect(component.paretoChartPoints(econ).dots.length).toBe(1);
    const rows = component.whatIfArmRows(econ);
    expect(rows.length).toBe(1);
    expect(rows[0].marginPct).toBeGreaterThan(50);
  });

  it('loads federated categories, tracker records, leaderboard, and remote peer reports', () => {
    component.onTabChange(3);
    httpMock.expectOne('/api/agents/chat/evals/categories?peer=all').flush({
      ok: true,
      totalCategories: 10,
      populatedCategories: 1,
      totalRecords: 1,
      peersQueried: ['local', 'gpu-box'],
      categories: [
        {
          id: 'coding',
          label: 'Coding & Software Engineering',
          description: 'Code tasks',
          aliases: ['code'],
          families: ['core'],
          suiteCount: 1,
          recordCount: 1,
          modelCount: 1,
          peers: ['gpu-box'],
          bestModel: 'qwen3-coder-32b',
          bestProvider: 'kompile-serving',
          bestPeer: 'gpu-box',
          bestScore: 0.94
        }
      ]
    });
    httpMock.expectOne('/api/agents/chat/evals/tracker?peer=all&sortBy=recent&limit=100').flush({
      ok: true,
      total: 1,
      returned: 1,
      offset: 0,
      limit: 100,
      peersQueried: ['local', 'gpu-box'],
      records: [
        {
          recordId: 'builtin:coding-1:default',
          source: 'builtin-report',
          category: 'coding',
          tags: [],
          family: 'core',
          suiteId: 'coding',
          arm: 'default',
          model: 'qwen3-coder-32b',
          provider: 'kompile-serving',
          peer: 'gpu-box',
          localModel: true,
          score: 0.94,
          primaryMetricName: 'pass_rate',
          primaryMetricRaw: 0.94,
          passedCases: 47,
          totalCases: 50,
          errorCount: 0,
          tokensPerSec: 82.0,
          reportId: 'coding-1',
          recordedAt: '2026-12-26T00:00:00Z'
        }
      ]
    });
    httpMock.expectOne('/api/agents/chat/evals/leaderboard?peer=all&limit=30').flush({
      ok: true,
      count: 1,
      rankings: [
        {
          category: 'coding',
          model: 'qwen3-coder-32b',
          provider: 'kompile-serving',
          peer: 'gpu-box',
          localModel: true,
          meanScore: 0.94,
          confidenceAdjustedScore: 0.80,
          sampleCount: 1,
          totalCases: 50,
          totalErrors: 0,
          errorRate: 0,
          avgTokensPerSec: 82.0
        }
      ]
    });

    expect(component.categorySummaries.length).toBe(1);
    expect(component.trackerRecords[0].peer).toBe('gpu-box');
    expect(component.leaderboardRows[0].model).toBe('qwen3-coder-32b');

    component.openTrackedReport(component.trackerRecords[0]);
    httpMock.expectOne('/api/agents/chat/evals/peers/gpu-box/reports/coding-1').flush({
      ok: true,
      reportId: 'coding-1',
      jsonPath: '/remote/coding-1-compare.json',
      modifiedAt: '2026-12-26T00:00:00Z',
      report: { track: 'coding', arms: [] }
    });
    expect(component.activeTabIndex).toBe(2);
    expect(component.selectedReport?.reportId).toBe('coding-1');
  });

  it('probes live peer resources and schedules a task by category', () => {
    component.onTabChange(4);
    httpMock.expectOne('/api/agents/chat/evals/peers/resources?peer=all').flush({
      ok: true,
      peerCount: 2,
      onlineCount: 2,
      peers: [
        {
          peer: 'gpu-box',
          hostname: 'gpu-host',
          online: true,
          allowModels: true,
          allowEvals: true,
          allowHostControl: false,
          cpuCores: 20,
          cpuLoad: 0.1,
          loadAverage1m: 0.5,
          ramTotalMb: 128000,
          ramFreeMb: 100000,
          totalVramMb: 65536,
          freeVramMb: 48000,
          gpus: [],
          activeAgents: 0,
          runningEvalJobs: 0,
          runningModels: ['qwen3-coder-32b'],
          installedModels: ['qwen3-coder-32b'],
          availabilityScore: 0.91,
          status: 'idle',
          sampledAt: '2026-12-26T00:00:00Z'
        }
      ]
    });
    httpMock.expectOne('/api/agents/chat/evals/categories?peer=all').flush({
      ok: true,
      totalCategories: 10,
      populatedCategories: 0,
      totalRecords: 0,
      categories: []
    });
    expect(component.peerResources.length).toBe(1);

    component.scheduleTaskType = 'coding';
    component.scheduleLocalOnly = true;
    component.runPeerSchedule();
    const schedReq = httpMock.expectOne('/api/agents/chat/evals/schedule');
    expect(schedReq.request.method).toBe('POST');
    expect(schedReq.request.body.taskType).toBe('coding');
    expect(schedReq.request.body.localOnly).toBeTrue();
    schedReq.flush({
      ok: true,
      category: { id: 'coding', label: 'Coding & Software Engineering', description: 'Code tasks' },
      hasRecommendation: true,
      candidateCount: 1,
      recommended: {
        peer: 'gpu-box',
        hostname: 'gpu-host',
        model: 'qwen3-coder-32b',
        provider: 'kompile-serving',
        localModel: true,
        warmModel: true,
        dispatchTarget: 'peer://gpu-box/qwen3-coder-32b',
        compositeScore: 0.91,
        qualityScore: 0.90,
        availabilityScore: 0.91,
        performanceScore: 0.95,
        evidenceSource: 'category-eval',
        evalSampleCount: 2,
        evalMeanScore: 0.94,
        peerStatus: 'idle',
        peerFreeVramMb: 48000,
        peerFreeRamMb: 100000,
        peerCpuLoad: 0.1,
        reason: 'coding quality 90%'
      },
      rankedCandidates: [],
      rejectedCandidates: [],
      peerResources: []
    });
    expect(component.scheduleDecision?.recommended?.dispatchTarget).toBe('peer://gpu-box/qwen3-coder-32b');
  });
});

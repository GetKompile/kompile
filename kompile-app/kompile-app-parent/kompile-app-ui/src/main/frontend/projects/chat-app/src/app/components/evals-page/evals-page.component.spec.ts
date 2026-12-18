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
});

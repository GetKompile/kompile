/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { HttpClientTestingModule, HttpTestingController } from '@angular/common/http/testing';
import { NoopAnimationsModule } from '@angular/platform-browser/animations';
import { ActivatedRoute, Router, convertToParamMap } from '@angular/router';
import { BehaviorSubject } from 'rxjs';
import { ModelWorkflowsPageComponent } from './model-workflows-page.component';

describe('ModelWorkflowsPageComponent', () => {
  let fixture: ComponentFixture<ModelWorkflowsPageComponent>;
  let component: ModelWorkflowsPageComponent;
  let http: HttpTestingController;
  let routerSpy: jasmine.SpyObj<Router>;

  const sampleCatalog = {
    ok: true,
    localRuntimeInstalled: true,
    stagingHealthy: false,
    catalogCount: 2,
    workflows: [
      {
        id: 'finetune',
        label: 'Fine-Tune (SFT / PEFT)',
        description: 'Supervised fine-tuning',
        requiresDataset: true,
        supportsPeft: true,
        supportsTeacher: false,
        supportsReward: false,
        producesModel: true,
        defaultOutputSuffix: '-finetuned'
      },
      {
        id: 'abliterate',
        label: 'Abliterate (Refusal Removal)',
        description: 'Training-free refusal direction removal',
        requiresDataset: false,
        supportsPeft: false,
        supportsTeacher: false,
        supportsReward: false,
        producesModel: true,
        defaultOutputSuffix: '-abliterated'
      }
    ],
    peftTypes: ['FULL', 'LORA', 'QLORA', 'DORA'],
    alignmentAlgorithms: ['DPO', 'ORPO', 'GRPO'],
    abliterationMethods: ['PROJECTED', 'DIFF_IN_MEANS', 'PCA'],
    abliterationLayerStrategies: ['BEST_SINGLE', 'TOP_K', 'ALL_LAYERS'],
    optimizationProfiles: ['DEFAULT', 'INFERENCE', 'QUANTIZATION'],
    quantizationDtypes: ['fp32', 'fp16', 'bf16'],
    evalBenchmarks: ['perplexity', 'mmlu'],
    models: [
      {
        id: 'Qwen/Qwen2.5-0.5B-Instruct',
        source: 'hf-cache',
        sizeBytes: 500_000_000,
        serving: false,
        deployable: true,
        removable: true
      },
      {
        id: 'qwen-abliterated',
        source: 'local-catalog',
        workflowType: 'ABLITERATION',
        baseModelId: 'Qwen/Qwen2.5-0.5B-Instruct',
        artifactKind: 'MODEL',
        deployable: true,
        sizeBytes: 512_000_000,
        serving: false,
        removable: true
      }
    ]
  };

  beforeEach(async () => {
    routerSpy = jasmine.createSpyObj<Router>('Router', ['navigate']);
    await TestBed.configureTestingModule({
      imports: [ModelWorkflowsPageComponent, HttpClientTestingModule, NoopAnimationsModule],
      providers: [
        { provide: Router, useValue: routerSpy },
        {
          provide: ActivatedRoute,
          useValue: { queryParamMap: new BehaviorSubject(convertToParamMap({})) }
        }
      ]
    }).compileComponents();

    fixture = TestBed.createComponent(ModelWorkflowsPageComponent);
    component = fixture.componentInstance;
    http = TestBed.inject(HttpTestingController);
  });

  afterEach(() => {
    http.verify();
  });

  function flushLocalModelsInit(): void {
    http.expectOne('/api/agents/chat/sources/local-models/status').flush({
      ok: true,
      localRuntimeInstalled: true,
      modelServingInstalled: true,
      stagingHealthy: false,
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
    http.expectOne('/api/agents/chat/sources/local-models/starts').flush({ ok: true, count: 0, starts: [] });
  }

  it('loads workflow catalog and jobs on init and launches abliteration saving to local catalog', () => {
    fixture.detectChanges();

    http.expectOne('/api/agents/chat/models/workflows/catalog').flush(sampleCatalog);
    http.expectOne('/api/agents/chat/models/workflows/jobs?status=all').flush({ ok: true, count: 0, jobs: [] });
    flushLocalModelsInit();

    expect(component.catalog?.workflows.length).toBe(2);
    expect(component.baseModelId).toBe('Qwen/Qwen2.5-0.5B-Instruct');

    component.selectWorkflow('abliterate');
    component.outputModelId = 'qwen-ablit-v2';
    component.ablationStrength = 0.85;
    component.dryRun = true;
    component.launchWorkflow();

    const runReq = http.expectOne('/api/agents/chat/models/workflows/run');
    expect(runReq.request.method).toBe('POST');
    expect(runReq.request.body.workflowType).toBe('abliterate');
    expect(runReq.request.body.baseModelId).toBe('Qwen/Qwen2.5-0.5B-Instruct');
    expect(runReq.request.body.outputModelId).toBe('qwen-ablit-v2');
    expect(runReq.request.body.saveToCatalog).toBeTrue();
    expect(runReq.request.body.ablationStrength).toBe(0.85);
    runReq.flush({
      ok: true,
      dryRun: true,
      jobId: 'wf-ablit-1',
      workflowType: 'ABLITERATE',
      status: 'DRY_RUN',
      outputModelId: 'qwen-ablit-v2'
    });

    expect(component.selectedJob?.jobId).toBe('wf-ablit-1');
  });

  it('navigates to chat with kompile-local provider when clicking Use in Chat on a catalog model', () => {
    fixture.detectChanges();
    http.expectOne('/api/agents/chat/models/workflows/catalog').flush(sampleCatalog);
    http.expectOne('/api/agents/chat/models/workflows/jobs?status=all').flush({ ok: true, count: 0, jobs: [] });
    flushLocalModelsInit();

    component.useInChat('qwen-abliterated');
    expect(routerSpy.navigate).toHaveBeenCalledWith(['/chat'], {
      queryParams: { provider: 'kompile-local', model: 'qwen-abliterated' }
    });
  });

  it('registers an external artifact into the local model catalog', () => {
    fixture.detectChanges();
    http.expectOne('/api/agents/chat/models/workflows/catalog').flush(sampleCatalog);
    http.expectOne('/api/agents/chat/models/workflows/jobs?status=all').flush({ ok: true, count: 0, jobs: [] });
    flushLocalModelsInit();

    component.regModelId = 'my-ft-model';
    component.regSourcePath = '/tmp/out/my-ft-model.sdz';
    component.regWorkflowType = 'FINETUNE';
    component.registerExternalModel();

    const regReq = http.expectOne('/api/agents/chat/models/catalog/register');
    expect(regReq.request.method).toBe('POST');
    expect(regReq.request.body.modelId).toBe('my-ft-model');
    regReq.flush({ ok: true, message: 'Registered my-ft-model' });

    // Refreshes catalog after registration
    http.expectOne('/api/agents/chat/models/workflows/catalog').flush(sampleCatalog);
  });
});

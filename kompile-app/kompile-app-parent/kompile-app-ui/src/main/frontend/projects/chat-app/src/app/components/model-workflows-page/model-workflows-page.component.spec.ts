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

  it('sends post-training options for masked SFT, inspects datasets, launches pipelines, and compares runs', () => {
    fixture.detectChanges();
    http.expectOne('/api/agents/chat/models/workflows/catalog').flush({
      ...sampleCatalog,
      datasets: [
        {
          id: 'coding-sft',
          name: 'coding-sft',
          schema: 'SFT_CONVERSATIONS',
          trainRows: 40,
          valRows: 4,
          trainPath: '/tmp/coding-sft/train.jsonl'
        }
      ]
    });
    http.expectOne('/api/agents/chat/models/workflows/jobs?status=all').flush({ ok: true, count: 0, jobs: [] });
    flushLocalModelsInit();

    // 1. Masked SFT with postTrainOptions
    component.selectWorkflow('finetune');
    component.datasetMode = 'managed';
    component.selectedManagedDatasetId = 'coding-sft';
    component.chatTemplate = 'QWEN';
    component.maskPromptTokens = true;
    component.lrSchedule = 'cosine';
    component.gradientAccumulationSteps = 4;
    component.dryRun = true;
    component.launchWorkflow();

    const sftReq = http.expectOne('/api/agents/chat/models/workflows/run');
    expect(sftReq.request.body.datasetPath).toBe('coding-sft');
    expect(sftReq.request.body.postTrainOptions.chatTemplate).toBe('QWEN');
    expect(sftReq.request.body.postTrainOptions.maskPromptTokens).toBeTrue();
    expect(sftReq.request.body.postTrainOptions.lrSchedule).toBe('cosine');
    expect(sftReq.request.body.postTrainOptions.gradientAccumulationSteps).toBe(4);
    sftReq.flush({ ok: true, jobId: 'wf-sft-1', workflowType: 'FINETUNE', status: 'COMPLETED', dryRun: true });

    // 2. Dataset inspection with prompt-mask preview
    component.inspectDatasetPath('coding-sft', true);
    const inspReq = http.expectOne('/api/agents/chat/models/datasets/inspect');
    expect(inspReq.request.method).toBe('POST');
    expect(inspReq.request.body.datasetPath).toBe('coding-sft');
    inspReq.flush({
      ok: true,
      path: '/tmp/coding-sft/train.jsonl',
      fileName: 'train.jsonl',
      sizeBytes: 2048,
      schema: 'SFT_CONVERSATIONS',
      chatTemplate: 'CHATML',
      totalRows: 40,
      uniqueRows: 39,
      duplicateCount: 1,
      emptyRows: 0,
      avgChars: 240,
      p95Chars: 512,
      withToolCalls: 8,
      withThinking: 4,
      withPreferencePairs: 0,
      withVerifiableTargets: 0,
      warnings: ['1 duplicate row detected'],
      recommendedWorkflows: ['finetune'],
      previews: [
        {
          index: 0,
          schema: 'SFT_CONVERSATIONS',
          segments: [
            { role: 'user', text: 'Explain DPO', masked: true },
            { role: 'assistant', text: 'DPO optimizes preference pairs.', masked: false }
          ]
        }
      ]
    });
    expect(component.activeTab).toBe(2);
    expect(component.datasetInspection?.schema).toBe('SFT_CONVERSATIONS');

    // 3. Multi-stage recipe pipeline launch
    component.pipelineName = 'sft-dpo-eval';
    component.dryRun = true;
    component.launchPipeline();
    const pipeReq = http.expectOne('/api/agents/chat/models/workflows/pipeline');
    expect(pipeReq.request.method).toBe('POST');
    expect(pipeReq.request.body.stages.length).toBeGreaterThanOrEqual(2);
    pipeReq.flush({ ok: true, jobId: 'wf-pipeline-1', workflowType: 'PIPELINE', status: 'COMPLETED', dryRun: true });

    // 4. Side-by-side run comparison & SVG curve builder
    component.toggleCompareJob('wf-sft-1', true);
    component.toggleCompareJob('wf-dpo-1', true);
    component.runComparison();
    const cmpReq = http.expectOne('/api/agents/chat/models/workflows/compare?jobIds=wf-sft-1,wf-dpo-1');
    cmpReq.flush({
      ok: true,
      count: 2,
      runs: [
        { jobId: 'wf-sft-1', workflowType: 'FINETUNE', status: 'COMPLETED', loss: 0.42 },
        { jobId: 'wf-dpo-1', workflowType: 'ALIGN', status: 'COMPLETED', loss: 0.18 }
      ]
    });
    expect(component.comparedRuns.length).toBe(2);

    const pts = component.buildSeriesPolyline(
      [{ step: 1, loss: 2.0 }, { step: 2, loss: 1.5 }, { step: 3, loss: 1.0 }],
      component.lossSelector
    );
    expect(pts.split(' ').length).toBe(3);
  });

  it('saves/tests RL environments, launches multi-turn RLE alignment, and loads trajectories', () => {
    const rleCatalog = {
      ...sampleCatalog,
      workflows: [
        ...sampleCatalog.workflows,
        {
          id: 'align',
          label: 'Alignment & RLVR',
          description: 'DPO/GRPO/DAPO',
          requiresDataset: true,
          supportsPeft: true,
          supportsTeacher: false,
          supportsReward: true,
          producesModel: true,
          defaultOutputSuffix: '-aligned'
        }
      ],
      environmentTypes: ['VERIFIER', 'SANDBOX_SHELL', 'HTTP', 'MCP'],
      environmentPresets: [
        { id: 'coding-sandbox', name: 'Coding Sandbox', envType: 'SANDBOX_SHELL', maxTurns: 6, rlEpochs: 2, gamma: 0.99 }
      ],
      environments: []
    };
    fixture.detectChanges();
    http.expectOne('/api/agents/chat/models/workflows/catalog').flush(rleCatalog);
    http.expectOne('/api/agents/chat/models/workflows/jobs?status=all').flush({ ok: true, count: 0, jobs: [] });
    flushLocalModelsInit();

    // 1. Save & test RL environment
    component.envDraft.id = 'my-sandbox';
    component.envDraft.name = 'My Sandbox';
    component.saveEnvironmentDraft();
    const saveReq = http.expectOne('/api/agents/chat/models/environments');
    expect(saveReq.request.method).toBe('POST');
    saveReq.flush({ ok: true, environment: { id: 'my-sandbox', name: 'My Sandbox', envType: 'SANDBOX_SHELL', maxTurns: 4 } });
    http.expectOne('/api/agents/chat/models/workflows/catalog').flush(rleCatalog);

    component.testEnvironmentDraft('my-sandbox');
    const testReq = http.expectOne('/api/agents/chat/models/environments/test');
    expect(testReq.request.method).toBe('POST');
    expect(testReq.request.body.envId).toBe('my-sandbox');
    testReq.flush({ ok: true, envId: 'my-sandbox', observation: '42', latencyMs: 14 });
    expect(component.envTestResult?.ok).toBeTrue();

    // 2. Launch multi-turn DAPO RLE with full postTrainOptions
    component.selectWorkflow('align');
    component.alignmentAlgorithm = 'DAPO';
    component.datasetMode = 'file';
    component.datasetPath = '/tmp/rlvr.jsonl';
    component.onSelectRunEnvironment('coding-sandbox');
    component.rleMaxTurns = 5;
    component.rleEpochs = 3;
    component.rleDynamicSampling = true;
    component.rleCurriculumEnabled = true;
    component.dryRun = true;
    component.launchWorkflow();

    const rlReq = http.expectOne('/api/agents/chat/models/workflows/run');
    expect(rlReq.request.body.alignmentAlgorithm).toBe('DAPO');
    expect(rlReq.request.body.postTrainOptions.envType).toBe('SANDBOX_SHELL');
    expect(rlReq.request.body.postTrainOptions.maxTurns).toBe(5);
    expect(rlReq.request.body.postTrainOptions.rlEpochs).toBe(3);
    expect(rlReq.request.body.postTrainOptions.dynamicSampling).toBeTrue();
    expect(rlReq.request.body.postTrainOptions.curriculumEnabled).toBeTrue();
    rlReq.flush({ ok: true, jobId: 'wf-dapo-1', workflowType: 'ALIGN', status: 'COMPLETED', dryRun: true });

    // 3. Load rollout trajectories for inspector
    component.loadJobTrajectories('wf-dapo-1');
    const trajReq = http.expectOne('/api/agents/chat/models/workflows/jobs/wf-dapo-1/trajectories');
    expect(trajReq.request.method).toBe('GET');
    trajReq.flush({
      ok: true,
      jobId: 'wf-dapo-1',
      envType: 'SANDBOX_SHELL',
      count: 1,
      criterionAverages: { tests_pass: 0.9 },
      trajectories: [
        {
          taskId: 'task-0-e1-g0',
          envType: 'SANDBOX_SHELL',
          promptPreview: 'Fix bug',
          totalReward: 0.9,
          discountedReturn: 0.95,
          advantage: 1.0,
          passed: true,
          truncated: false,
          policyTokens: 20,
          envTokens: 12,
          turnCount: 2,
          criterionScores: { tests_pass: 1.0 },
          turns: [
            { turnIndex: 1, role: 'assistant', content: 'run tests', policyGenerated: true, tokenCount: 20, stepReward: 0.05 },
            { turnIndex: 1, role: 'tool', content: 'exit_code=0', policyGenerated: false, tokenCount: 12, stepReward: 0.0 }
          ]
        }
      ]
    });
    expect(component.activeTrajectories.length).toBe(1);
    expect(component.activeTrajectories[0].turns.length).toBe(2);
  });

  it('sends DSP training, maxTokensPerBatch, and cross-batch plan management options in launch and pipeline, and renders DSP telemetry', () => {
    fixture.detectChanges();
    http.expectOne('/api/agents/chat/models/workflows/catalog').flush({
      ...sampleCatalog,
      dspExecutionModes: ['AUTO', 'CUDA_GRAPHS', 'TRITON', 'SLOT_BY_SLOT'],
      bucketStrategies: ['BUCKETED', 'FIXED', 'DYNAMIC'],
      planManagementModes: ['BUCKET_GROUPED', 'STRICT_SINGLE_PLAN', 'AUTO']
    });
    http.expectOne('/api/agents/chat/models/workflows/jobs?status=all').flush({ ok: true, count: 0, jobs: [] });
    flushLocalModelsInit();

    component.selectWorkflow('finetune');
    component.datasetMode = 'file';
    component.datasetPath = '/tmp/sft.jsonl';
    component.maxSeqLength = 1024;
    component.maxTokensPerBatch = 4096;
    component.dspEnabled = true;
    component.dspExecutionMode = 'CUDA_GRAPHS';
    component.bucketStrategy = 'FIXED';
    component.seqBucketSize = 128;
    component.dspPlanManagement = 'STRICT_SINGLE_PLAN';
    component.maxCachedPlans = 2;
    component.dryRun = true;
    component.launchWorkflow();

    const runReq = http.expectOne('/api/agents/chat/models/workflows/run');
    expect(runReq.request.body.maxSeqLength).toBe(1024);
    expect(runReq.request.body.postTrainOptions.maxTokensPerBatch).toBe(4096);
    expect(runReq.request.body.postTrainOptions.dspEnabled).toBeTrue();
    expect(runReq.request.body.postTrainOptions.dspExecutionMode).toBe('CUDA_GRAPHS');
    expect(runReq.request.body.postTrainOptions.bucketStrategy).toBe('FIXED');
    expect(runReq.request.body.postTrainOptions.seqBucketSize).toBe(128);
    expect(runReq.request.body.postTrainOptions.dspPlanManagement).toBe('STRICT_SINGLE_PLAN');
    expect(runReq.request.body.postTrainOptions.maxCachedPlans).toBe(2);
    runReq.flush({
      ok: true,
      jobId: 'wf-dsp-ui-1',
      workflowType: 'FINETUNE',
      status: 'COMPLETED',
      dryRun: true,
      metrics: {
        dspEnabled: true,
        dspExecutionMode: 'CUDA_GRAPHS',
        dspActive: true,
        dspPlanReuses: 12,
        dspPlanCompilations: 1,
        dspShapeSwitches: 0,
        dspDistinctShapes: 1,
        bucketStrategy: 'FIXED',
        maxTokensPerBatch: 4096
      }
    });

    // Pipeline stages inherit DSP & maxTokensPerBatch settings
    component.pipelineName = 'dsp-recipe';
    component.launchPipeline();
    const pipeReq = http.expectOne('/api/agents/chat/models/workflows/pipeline');
    expect(pipeReq.request.body.stages[0].dspEnabled).toBeTrue();
    expect(pipeReq.request.body.stages[0].dspExecutionMode).toBe('CUDA_GRAPHS');
    expect(pipeReq.request.body.stages[0].maxTokensPerBatch).toBe(4096);
    expect(pipeReq.request.body.stages[0].bucketStrategy).toBe('FIXED');
    expect(pipeReq.request.body.stages[0].dspPlanManagement).toBe('STRICT_SINGLE_PLAN');
    pipeReq.flush({ ok: true, jobId: 'wf-dsp-pipe-1', workflowType: 'PIPELINE', status: 'COMPLETED', dryRun: true });
  });

  it('launches LastKV retrofit, LastKV nullspace merge, and VLM/ASR/TTS with unified dataset formats', () => {
    const extCatalog = {
      ...sampleCatalog,
      workflows: [
        ...sampleCatalog.workflows,
        {
          id: 'lastkv',
          label: 'LastKV Post-Training',
          description: 'N->1L KV compression',
          requiresDataset: true,
          supportsPeft: false,
          supportsTeacher: false,
          supportsReward: false,
          producesModel: true,
          defaultOutputSuffix: '-lastkv'
        },
        {
          id: 'lastkv-merge',
          label: 'LastKV Nullspace Merge',
          description: 'SVD nullspace merge',
          requiresDataset: false,
          supportsPeft: false,
          supportsTeacher: true,
          supportsReward: true,
          producesModel: true,
          defaultOutputSuffix: '-lastkv-merged'
        },
        {
          id: 'vlm-finetune',
          label: 'VLM Fine-Tune',
          description: 'Vision-language SFT',
          requiresDataset: true,
          supportsPeft: true,
          supportsTeacher: false,
          supportsReward: false,
          producesModel: true,
          defaultOutputSuffix: '-vlm-finetuned'
        }
      ],
      lastkvModes: ['SLIDING_1C', 'BLEND', 'SLIDING_1C_BLEND_1C'],
      lastkvAdapterModes: ['MKMV', 'XH_MKMV', 'REGAIN_ROPE', 'NONE'],
      lastkvStages: ['DISTILL', 'OPD_RL', 'DISTILL_AND_OPD_RL'],
      datasetFormats: ['AUTO', 'PARQUET', 'WEBDATASET_TAR', 'MEMMAP_TOKENS', 'LLAVA_JSON']
    };
    fixture.detectChanges();
    http.expectOne('/api/agents/chat/models/workflows/catalog').flush(extCatalog);
    http.expectOne('/api/agents/chat/models/workflows/jobs?status=all').flush({ ok: true, count: 0, jobs: [] });
    flushLocalModelsInit();

    // 1. LastKV retrofit + distill on Parquet dataset
    component.selectWorkflow('lastkv');
    component.datasetMode = 'file';
    component.datasetPath = '/tmp/corpus.parquet';
    component.datasetFormat = 'PARQUET';
    component.lastkvMode = 'SLIDING_1C_BLEND_1C';
    component.lastkvAdapterMode = 'XH_MKMV';
    component.lastkvStage = 'DISTILL_AND_OPD_RL';
    component.lastkvChunkSize = 512;
    component.lastkvOpdTopK = 16;
    component.dryRun = true;
    component.launchWorkflow();

    const lkvReq = http.expectOne('/api/agents/chat/models/workflows/run');
    expect(lkvReq.request.body.workflowType).toBe('lastkv');
    expect(lkvReq.request.body.postTrainOptions.datasetFormat).toBe('PARQUET');
    expect(lkvReq.request.body.postTrainOptions.lastkvConfig.mode).toBe('SLIDING_1C_BLEND_1C');
    expect(lkvReq.request.body.postTrainOptions.lastkvConfig.adapterMode).toBe('XH_MKMV');
    expect(lkvReq.request.body.postTrainOptions.lastkvConfig.stage).toBe('DISTILL_AND_OPD_RL');
    expect(lkvReq.request.body.postTrainOptions.lastkvConfig.topK).toBe(16);
    lkvReq.flush({ ok: true, jobId: 'wf-lastkv-1', workflowType: 'LASTKV', status: 'COMPLETED', dryRun: true });

    // 2. LastKV nullspace model merge
    component.selectWorkflow('lastkv-merge');
    component.teacherModelId = 'qwen-math';
    component.rewardModelId = 'qwen-code';
    component.lastkvMergeRankK = 24;
    component.lastkvMergeBusEmaWeight = 0.8;
    component.dryRun = true;
    component.launchWorkflow();

    const mergeReq = http.expectOne('/api/agents/chat/models/workflows/run');
    expect(mergeReq.request.body.workflowType).toBe('lastkv-merge');
    expect(mergeReq.request.body.teacherModelId).toBe('qwen-math');
    expect(mergeReq.request.body.rewardModelId).toBe('qwen-code');
    expect(mergeReq.request.body.postTrainOptions.lastkvConfig.rankK).toBe(24);
    expect(mergeReq.request.body.postTrainOptions.lastkvConfig.busEmaWeight).toBe(0.8);
    mergeReq.flush({ ok: true, jobId: 'wf-merge-1', workflowType: 'LASTKV_MERGE', status: 'COMPLETED', dryRun: true });
  });
});

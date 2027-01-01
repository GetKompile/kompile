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
import { Component, OnDestroy, OnInit, Optional } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { ActivatedRoute, Router } from '@angular/router';
import { Subscription } from 'rxjs';
import { finalize } from 'rxjs/operators';
import { MatButtonModule } from '@angular/material/button';
import { MatCardModule } from '@angular/material/card';
import { MatCheckboxModule } from '@angular/material/checkbox';
import { MatChipsModule } from '@angular/material/chips';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatIconModule } from '@angular/material/icon';
import { MatInputModule } from '@angular/material/input';
import { MatProgressBarModule } from '@angular/material/progress-bar';
import { MatProgressSpinnerModule } from '@angular/material/progress-spinner';
import { MatSelectModule } from '@angular/material/select';
import { MatSlideToggleModule } from '@angular/material/slide-toggle';
import { MatSnackBar, MatSnackBarModule } from '@angular/material/snack-bar';
import { MatTabsModule } from '@angular/material/tabs';
import { MatTooltipModule } from '@angular/material/tooltip';
import {
  DatasetInspectionResponse,
  HarnessModelWorkflowsService,
  JobTrajectoriesResponse,
  ManagedDataset,
  MetricHistoryPoint,
  ModelWorkflowCatalogResponse,
  ModelWorkflowJob,
  ModelWorkflowSpec,
  RecipePreset,
  RecipeStageSpec,
  RlEnvironmentSpec,
  RlEnvironmentTestResult,
  RolloutTrajectory,
  StartModelWorkflowRequest
} from './model-workflows-page.service';
import { HarnessSourcesService, LocalModelEntry } from '../sources-page/sources-page.service';
import { LocalModelsPanelComponent } from '../local-models-panel/local-models-panel.component';

@Component({
  selector: 'app-model-workflows-page',
  standalone: true,
  imports: [
    CommonModule,
    FormsModule,
    MatButtonModule,
    MatCardModule,
    MatCheckboxModule,
    MatChipsModule,
    MatFormFieldModule,
    MatIconModule,
    MatInputModule,
    MatProgressBarModule,
    MatProgressSpinnerModule,
    MatSelectModule,
    MatSlideToggleModule,
    MatSnackBarModule,
    MatTabsModule,
    MatTooltipModule,
    LocalModelsPanelComponent
  ],
  templateUrl: './model-workflows-page.component.html',
  styleUrls: ['./model-workflows-page.component.css', './post-training-studio.css']
})
export class ModelWorkflowsPageComponent implements OnInit, OnDestroy {
  // 0 = Installed & Serving, 1 = Studio & Post-Training, 2 = Datasets & Curation, 3 = Runs & Telemetry
  activeTab = 0;
  studioMode: 'single' | 'pipeline' = 'single';
  openDiagnosticsSection = false;

  loadingCatalog = false;
  loadingJobs = false;
  submitting = false;
  registering = false;
  modelActionBusyId: string | null = null;
  errorMessage = '';

  catalog: ModelWorkflowCatalogResponse | null = null;
  jobs: ModelWorkflowJob[] = [];
  jobStatusFilter = 'all';
  selectedJob: ModelWorkflowJob | null = null;

  // Single-stage Studio configuration
  selectedWorkflow = 'finetune';
  baseModelId = '';
  outputModelId = '';
  teacherModelId = '';
  rewardModelId = '';

  datasetMode: 'managed' | 'file' | 'sessions' = 'file';
  selectedManagedDatasetId = '';
  datasetPath = '';
  fromSessions = 'all';

  peftType = 'LORA';
  loraRank = 8;
  loraAlpha = 16;
  mergeAdapter = true;

  // Real SFT / shared post-training hyperparameters
  epochs = 2;
  batchSize = 2;
  learningRate = 2e-4;
  optimizer = 'adamw';
  lrSchedule = 'cosine';
  warmupRatio = 0.05;
  gradientAccumulationSteps = 2;
  maxGradNorm = 1.0;
  weightDecay = 0.01;
  maxSeqLength = 512;
  maxTokensPerBatch = 0;
  dspEnabled = true;
  dspExecutionMode = 'AUTO';
  bucketStrategy = 'BUCKETED';
  seqBucketSize = 64;
  dspPlanManagement = 'BUCKET_GROUPED';
  maxCachedPlans = 3;
  chatTemplate = 'AUTO';
  maskPromptTokens = true;
  valSplitRatio = 0.1;
  deduplicate = true;
  saveEverySteps = 0;

  // Abliteration options
  abliterationMethod = 'PROJECTED';
  layerSelection = 'BEST_SINGLE';
  topK = 3;
  ablationStrength = 1.0;
  winsorize = false;
  harmfulPromptsFile = '';
  harmlessPromptsFile = '';
  maxPrompts = 16;

  // Preference alignment & Online RLVR options
  alignmentAlgorithm = 'DPO';
  alignmentVariant = 'STANDARD';
  alignmentBeta = 0.1;
  simpoGamma = 0.5;
  orpoLambda = 0.1;
  klPenalty = 0.04;
  clipEpsilon = 0.2;
  clipEpsilonHigh = 0.28;
  groupSize = 4;
  rlvrMaxNewTokens = 64;
  rlvrTemperature = 0.8;
  verifierType = 'AUTO';
  verifierPattern = '';
  verifierCommand = '';

  // RL Environment (RLE) options for online RLVR
  selectedEnvId = '';
  rleEnvType = 'VERIFIER';
  rleMaxTurns = 1;
  rleEpochs = 2;
  rleGamma = 0.99;
  rleDynamicSampling = true;
  rleMaskTruncated = true;
  rleCurriculumEnabled = false;
  rleParallelRollouts = 2;
  rleReplayBufferSize = 8;
  rleHttpUrl = '';
  rleMcpUrl = '';
  rleVerifyCommand = '';

  // Managed RL Environments registry & tester
  environments: RlEnvironmentSpec[] = [];
  savingEnvironment = false;
  testingEnvironment = false;
  envTestResult: RlEnvironmentTestResult | null = null;
  envDraft: RlEnvironmentSpec = {
    id: '',
    name: '',
    envType: 'SANDBOX_SHELL',
    maxTurns: 4,
    useBubblewrap: true,
    disableNetwork: true,
    verifyCommand: 'sh test.sh',
    gamma: 0.99,
    rlEpochs: 2,
    dynamicSampling: true,
    maskTruncatedCompletions: true,
    rubric: [
      { name: 'primary_check', type: 'SANDBOX_COMMAND', weight: 0.8 },
      { name: 'no_loop', type: 'NO_REPEAT', weight: 0.2 }
    ]
  };

  // Rollout Trajectory Inspector
  selectedTrajectories: RolloutTrajectory[] = [];
  loadingTrajectories = false;
  trajectoryCriterionAverages: Record<string, number> = {};
  expandedTrajectoryIdx: number | null = 0;

  // Distillation options
  distillationTemperature = 2.0;
  distillationAlpha = 0.5;

  // Unified data format & memmap options
  datasetFormat = 'AUTO';
  memmapTokenWidth = 'INT32';

  // LastKV N->1L post-training options
  lastkvMode = 'SLIDING_1C';
  lastkvAdapterMode = 'MKMV';
  lastkvStage = 'DISTILL';
  lastkvChunkSize = 1024;
  lastkvSinkTokens = 0;
  lastkvDonorLayers = '';
  lastkvDynRank = 0;
  lastkvGatedDyn = false;
  lastkvBlendRatio: number | null = null;
  lastkvFreezeBackboneMlp = false;
  lastkvDeepChunkWeight = 4.0;
  lastkvCeWeight = 0.0;
  lastkvOpdTopK = 32;
  lastkvBetaOpd = 0.25;

  // LastKV Nullspace Model Merge options
  lastkvMergeRankK = 16;
  lastkvMergePrimaryScale = 1.0;
  lastkvMergeSecondaryScale = 1.0;
  lastkvMergeBusEmaWeight = 0.75;

  // VLM Fine-Tune options
  vlmVisionEncoderPath = '';
  vlmMediaRootDir = '';
  vlmImageSize = 224;
  vlmPatchSize = 14;
  vlmFreezeVisionEncoder = true;
  vlmTrainProjector = true;

  // ASR Fine-Tune options
  asrObjective = 'SEQ2SEQ';
  asrSampleRate = 16000;
  asrNumMelBins = 80;
  asrAudioRootDir = '';
  asrFreezeAudioEncoder = false;

  // TTS Fine-Tune options
  ttsSampleRate = 22050;
  ttsNumMelBins = 80;
  ttsFftSize = 1024;
  ttsHopLength = 256;

  // Optimization options
  optimizationProfile = 'INFERENCE';
  optimizationDtype = '';

  // Evaluation options
  evalBenchmark = 'verifiable';
  evalLimit = 32;
  evalMaxNewTokens = 64;
  compareBaseModelId = '';

  saveToCatalog = true;
  viaStaging = false;
  dryRun = false;
  tagsInput = '';

  // Multi-stage Recipe Pipeline Builder
  pipelineName = 'chat-sft-dpo-recipe';
  pipelineStages: RecipeStageSpec[] = [
    { name: 'Masked SFT', workflowType: 'finetune', peftType: 'LORA', epochs: 2, learningRate: 2e-4 },
    { name: 'DPO Alignment', workflowType: 'align', alignmentAlgorithm: 'DPO', alignmentBeta: 0.1, peftType: 'LORA', epochs: 1, learningRate: 5e-5 },
    { name: 'Eval Gate', workflowType: 'evaluate', evalBenchmark: 'verifiable', evalLimit: 32, minPassRate: 0.5 }
  ];

  // Datasets & Curation workbench
  datasets: ManagedDataset[] = [];
  inspectingDataset = false;
  curatingDataset = false;
  inspectPathInput = '';
  inspectTemplate = 'CHATML';
  datasetInspection: DatasetInspectionResponse | null = null;

  curateName = '';
  curateSourceMode: 'sessions' | 'file' = 'sessions';
  curateFromSessions = 'all';
  curateSourcePath = '';
  curateChatTemplate = 'CHATML';
  curateDeduplicate = true;
  curateIncludeToolCalls = true;
  curateIncludeThinking = true;
  curateValSplit = 0.1;

  // Run comparison
  compareSelection = new Set<string>();
  comparingRuns = false;
  comparedRuns: ModelWorkflowJob[] = [];

  // Telemetry chart series selectors
  readonly lossSelector = (p: MetricHistoryPoint): number | undefined => p.loss;
  readonly valLossSelector = (p: MetricHistoryPoint): number | undefined => p.valLoss;
  readonly rewardSelector = (p: MetricHistoryPoint): number | undefined => p.meanReward ?? p.rewardMargin ?? p.passRate;

  // Catalog registration form
  regModelId = '';
  regSourcePath = '';
  regBaseModelId = '';
  regWorkflowType = 'IMPORTED';
  regAdapterOnly = false;

  private activeEventSource: EventSource | null = null;
  private routeSub: Subscription | null = null;

  constructor(
    private readonly workflowsApi: HarnessModelWorkflowsService,
    private readonly sourcesApi: HarnessSourcesService,
    @Optional() private readonly route?: ActivatedRoute,
    @Optional() private readonly router?: Router,
    @Optional() private readonly snackBar?: MatSnackBar
  ) {}

  ngOnInit(): void {
    if (this.route) {
      this.routeSub = this.route.queryParamMap.subscribe(params => {
        const wf = params.get('workflow');
        const base = params.get('baseModel');
        const tab = (params.get('tab') || '').trim().toLowerCase();
        const section = (params.get('section') || '').trim().toLowerCase();
        if (wf) this.selectedWorkflow = wf;
        if (base) this.baseModelId = base;
        this.openDiagnosticsSection = section === 'diagnostics' || section === 'log-level' || section === 'logging';
        if (tab === 'jobs' || tab === 'runs') this.activeTab = 3;
        else if (tab === 'datasets' || tab === 'curation') this.activeTab = 2;
        else if (tab === 'workflows' || tab === 'studio' || wf || base) this.activeTab = 1;
        else if (tab === 'installed' || tab === 'catalog' || tab === 'local-models' || this.openDiagnosticsSection) this.activeTab = 0;
      });
    }
    this.refreshAll();
  }

  ngOnDestroy(): void {
    this.closeStream();
    this.routeSub?.unsubscribe();
  }

  refreshAll(): void {
    this.loadCatalog();
    this.loadJobs();
  }

  loadCatalog(): void {
    this.loadingCatalog = true;
    this.errorMessage = '';
    this.workflowsApi.getCatalog()
      .pipe(finalize(() => { this.loadingCatalog = false; }))
      .subscribe({
        next: res => {
          this.catalog = res;
          this.datasets = res.datasets || [];
          this.environments = res.environments || [];
          if (!this.baseModelId && res.models?.length) {
            const firstDeployable = res.models.find(m => m.deployable !== false && m.artifactKind !== 'PEFT_ADAPTER');
            this.baseModelId = (firstDeployable || res.models[0]).id;
          }
          if (!this.selectedManagedDatasetId && this.datasets.length > 0) {
            this.selectedManagedDatasetId = this.datasets[0].id;
          }
        },
        error: err => {
          this.errorMessage = err?.error?.message || err?.message || 'Failed to load model workflows catalog.';
        }
      });
  }

  loadJobs(): void {
    this.loadingJobs = true;
    this.workflowsApi.listJobs(this.jobStatusFilter)
      .pipe(finalize(() => { this.loadingJobs = false; }))
      .subscribe({
        next: res => {
          this.jobs = res.jobs || [];
          if (this.selectedJob) {
            const updated = this.jobs.find(j => j.jobId === this.selectedJob?.jobId);
            if (updated) {
              this.selectedJob = { ...this.selectedJob, ...updated };
            }
          }
        },
        error: err => {
          this.notify(err?.error?.message || err?.message || 'Failed to load workflow jobs.');
        }
      });
  }

  get currentWorkflowSpec(): ModelWorkflowSpec | undefined {
    return this.catalog?.workflows?.find(w => w.id === this.selectedWorkflow);
  }

  get catalogModels(): LocalModelEntry[] {
    return this.catalog?.models || [];
  }

  get standaloneModels(): LocalModelEntry[] {
    return this.catalogModels.filter(m => m.deployable !== false && m.artifactKind !== 'PEFT_ADAPTER');
  }

  get adapterEntries(): LocalModelEntry[] {
    return this.catalogModels.filter(m => m.artifactKind === 'PEFT_ADAPTER' || m.deployable === false);
  }

  get isOnlineRlAlgorithm(): boolean {
    return ['GRPO', 'DRGRPO', 'DAPO', 'GSPO', 'PPO'].includes((this.alignmentAlgorithm || '').toUpperCase());
  }

  get isPreferencePairAlgorithm(): boolean {
    return ['DPO', 'SIMPO', 'ORPO'].includes((this.alignmentAlgorithm || '').toUpperCase());
  }

  get isReferenceFreeAlignment(): boolean {
    return ['SIMPO', 'ORPO'].includes((this.alignmentAlgorithm || '').toUpperCase());
  }

  selectWorkflow(id: string): void {
    this.selectedWorkflow = id;
    if (id === 'peft-merge' && this.adapterEntries.length > 0 && !this.adapterEntries.some(a => a.id === this.baseModelId)) {
      this.baseModelId = this.adapterEntries[0].id;
    }
    if (id === 'pretrain') {
      this.maskPromptTokens = false;
    } else if (id === 'finetune') {
      this.maskPromptTokens = true;
    }
  }

  applyRecipePreset(preset: RecipePreset): void {
    this.pipelineName = preset.id;
    this.pipelineStages = preset.stages.map(s => ({ ...s }));
    this.studioMode = 'pipeline';
    this.notify(`Loaded recipe preset: ${preset.label}`);
  }

  addPipelineStage(): void {
    this.pipelineStages = [
      ...this.pipelineStages,
      { name: `Stage ${this.pipelineStages.length + 1}`, workflowType: 'evaluate', evalBenchmark: 'verifiable', evalLimit: 32 }
    ];
  }

  removePipelineStage(index: number): void {
    if (this.pipelineStages.length <= 1) return;
    this.pipelineStages = this.pipelineStages.filter((_, i) => i !== index);
  }

  effectiveDatasetInput(): string | undefined {
    if (this.datasetMode === 'managed') {
      return this.selectedManagedDatasetId.trim() || undefined;
    }
    if (this.datasetMode === 'file') {
      return this.datasetPath.trim() || undefined;
    }
    return undefined;
  }

  launchWorkflow(): void {
    if (!this.baseModelId.trim()) {
      this.notify('Select or enter a base model first.');
      return;
    }
    const spec = this.currentWorkflowSpec;
    const useSessions = this.selectedWorkflow === 'finetune' && this.datasetMode === 'sessions';
    const resolvedDs = this.effectiveDatasetInput();
    if (spec?.requiresDataset && !useSessions && !resolvedDs) {
      this.notify('Select a curated dataset, enter a JSONL path, or switch to Chat Sessions export.');
      return;
    }
    if (spec?.supportsTeacher && !this.teacherModelId.trim()) {
      this.notify(this.selectedWorkflow === 'lastkv-merge'
        ? 'Select a primary specialist model for LastKV nullspace merge.'
        : 'Select a teacher model for distillation.');
      return;
    }
    if (this.selectedWorkflow === 'lastkv-merge' && !this.rewardModelId.trim()) {
      this.notify('Select a secondary specialist model for LastKV nullspace merge.');
      return;
    }

    const postTrainOptions: Record<string, any> = {};
    if (this.datasetFormat && this.datasetFormat !== 'AUTO') {
      postTrainOptions['datasetFormat'] = this.datasetFormat;
    }
    const resolvedLower = (resolvedDs || '').toLowerCase();
    if (this.datasetFormat === 'MEMMAP_TOKENS' || resolvedLower.endsWith('.bin') || resolvedLower.endsWith('.memmap')) {
      postTrainOptions['memmapTokenWidth'] = this.memmapTokenWidth;
    }
    const trainingWorkflows = ['finetune', 'align', 'distill', 'pretrain', 'lastkv', 'vlm-finetune', 'asr-finetune', 'tts-finetune'];
    if (trainingWorkflows.includes(this.selectedWorkflow)) {
      postTrainOptions['chatTemplate'] = this.chatTemplate;
      postTrainOptions['maskPromptTokens'] = this.selectedWorkflow === 'pretrain' ? false : this.maskPromptTokens;
      postTrainOptions['lrSchedule'] = this.lrSchedule;
      postTrainOptions['warmupRatio'] = this.warmupRatio;
      postTrainOptions['gradientAccumulationSteps'] = this.gradientAccumulationSteps;
      postTrainOptions['maxGradNorm'] = this.maxGradNorm;
      postTrainOptions['weightDecay'] = this.weightDecay;
      postTrainOptions['valSplitRatio'] = this.valSplitRatio;
      postTrainOptions['deduplicate'] = this.deduplicate;
      if (this.saveEverySteps > 0) postTrainOptions['saveEverySteps'] = this.saveEverySteps;
      postTrainOptions['dspEnabled'] = this.dspEnabled;
      postTrainOptions['dspExecutionMode'] = this.dspExecutionMode;
      if (this.maxTokensPerBatch > 0) postTrainOptions['maxTokensPerBatch'] = this.maxTokensPerBatch;
      postTrainOptions['bucketStrategy'] = this.bucketStrategy;
      postTrainOptions['seqBucketSize'] = this.seqBucketSize;
      postTrainOptions['dspPlanManagement'] = this.dspPlanManagement;
      postTrainOptions['maxCachedPlans'] = this.maxCachedPlans;
    }

    const req: StartModelWorkflowRequest = {
      workflowType: this.selectedWorkflow,
      baseModelId: this.baseModelId.trim(),
      outputModelId: this.outputModelId.trim() || undefined,
      saveToCatalog: this.saveToCatalog,
      viaStaging: this.viaStaging,
      dryRun: this.dryRun,
      tags: this.parseTags(this.tagsInput)
    };

    if (useSessions) {
      req.fromSessions = this.fromSessions.trim() || 'all';
    } else if (resolvedDs) {
      req.datasetPath = resolvedDs;
    }

    if (spec?.supportsPeft) {
      req.peftType = this.peftType;
      if (this.peftType !== 'FULL') {
        req.loraRank = this.loraRank;
        req.loraAlpha = this.loraAlpha;
        req.mergeAdapter = this.mergeAdapter;
        req.adapterOnly = !this.mergeAdapter;
      }
    }

    if (trainingWorkflows.includes(this.selectedWorkflow)) {
      req.epochs = this.epochs;
      req.batchSize = this.batchSize;
      req.learningRate = this.learningRate;
      req.optimizer = this.optimizer;
      req.maxSeqLength = this.maxSeqLength;
    }

    if (this.selectedWorkflow === 'abliterate') {
      req.abliterationMethod = this.abliterationMethod;
      req.layerSelection = this.layerSelection;
      if (this.layerSelection === 'TOP_K') req.topK = this.topK;
      req.ablationStrength = this.ablationStrength;
      req.winsorize = this.winsorize;
      req.maxPrompts = this.maxPrompts;
      if (this.harmfulPromptsFile.trim()) req.harmfulPromptsFile = this.harmfulPromptsFile.trim();
      if (this.harmlessPromptsFile.trim()) req.harmlessPromptsFile = this.harmlessPromptsFile.trim();
    }

    if (this.selectedWorkflow === 'align') {
      req.alignmentAlgorithm = this.alignmentAlgorithm;
      req.alignmentBeta = this.alignmentBeta;
      if (this.rewardModelId.trim()) req.rewardModelId = this.rewardModelId.trim();
      postTrainOptions['alignmentVariant'] = this.alignmentVariant;
      postTrainOptions['simpoGamma'] = this.simpoGamma;
      postTrainOptions['orpoLambda'] = this.orpoLambda;
      if (this.isOnlineRlAlgorithm) {
        postTrainOptions['klPenalty'] = this.klPenalty;
        postTrainOptions['clipEpsilon'] = this.clipEpsilon;
        postTrainOptions['clipEpsilonHigh'] = this.clipEpsilonHigh;
        postTrainOptions['groupSize'] = this.groupSize;
        postTrainOptions['maxNewTokens'] = this.rlvrMaxNewTokens;
        postTrainOptions['temperature'] = this.rlvrTemperature;
        postTrainOptions['verifierType'] = this.verifierType;
        if (this.verifierPattern.trim()) postTrainOptions['verifierPattern'] = this.verifierPattern.trim();
        if (this.verifierCommand.trim()) postTrainOptions['verifierCommand'] = this.verifierCommand.trim();
        if (this.selectedEnvId.trim()) postTrainOptions['envId'] = this.selectedEnvId.trim();
        postTrainOptions['envType'] = this.rleEnvType;
        postTrainOptions['maxTurns'] = this.rleMaxTurns;
        postTrainOptions['rlEpochs'] = this.rleEpochs;
        postTrainOptions['gamma'] = this.rleGamma;
        postTrainOptions['dynamicSampling'] = this.rleDynamicSampling;
        postTrainOptions['maskTruncatedCompletions'] = this.rleMaskTruncated;
        postTrainOptions['curriculumEnabled'] = this.rleCurriculumEnabled;
        postTrainOptions['parallelRollouts'] = this.rleParallelRollouts;
        postTrainOptions['replayBufferSize'] = this.rleReplayBufferSize;
        if (this.rleHttpUrl.trim()) postTrainOptions['httpUrl'] = this.rleHttpUrl.trim();
        if (this.rleMcpUrl.trim()) postTrainOptions['mcpUrl'] = this.rleMcpUrl.trim();
        if (this.rleVerifyCommand.trim()) postTrainOptions['verifyCommand'] = this.rleVerifyCommand.trim();
      }
    }

    if (this.selectedWorkflow === 'distill') {
      req.teacherModelId = this.teacherModelId.trim();
      req.distillationTemperature = this.distillationTemperature;
      req.distillationAlpha = this.distillationAlpha;
    }

    if (this.selectedWorkflow === 'lastkv') {
      const lastkvConfig: Record<string, any> = {
        mode: this.lastkvMode,
        adapterMode: this.lastkvAdapterMode,
        stage: this.lastkvStage,
        chunkSize: this.lastkvChunkSize,
        sinkTokens: this.lastkvSinkTokens,
        dynRank: this.lastkvDynRank,
        gatedDyn: this.lastkvGatedDyn,
        freezeBackboneMlp: this.lastkvFreezeBackboneMlp,
        temperature: this.distillationTemperature,
        deepChunkWeight: this.lastkvDeepChunkWeight,
        ceWeight: this.lastkvCeWeight,
        topK: this.lastkvOpdTopK,
        betaOpd: this.lastkvBetaOpd
      };
      if (this.lastkvDonorLayers.trim()) lastkvConfig['donorLayerIds'] = this.lastkvDonorLayers.trim();
      if (this.lastkvBlendRatio !== null && this.lastkvBlendRatio !== undefined) {
        lastkvConfig['blendRatio'] = this.lastkvBlendRatio;
      }
      postTrainOptions['lastkvConfig'] = lastkvConfig;
    }

    if (this.selectedWorkflow === 'lastkv-merge') {
      req.teacherModelId = this.teacherModelId.trim();
      req.rewardModelId = this.rewardModelId.trim();
      postTrainOptions['lastkvConfig'] = {
        rankK: this.lastkvMergeRankK,
        primaryScale: this.lastkvMergePrimaryScale,
        secondaryScale: this.lastkvMergeSecondaryScale,
        busEmaWeight: this.lastkvMergeBusEmaWeight
      };
    }

    if (this.selectedWorkflow === 'vlm-finetune') {
      const vlmConfig: Record<string, any> = {
        freezeVisionEncoder: this.vlmFreezeVisionEncoder,
        trainProjector: this.vlmTrainProjector,
        imageSize: this.vlmImageSize,
        patchSize: this.vlmPatchSize
      };
      if (this.vlmVisionEncoderPath.trim()) vlmConfig['visionEncoderPath'] = this.vlmVisionEncoderPath.trim();
      if (this.vlmMediaRootDir.trim()) vlmConfig['mediaRootDir'] = this.vlmMediaRootDir.trim();
      postTrainOptions['vlmConfig'] = vlmConfig;
    }

    if (this.selectedWorkflow === 'asr-finetune') {
      const asrConfig: Record<string, any> = {
        objective: this.asrObjective,
        sampleRate: this.asrSampleRate,
        numMelBins: this.asrNumMelBins,
        freezeAudioEncoder: this.asrFreezeAudioEncoder
      };
      if (this.asrAudioRootDir.trim()) asrConfig['audioRootDir'] = this.asrAudioRootDir.trim();
      postTrainOptions['asrConfig'] = asrConfig;
    }

    if (this.selectedWorkflow === 'tts-finetune') {
      postTrainOptions['ttsConfig'] = {
        sampleRate: this.ttsSampleRate,
        numMelBins: this.ttsNumMelBins,
        fftSize: this.ttsFftSize,
        hopLength: this.ttsHopLength
      };
    }

    if (this.selectedWorkflow === 'optimize') {
      req.optimizationProfile = this.optimizationProfile;
      if (this.optimizationDtype) req.optimizationDtype = this.optimizationDtype;
    }

    if (this.selectedWorkflow === 'evaluate') {
      req.evalBenchmark = this.evalBenchmark;
      req.evalLimit = this.evalLimit;
      postTrainOptions['chatTemplate'] = this.chatTemplate;
      postTrainOptions['maxNewTokens'] = this.evalMaxNewTokens;
      postTrainOptions['verifierType'] = this.verifierType;
      if (this.verifierPattern.trim()) postTrainOptions['verifierPattern'] = this.verifierPattern.trim();
      if (this.compareBaseModelId.trim()) postTrainOptions['compareBaseModelId'] = this.compareBaseModelId.trim();
    }

    if (Object.keys(postTrainOptions).length > 0) {
      req.postTrainOptions = postTrainOptions;
    }

    this.submitting = true;
    this.workflowsApi.startWorkflow(req)
      .pipe(finalize(() => { this.submitting = false; }))
      .subscribe({
        next: job => {
          this.notify(job.dryRun
            ? `Dry run validated for ${job.workflowType} (${job.outputModelId || job.baseModelId}).`
            : `Started ${job.workflowType} job ${job.jobId}.`);
          this.selectedJob = job;
          if (!job.dryRun) {
            this.activeTab = 3;
            this.loadJobs();
            this.watchJobStream(job.jobId);
          }
        },
        error: err => {
          this.notify(err?.error?.message || err?.message || 'Failed to launch model workflow.');
        }
      });
  }

  launchPipeline(): void {
    if (!this.baseModelId.trim()) {
      this.notify('Select a base model first.');
      return;
    }
    if (!this.pipelineStages.length) {
      this.notify('Add at least one stage to the post-training recipe.');
      return;
    }
    const enrichedStages = this.pipelineStages.map(st => {
      if (['finetune', 'align', 'distill', 'pretrain'].includes(st.workflowType)) {
        return {
          ...st,
          dspEnabled: st.dspEnabled ?? this.dspEnabled,
          dspExecutionMode: st.dspExecutionMode ?? this.dspExecutionMode,
          maxTokensPerBatch: st.maxTokensPerBatch ?? (this.maxTokensPerBatch > 0 ? this.maxTokensPerBatch : undefined),
          bucketStrategy: st.bucketStrategy ?? this.bucketStrategy,
          seqBucketSize: st.seqBucketSize ?? this.seqBucketSize,
          dspPlanManagement: st.dspPlanManagement ?? this.dspPlanManagement,
          maxCachedPlans: st.maxCachedPlans ?? this.maxCachedPlans
        };
      }
      return st;
    });
    this.submitting = true;
    this.workflowsApi.startPipeline({
      name: this.pipelineName.trim() || 'posttrain-recipe',
      baseModelId: this.baseModelId.trim(),
      saveToCatalog: this.saveToCatalog,
      dryRun: this.dryRun,
      stages: enrichedStages
    })
      .pipe(finalize(() => { this.submitting = false; }))
      .subscribe({
        next: job => {
          this.notify(job.dryRun
            ? `Validated ${this.pipelineStages.length}-stage recipe.`
            : `Launched ${this.pipelineStages.length}-stage pipeline ${job.jobId}.`);
          this.selectedJob = job;
          if (!job.dryRun) {
            this.activeTab = 3;
            this.loadJobs();
            this.watchJobStream(job.jobId);
          }
        },
        error: err => this.notify(err?.error?.message || err?.message || 'Failed to start pipeline.')
      });
  }

  // ==================== Datasets & Masking Workbench ====================

  inspectDatasetPath(pathOrId?: string, switchToDatasetsTab = false): void {
    const target = (pathOrId || this.inspectPathInput || this.effectiveDatasetInput() || '').trim();
    if (!target) {
      this.notify('Enter a dataset path or select a curated dataset to inspect.');
      return;
    }
    this.inspectPathInput = target;
    this.inspectingDataset = true;
    this.workflowsApi.inspectDataset(target, this.inspectTemplate || this.chatTemplate || 'CHATML', 5)
      .pipe(finalize(() => { this.inspectingDataset = false; }))
      .subscribe({
        next: res => {
          this.datasetInspection = res;
          if (switchToDatasetsTab) {
            this.activeTab = 2;
          }
        },
        error: err => this.notify(err?.error?.message || err?.message || 'Failed to inspect dataset.')
      });
  }

  curateNewDataset(): void {
    if (!this.curateName.trim()) {
      this.notify('Provide a name for the curated dataset.');
      return;
    }
    this.curatingDataset = true;
    this.workflowsApi.curateDataset({
      name: this.curateName.trim(),
      fromSessions: this.curateSourceMode === 'sessions' ? (this.curateFromSessions.trim() || 'all') : undefined,
      sourcePath: this.curateSourceMode === 'file' ? this.curateSourcePath.trim() : undefined,
      chatTemplate: this.curateChatTemplate,
      deduplicate: this.curateDeduplicate,
      includeToolCalls: this.curateIncludeToolCalls,
      includeThinking: this.curateIncludeThinking,
      requireAssistant: true,
      valSplitRatio: this.curateValSplit
    })
      .pipe(finalize(() => { this.curatingDataset = false; }))
      .subscribe({
        next: res => {
          this.notify(`Curated dataset "${res.dataset.id}" (${res.dataset.trainRows} train / ${res.dataset.valRows} val).`);
          this.datasetInspection = res.inspection;
          this.datasets = [res.dataset, ...this.datasets.filter(d => d.id !== res.dataset.id)];
          this.selectedManagedDatasetId = res.dataset.id;
          this.curateName = '';
        },
        error: err => this.notify(err?.error?.message || err?.message || 'Failed to curate dataset.')
      });
  }

  useDatasetInStudio(ds: ManagedDataset): void {
    this.datasetMode = 'managed';
    this.selectedManagedDatasetId = ds.id;
    if (ds.schema === 'PREFERENCE_PAIRS') {
      this.selectedWorkflow = 'align';
      this.alignmentAlgorithm = 'DPO';
    } else if (ds.schema === 'RLVR_PROMPTS') {
      this.selectedWorkflow = 'align';
      this.alignmentAlgorithm = 'GRPO';
    } else if (ds.schema === 'KTO_BINARY') {
      this.selectedWorkflow = 'align';
      this.alignmentAlgorithm = 'KTO';
    } else if (ds.schema === 'RAW_TEXT') {
      this.selectedWorkflow = 'pretrain';
    } else {
      this.selectedWorkflow = 'finetune';
    }
    this.studioMode = 'single';
    this.activeTab = 1;
    this.notify(`Selected dataset "${ds.id}" (${ds.schema}) for ${this.selectedWorkflow}.`);
  }

  // ==================== Jobs, Telemetry Charts & Run Comparison ====================

  inspectJob(job: ModelWorkflowJob): void {
    this.workflowsApi.getJob(job.jobId, 150).subscribe({
      next: detail => {
        this.selectedJob = detail;
        if (detail.status === 'RUNNING') {
          this.watchJobStream(detail.jobId);
        }
      },
      error: err => this.notify(err?.error?.message || err?.message || 'Failed to load job details.')
    });
  }

  toggleCompareJob(jobId: string, checked: boolean): void {
    if (checked) this.compareSelection.add(jobId);
    else this.compareSelection.delete(jobId);
  }

  runComparison(): void {
    const ids = Array.from(this.compareSelection);
    if (ids.length < 2) {
      this.notify('Select at least 2 runs to compare.');
      return;
    }
    this.comparingRuns = true;
    this.workflowsApi.compareJobs(ids)
      .pipe(finalize(() => { this.comparingRuns = false; }))
      .subscribe({
        next: res => {
          this.comparedRuns = res.runs || [];
        },
        error: err => this.notify(err?.error?.message || err?.message || 'Failed to compare runs.')
      });
  }

  /** Builds an SVG polyline path for any numeric series inside metricsHistory. */
  buildSeriesPolyline(history: MetricHistoryPoint[] | undefined,
                      selector: (p: MetricHistoryPoint) => number | undefined,
                      width = 300,
                      height = 100): string {
    if (!history || history.length < 2) return '';
    const vals: Array<{ i: number; v: number }> = [];
    history.forEach((pt, idx) => {
      const v = selector(pt);
      if (typeof v === 'number' && Number.isFinite(v)) vals.push({ i: idx, v });
    });
    if (vals.length < 2) return '';
    const minV = Math.min(...vals.map(x => x.v));
    const maxV = Math.max(...vals.map(x => x.v));
    const span = Math.max(1e-6, maxV - minV);
    const maxI = Math.max(1, history.length - 1);
    return vals
      .map(x => {
        const px = 8 + (x.i / maxI) * (width - 16);
        const py = height - 8 - ((x.v - minV) / span) * (height - 16);
        return `${px.toFixed(1)},${py.toFixed(1)}`;
      })
      .join(' ');
  }

  hasMetricSeries(history: MetricHistoryPoint[] | undefined,
                  selector: (p: MetricHistoryPoint) => number | undefined): boolean {
    if (!history) return false;
    let count = 0;
    for (const p of history) {
      const v = selector(p);
      if (typeof v === 'number' && Number.isFinite(v)) count++;
      if (count >= 2) return true;
    }
    return false;
  }

  latestSeriesValue(history: MetricHistoryPoint[] | undefined,
                    selector: (p: MetricHistoryPoint) => number | undefined): string {
    if (!history) return '—';
    for (let i = history.length - 1; i >= 0; i--) {
      const v = selector(history[i]);
      if (typeof v === 'number' && Number.isFinite(v)) return v.toFixed(4);
    }
    return '—';
  }

  get selectedEvalSamples(): Array<Record<string, any>> {
    const s = this.selectedJob?.metrics?.['samples'];
    return Array.isArray(s) ? s : [];
  }

  get availableEnvironmentChoices(): RlEnvironmentSpec[] {
    const merged: RlEnvironmentSpec[] = [...this.environments];
    const seen = new Set(merged.map(e => e.id));
    for (const preset of this.catalog?.environmentPresets || []) {
      if (!seen.has(preset.id)) merged.push(preset);
    }
    return merged;
  }

  onSelectRunEnvironment(envId: string): void {
    this.selectedEnvId = envId;
    const found = this.availableEnvironmentChoices.find(e => e.id === envId);
    if (!found) return;
    this.rleEnvType = found.envType || 'VERIFIER';
    this.rleMaxTurns = found.maxTurns || (this.rleEnvType === 'VERIFIER' ? 1 : 4);
    if (found.rlEpochs) this.rleEpochs = found.rlEpochs;
    if (found.gamma != null) this.rleGamma = found.gamma;
    if (found.dynamicSampling != null) this.rleDynamicSampling = found.dynamicSampling;
    if (found.maskTruncatedCompletions != null) this.rleMaskTruncated = found.maskTruncatedCompletions;
    if (found.httpUrl) this.rleHttpUrl = found.httpUrl;
    if (found.mcpUrl) this.rleMcpUrl = found.mcpUrl;
    if (found.verifyCommand) this.rleVerifyCommand = found.verifyCommand;
  }

  applyEnvironmentPreset(preset: RlEnvironmentSpec): void {
    this.envDraft = {
      ...preset,
      rubric: (preset.rubric || []).map(r => ({ ...r }))
    };
    this.envTestResult = null;
  }

  addRubricCriterion(): void {
    if (!this.envDraft.rubric) this.envDraft.rubric = [];
    this.envDraft.rubric.push({ name: `criterion_${this.envDraft.rubric.length + 1}`, type: 'CONTAINS', weight: 0.25 });
  }

  removeRubricCriterion(idx: number): void {
    if (!this.envDraft.rubric) return;
    this.envDraft.rubric.splice(idx, 1);
  }

  saveEnvironmentDraft(): void {
    if (!this.envDraft.name?.trim() && !this.envDraft.id?.trim()) {
      this.notify('Enter an environment name or ID.');
      return;
    }
    this.savingEnvironment = true;
    this.workflowsApi.saveEnvironment(this.envDraft)
      .pipe(finalize(() => { this.savingEnvironment = false; }))
      .subscribe({
        next: res => {
          this.notify(`Saved RL environment '${res.environment.id}'.`);
          this.loadCatalog();
        },
        error: err => this.notify(err?.error?.message || err?.message || 'Failed to save RL environment.')
      });
  }

  deleteSavedEnvironment(envId: string): void {
    this.workflowsApi.deleteEnvironment(envId).subscribe({
      next: () => {
        this.notify(`Deleted RL environment '${envId}'.`);
        this.loadCatalog();
      },
      error: err => this.notify(err?.error?.message || err?.message || 'Failed to delete RL environment.')
    });
  }

  testEnvironmentDraft(envId?: string): void {
    this.testingEnvironment = true;
    const payload = envId ? { envId } : { spec: this.envDraft };
    this.workflowsApi.testEnvironment(payload)
      .pipe(finalize(() => { this.testingEnvironment = false; }))
      .subscribe({
        next: res => {
          this.envTestResult = res;
          this.notify(res.ok ? `Environment probe OK (${res.latencyMs || 0}ms).` : `Environment probe failed: ${res.error}`);
        },
        error: err => this.notify(err?.error?.message || err?.message || 'Failed to test RL environment.')
      });
  }

  loadJobTrajectories(jobId: string): void {
    if (!jobId) return;
    this.loadingTrajectories = true;
    this.workflowsApi.getJobTrajectories(jobId)
      .pipe(finalize(() => { this.loadingTrajectories = false; }))
      .subscribe({
        next: (res: JobTrajectoriesResponse) => {
          this.selectedTrajectories = res.trajectories || [];
          this.trajectoryCriterionAverages = res.criterionAverages || {};
          this.expandedTrajectoryIdx = this.selectedTrajectories.length > 0 ? 0 : null;
        },
        error: () => {
          const inline = this.selectedJob?.metrics?.['recentTrajectories'];
          this.selectedTrajectories = Array.isArray(inline) ? inline : [];
        }
      });
  }

  get activeTrajectories(): RolloutTrajectory[] {
    if (this.selectedTrajectories.length > 0) return this.selectedTrajectories;
    const inline = this.selectedJob?.metrics?.['recentTrajectories'];
    return Array.isArray(inline) ? inline : [];
  }

  criterionEntries(scores?: Record<string, number>): Array<{ key: string; value: number }> {
    if (!scores) return [];
    return Object.entries(scores)
      .filter(([, v]) => typeof v === 'number' && Number.isFinite(v))
      .map(([key, value]) => ({ key, value }));
  }

  watchJobStream(jobId: string): void {
    this.closeStream();
    if (typeof EventSource === 'undefined') return;
    const es = new EventSource(this.workflowsApi.streamJobUrl(jobId));
    this.activeEventSource = es;
    es.addEventListener('job', (ev: MessageEvent) => {
      try {
        const snap = JSON.parse(ev.data) as ModelWorkflowJob;
        this.selectedJob = snap;
        this.upsertJobInList(snap);
      } catch {
        // ignore parse errors
      }
    });
    es.addEventListener('complete', (ev: MessageEvent) => {
      try {
        const snap = JSON.parse(ev.data) as ModelWorkflowJob;
        this.selectedJob = snap;
        this.upsertJobInList(snap);
      } catch {
        // ignore
      }
      this.closeStream();
      this.loadCatalog();
    });
    es.onerror = () => {
      this.closeStream();
    };
  }

  cancelJob(jobId: string): void {
    this.workflowsApi.cancelJob(jobId).subscribe({
      next: res => {
        this.notify(res.message || `Cancelled job ${jobId}.`);
        this.closeStream();
        this.loadJobs();
      },
      error: err => this.notify(err?.error?.message || err?.message || 'Failed to cancel job.')
    });
  }

  registerExternalModel(): void {
    if (!this.regModelId.trim() || !this.regSourcePath.trim()) {
      this.notify('Both Model ID and Source Path are required.');
      return;
    }
    this.registering = true;
    this.workflowsApi.registerModel({
      modelId: this.regModelId.trim(),
      sourcePath: this.regSourcePath.trim(),
      baseModelId: this.regBaseModelId.trim() || undefined,
      workflowType: this.regWorkflowType || 'IMPORTED',
      adapterOnly: this.regAdapterOnly
    })
      .pipe(finalize(() => { this.registering = false; }))
      .subscribe({
        next: res => {
          this.notify(res.message || `Registered ${this.regModelId} in local catalog.`);
          this.regModelId = '';
          this.regSourcePath = '';
          this.loadCatalog();
        },
        error: err => this.notify(err?.error?.message || err?.message || 'Failed to register model.')
      });
  }

  startServingModel(modelId: string): void {
    this.modelActionBusyId = modelId;
    this.sourcesApi.startLocalModel(modelId)
      .pipe(finalize(() => { this.modelActionBusyId = null; }))
      .subscribe({
        next: () => {
          this.notify(`Started local server for ${modelId}.`);
          this.loadCatalog();
          this.sourcesApi.notifyLocalModelsChanged?.();
        },
        error: err => this.notify(err?.error?.message || err?.message || `Failed to start ${modelId}.`)
      });
  }

  stopServingModel(modelId: string): void {
    this.modelActionBusyId = modelId;
    this.sourcesApi.stopLocalModel(modelId)
      .pipe(finalize(() => { this.modelActionBusyId = null; }))
      .subscribe({
        next: () => {
          this.notify(`Stopped local server for ${modelId}.`);
          this.loadCatalog();
          this.sourcesApi.notifyLocalModelsChanged?.();
        },
        error: err => this.notify(err?.error?.message || err?.message || `Failed to stop ${modelId}.`)
      });
  }

  removeCatalogModel(modelId: string): void {
    this.modelActionBusyId = modelId;
    this.sourcesApi.removeLocalModel(modelId)
      .pipe(finalize(() => { this.modelActionBusyId = null; }))
      .subscribe({
        next: () => {
          this.notify(`Removed ${modelId} from local model catalog.`);
          this.loadCatalog();
          this.sourcesApi.notifyLocalModelsChanged?.();
        },
        error: err => this.notify(err?.error?.message || err?.message || `Failed to remove ${modelId}.`)
      });
  }

  useInChat(modelId: string): void {
    if (this.router) {
      this.router.navigate(['/chat'], { queryParams: { provider: 'kompile-local', model: modelId } });
    }
  }

  useInBrowserWebGpu(modelId: string): void {
    if (this.router) {
      this.router.navigate(['/chat'], { queryParams: { provider: 'browser-webgpu', model: modelId } });
    }
  }

  prepareWorkflowForModel(modelId: string, workflowId: string): void {
    this.selectedWorkflow = workflowId;
    this.baseModelId = modelId;
    this.studioMode = 'single';
    this.activeTab = 1;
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

  metricEntries(metrics?: Record<string, any>): Array<{ key: string; value: string }> {
    if (!metrics) return [];
    return Object.entries(metrics)
      .filter(([, v]) => v !== null && v !== undefined && typeof v !== 'object')
      .map(([key, v]) => ({
        key,
        value: typeof v === 'number' ? (Number.isInteger(v) ? String(v) : v.toFixed(4)) : String(v)
      }));
  }

  private upsertJobInList(snap: ModelWorkflowJob): void {
    const idx = this.jobs.findIndex(j => j.jobId === snap.jobId);
    if (idx >= 0) {
      this.jobs[idx] = snap;
    } else {
      this.jobs = [snap, ...this.jobs];
    }
  }

  private parseTags(raw: string): string[] {
    return raw.split(',').map(s => s.trim()).filter(Boolean);
  }

  private closeStream(): void {
    if (this.activeEventSource) {
      this.activeEventSource.close();
      this.activeEventSource = null;
    }
  }

  private notify(msg: string): void {
    this.snackBar?.open(msg, 'Dismiss', { duration: 4500 });
  }
}

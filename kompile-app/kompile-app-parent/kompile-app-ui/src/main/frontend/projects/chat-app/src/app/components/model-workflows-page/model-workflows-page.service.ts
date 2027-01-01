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
import { HttpClient, HttpParams } from '@angular/common/http';
import { Observable } from 'rxjs';
import { LocalModelEntry } from '../sources-page/sources-page.service';

export interface ModelWorkflowSpec {
  id: string;
  label: string;
  description: string;
  requiresDataset: boolean;
  supportsPeft: boolean;
  supportsTeacher: boolean;
  supportsReward: boolean;
  producesModel: boolean;
  defaultOutputSuffix: string;
}

export interface ManagedDataset {
  id: string;
  name: string;
  createdAt?: string;
  source?: string;
  schema: string;
  chatTemplate?: string;
  rawRows?: number;
  deduplicatedDropped?: number;
  lengthFilteredDropped?: number;
  trainRows: number;
  valRows: number;
  trainPath: string;
  valPath?: string;
  tags?: string[];
}

export interface DatasetPreviewSegment {
  role: string;
  text: string;
  masked: boolean;
}

export interface DatasetPreviewRow {
  index: number;
  schema: string;
  prompt?: string;
  chosen?: string;
  rejected?: string;
  expected?: string;
  verifier?: string;
  desirable?: boolean;
  segments: DatasetPreviewSegment[];
}

export interface DatasetInspectionResponse {
  ok: boolean;
  path: string;
  fileName: string;
  sizeBytes: number;
  schema: string;
  containerFormat?: string;
  chatTemplate: string;
  totalRows: number;
  uniqueRows: number;
  duplicateCount: number;
  emptyRows: number;
  avgChars: number;
  p95Chars: number;
  withToolCalls: number;
  withThinking: number;
  withPreferencePairs: number;
  withVerifiableTargets: number;
  warnings: string[];
  recommendedWorkflows: string[];
  previews: DatasetPreviewRow[];
}

export interface CurateDatasetRequest {
  name: string;
  sourcePath?: string;
  fromSessions?: string;
  chatTemplate?: string;
  deduplicate?: boolean;
  includeToolCalls?: boolean;
  includeThinking?: boolean;
  requireAssistant?: boolean;
  minChars?: number;
  maxChars?: number;
  valSplitRatio?: number;
  seed?: number;
  tags?: string[];
}

export interface RecipeStageSpec {
  name: string;
  workflowType: string;
  datasetPath?: string;
  fromSessions?: string;
  peftType?: string;
  loraRank?: number;
  loraAlpha?: number;
  epochs?: number;
  batchSize?: number;
  learningRate?: number;
  maxSeqLength?: number;
  maxTokensPerBatch?: number;
  dspEnabled?: boolean;
  dspExecutionMode?: string;
  bucketStrategy?: string;
  seqBucketSize?: number;
  dspPlanManagement?: string;
  maxCachedPlans?: number;
  alignmentAlgorithm?: string;
  alignmentBeta?: number;
  groupSize?: number;
  maxNewTokens?: number;
  verifierType?: string;
  evalBenchmark?: string;
  evalLimit?: number;
  optimizationProfile?: string;
  optimizationDtype?: string;
  minPassRate?: number;
  maxPerplexity?: number;
}

export interface RecipePreset {
  id: string;
  label: string;
  description: string;
  stages: RecipeStageSpec[];
}

export interface RubricCriterionSpec {
  name: string;
  type: string;
  weight: number;
  pattern?: string;
  command?: string;
  requiredKeys?: string[];
  judgeUrl?: string;
  judgeModel?: string;
  judgePrompt?: string;
  maxTokensSoftLimit?: number;
}

export interface RlEnvironmentSpec {
  id: string;
  name: string;
  envType: string;
  description?: string;
  maxTurns?: number;
  passThreshold?: number;
  httpUrl?: string;
  mcpUrl?: string;
  mcpCommand?: string;
  workspacePath?: string;
  verifyCommand?: string;
  useBubblewrap?: boolean;
  disableNetwork?: boolean;
  commandTimeoutSeconds?: number;
  gamma?: number;
  rlEpochs?: number;
  dynamicSampling?: boolean;
  maskTruncatedCompletions?: boolean;
  curriculumEnabled?: boolean;
  parallelRollouts?: number;
  replayBufferSize?: number;
  rubric?: RubricCriterionSpec[];
  createdAt?: string;
  updatedAt?: string;
}

export interface RlEnvironmentTestResult {
  ok: boolean;
  envType?: string;
  envId?: string;
  observation?: string;
  reward?: number;
  passed?: boolean;
  exitCode?: number;
  tools?: string[];
  toolCount?: number;
  error?: string;
  latencyMs?: number;
}

export interface TrajectoryTurn {
  turnIndex: number;
  role: string;
  content: string;
  policyGenerated: boolean;
  tokenCount: number;
  stepReward: number;
}

export interface RolloutTrajectory {
  taskId: string;
  envType: string;
  promptPreview: string;
  totalReward: number;
  discountedReturn: number;
  advantage: number;
  passed: boolean;
  truncated: boolean;
  policyTokens: number;
  envTokens: number;
  turnCount: number;
  criterionScores?: Record<string, number>;
  detail?: string;
  turns: TrajectoryTurn[];
}

export interface JobTrajectoriesResponse {
  ok: boolean;
  jobId: string;
  workflowType?: string;
  status?: string;
  envType?: string;
  count: number;
  meanTurns?: number;
  truncationRate?: number;
  skippedZeroVarGroups?: number;
  criterionAverages?: Record<string, number>;
  trajectories: RolloutTrajectory[];
}

export interface ModelWorkflowCatalogResponse {
  ok: boolean;
  localRuntimeInstalled: boolean;
  stagingHealthy: boolean;
  stagingUrl?: string;
  catalogRoot?: string;
  catalogCount: number;
  workflows: ModelWorkflowSpec[];
  peftTypes: string[];
  alignmentAlgorithms: string[];
  alignmentVariants?: string[];
  abliterationMethods: string[];
  abliterationLayerStrategies: string[];
  optimizationProfiles: string[];
  quantizationDtypes: string[];
  evalBenchmarks: string[];
  chatTemplates?: string[];
  datasetFormats?: string[];
  lastkvModes?: string[];
  lastkvAdapterModes?: string[];
  lastkvStages?: string[];
  asrObjectives?: string[];
  memmapTokenWidths?: string[];
  lrSchedules?: string[];
  dspExecutionModes?: string[];
  bucketStrategies?: string[];
  planManagementModes?: string[];
  verifierTypes?: string[];
  environmentTypes?: string[];
  rubricCriterionTypes?: string[];
  environmentPresets?: RlEnvironmentSpec[];
  environments?: RlEnvironmentSpec[];
  recipePresets?: RecipePreset[];
  datasets?: ManagedDataset[];
  models: LocalModelEntry[];
}

export interface MetricHistoryPoint {
  step?: number;
  epoch?: number;
  loss?: number;
  valLoss?: number;
  learningRate?: number;
  gradNorm?: number;
  rewardMargin?: number;
  rewardAccuracy?: number;
  chosenReward?: number;
  rejectedReward?: number;
  meanReward?: number;
  passRate?: number;
  kl?: number;
  klLoss?: number;
  ceLoss?: number;
  opdLoss?: number;
  adapterGradNorm?: number;
  kvCompressionRatio?: number;
}

export interface PipelineStageState {
  index: number;
  name: string;
  workflowType: string;
  status: string;
  jobId?: string;
  baseModelId?: string;
  outputModelId?: string;
  gatePassed?: boolean;
  gateReason?: string;
  error?: string;
  metrics?: Record<string, any>;
}

export interface ModelWorkflowJob {
  ok?: boolean;
  jobId: string;
  workflowType: string;
  pipelineName?: string;
  status: string;
  phase?: string;
  progress?: number;
  baseModelId?: string;
  outputModelId?: string;
  outputDir?: string;
  modelPath?: string;
  artifactKind?: string;
  deployable?: boolean;
  registeredInCatalog?: boolean;
  currentEpoch?: number;
  totalEpochs?: number;
  currentStep?: number;
  totalSteps?: number;
  loss?: number;
  learningRate?: number;
  startedAt?: string;
  finishedAt?: string;
  error?: string;
  message?: string;
  metrics?: Record<string, any>;
  metricsHistory?: MetricHistoryPoint[];
  stages?: PipelineStageState[];
  logs?: string[];
  stderrTail?: string[];
  viaStaging?: boolean;
  dryRun?: boolean;
}

export interface ModelWorkflowJobsResponse {
  ok: boolean;
  count: number;
  jobs: ModelWorkflowJob[];
}

export interface StartModelWorkflowRequest {
  workflowType: string;
  baseModelId: string;
  outputModelId?: string;
  teacherModelId?: string;
  rewardModelId?: string;
  datasetPath?: string;
  fromSessions?: string;
  peftType?: string;
  loraRank?: number;
  loraAlpha?: number;
  mergeAdapter?: boolean;
  adapterOnly?: boolean;
  epochs?: number;
  batchSize?: number;
  learningRate?: number;
  optimizer?: string;
  maxSeqLength?: number;
  abliterationMethod?: string;
  layerSelection?: string;
  topK?: number;
  ablationStrength?: number;
  winsorize?: boolean;
  harmfulPromptsFile?: string;
  harmlessPromptsFile?: string;
  maxPrompts?: number;
  alignmentAlgorithm?: string;
  alignmentBeta?: number;
  distillationTemperature?: number;
  distillationAlpha?: number;
  optimizationProfile?: string;
  optimizationDtype?: string;
  evalBenchmark?: string;
  evalLimit?: number;
  saveFormat?: string;
  saveToCatalog?: boolean;
  viaStaging?: boolean;
  dryRun?: boolean;
  tags?: string[];
  postTrainOptions?: Record<string, any>;
}

export interface StartPipelineRequest {
  name: string;
  baseModelId: string;
  saveToCatalog?: boolean;
  dryRun?: boolean;
  stages: RecipeStageSpec[];
}

export interface RegisterCatalogModelRequest {
  modelId: string;
  sourcePath: string;
  baseModelId?: string;
  workflowType?: string;
  adapterOnly?: boolean;
  tags?: string[];
}

export interface RunCompareResponse {
  ok: boolean;
  count: number;
  runs: ModelWorkflowJob[];
}

@Injectable({ providedIn: 'root' })
export class HarnessModelWorkflowsService {
  private readonly base = '/api/agents/chat/models';

  constructor(private readonly http: HttpClient) {}

  getCatalog(): Observable<ModelWorkflowCatalogResponse> {
    return this.http.get<ModelWorkflowCatalogResponse>(`${this.base}/workflows/catalog`);
  }

  listJobs(status = 'all'): Observable<ModelWorkflowJobsResponse> {
    const params = new HttpParams().set('status', status);
    return this.http.get<ModelWorkflowJobsResponse>(`${this.base}/workflows/jobs`, { params });
  }

  getJob(jobId: string, tail = 100): Observable<ModelWorkflowJob> {
    const params = new HttpParams().set('tail', String(tail));
    return this.http.get<ModelWorkflowJob>(`${this.base}/workflows/jobs/${encodeURIComponent(jobId)}`, { params });
  }

  streamJobUrl(jobId: string): string {
    return `${this.base}/workflows/jobs/${encodeURIComponent(jobId)}/stream`;
  }

  startWorkflow(req: StartModelWorkflowRequest): Observable<ModelWorkflowJob> {
    return this.http.post<ModelWorkflowJob>(`${this.base}/workflows/run`, req);
  }

  startPipeline(req: StartPipelineRequest): Observable<ModelWorkflowJob> {
    return this.http.post<ModelWorkflowJob>(`${this.base}/workflows/pipeline`, req);
  }

  cancelJob(jobId: string): Observable<ModelWorkflowJob> {
    return this.http.post<ModelWorkflowJob>(`${this.base}/workflows/jobs/${encodeURIComponent(jobId)}/cancel`, {});
  }

  compareJobs(jobIds: string[]): Observable<RunCompareResponse> {
    const params = new HttpParams().set('jobIds', jobIds.join(','));
    return this.http.get<RunCompareResponse>(`${this.base}/workflows/compare`, { params });
  }

  listDatasets(): Observable<{ ok: boolean; count: number; datasets: ManagedDataset[] }> {
    return this.http.get<{ ok: boolean; count: number; datasets: ManagedDataset[] }>(`${this.base}/datasets`);
  }

  inspectDataset(datasetPath: string, chatTemplate = 'CHATML', limit = 5): Observable<DatasetInspectionResponse> {
    return this.http.post<DatasetInspectionResponse>(`${this.base}/datasets/inspect`, {
      datasetPath,
      chatTemplate,
      limit
    });
  }

  curateDataset(req: CurateDatasetRequest): Observable<{ ok: boolean; dataset: ManagedDataset; inspection: DatasetInspectionResponse }> {
    return this.http.post<{ ok: boolean; dataset: ManagedDataset; inspection: DatasetInspectionResponse }>(
      `${this.base}/datasets/curate`,
      req
    );
  }

  registerModel(req: RegisterCatalogModelRequest): Observable<{ ok: boolean; model?: LocalModelEntry; message?: string }> {
    return this.http.post<{ ok: boolean; model?: LocalModelEntry; message?: string }>(
      `${this.base}/catalog/register`,
      req
    );
  }

  listEnvironments(): Observable<{ ok: boolean; count: number; environments: RlEnvironmentSpec[]; presets?: RlEnvironmentSpec[] }> {
    return this.http.get<{ ok: boolean; count: number; environments: RlEnvironmentSpec[]; presets?: RlEnvironmentSpec[] }>(
      `${this.base}/environments`
    );
  }

  saveEnvironment(spec: Partial<RlEnvironmentSpec>): Observable<{ ok: boolean; environment: RlEnvironmentSpec }> {
    return this.http.post<{ ok: boolean; environment: RlEnvironmentSpec }>(`${this.base}/environments`, spec);
  }

  deleteEnvironment(envId: string): Observable<{ ok: boolean; envId: string; deleted: boolean }> {
    return this.http.delete<{ ok: boolean; envId: string; deleted: boolean }>(
      `${this.base}/environments/${encodeURIComponent(envId)}`
    );
  }

  testEnvironment(req: Record<string, any>): Observable<RlEnvironmentTestResult> {
    return this.http.post<RlEnvironmentTestResult>(`${this.base}/environments/test`, req);
  }

  getJobTrajectories(jobId: string): Observable<JobTrajectoriesResponse> {
    return this.http.get<JobTrajectoriesResponse>(`${this.base}/workflows/jobs/${encodeURIComponent(jobId)}/trajectories`);
  }
}

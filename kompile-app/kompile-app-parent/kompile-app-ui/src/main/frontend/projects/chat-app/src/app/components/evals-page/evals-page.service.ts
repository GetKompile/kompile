/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
import { Injectable } from '@angular/core';
import { HttpClient, HttpParams } from '@angular/common/http';
import { Observable } from 'rxjs';

export interface EvalFamilyInfo {
  id: string;
  label: string;
  description: string;
  defaultRunsSubdir: string;
  suiteCount: number;
}

export interface EvalSuiteSpec {
  id: string;
  aliases: string[];
  family: string;
  category?: string;
  categoryLabel?: string;
  label: string;
  description: string;
  defaultArms: string[];
  availableArms: string[];
  defaultRunsSubdir: string;
  supportsCrawlCorpus: boolean;
  supportsInProcess: boolean;
  supportsMode: boolean;
  availableModes: string[];
  supportsRagbenchDomain: boolean;
  supportsJudgeModel: boolean;
  defaultLimit: number;
}

export interface EvalQuickPreset {
  id: string;
  label: string;
  description: string;
  suite: string;
  arms: string[];
  limit?: number;
  mode?: string;
  inProcess: boolean;
  crawlCorpus: boolean;
  ragbenchDomain?: string;
}

export interface EvalCatalogResponse {
  ok: boolean;
  evalsAvailable: boolean;
  evalsDir?: string | null;
  runScript?: string;
  hint?: string;
  workingDirectory?: string;
  totalSuites: number;
  matchedSuites: number;
  families: EvalFamilyInfo[];
  suites: EvalSuiteSpec[];
  presets: EvalQuickPreset[];
  ragbenchDomains: string[];
  providers: string[];
}

export interface EvalReportArmSummary {
  arm: string;
  totalCases: number;
  errors: number;
  primaryScore: number;
  primaryMetricName: string;
  p50Ms?: number;
}

export interface EvalPairedSummary {
  baseline: string;
  other: string;
  primaryDeltaPp: number;
  baselineWins: number;
  ties: number;
  baselineLosses: number;
}

export interface EvalReportSummary {
  reportId: string;
  track: string;
  family: string;
  category?: string;
  categoryLabel?: string;
  baseline: string;
  jsonPath: string;
  hasMarkdown: boolean;
  mdPath?: string;
  hasEconomics?: boolean;
  targetModel?: string;
  targetProvider?: string;
  costPer1MValidSlaTokensUsd?: number;
  grossMarginPct?: number;
  qualityAtMaxContext?: number;
  qualityFloorPassed?: boolean;
  peakValidGoodputTokPerSec?: number;
  maxContextTokens?: number;
  modifiedAt: string;
  totalCases: number;
  totalErrors: number;
  primaryMetricName: string;
  bestArm?: string;
  bestScore?: number;
  arms: EvalReportArmSummary[];
  paired?: EvalPairedSummary[];
}

export interface EvalSelectableModel {
  id: string;
  label: string;
  kind: 'local' | 'remote' | string;
  provider: string;
  runner?: string;
  running?: boolean;
  apiBase?: string;
  auth?: string;
  kvCacheQuantFormat?: string;
  maxKvCacheLength?: number;
  inputPricePer1M?: number;
  outputPricePer1M?: number;
  cacheReadPricePer1M?: number;
}

export interface EvalTcoPreset {
  id: string;
  label: string;
  remoteApiMode: boolean;
  gpuServerCapexUsd: number;
  kvOffloadCapexUsd: number;
  amortizationMonths: number;
  gpuPowerKw: number;
  kvOffloadPowerKw: number;
  pue: number;
  electricityUsdPerKwh: number;
  gpuRackU: number;
  kvOffloadRackU: number;
  coloUsdPerUMonth: number;
  utilization: number;
  premiumSellPricePer1M: number;
}

export interface EvalSelectableModelsResponse {
  ok: boolean;
  localModels: EvalSelectableModel[];
  remoteModels: EvalSelectableModel[];
  tcoPresets: EvalTcoPreset[];
}

export interface LongContextQualityRow {
  arm: string;
  contextTokens: number;
  rulerNiahScore: number;
  rulerVtScore: number;
  mrcrScore: number;
  longBenchV2Score: number;
  compositeQuality: number;
  klAvailable: boolean;
  meanKlDivergence: number;
  p95KlDivergence: number;
  perplexityDriftPct: number;
  top1AgreementRate: number;
  meetsQualityFloor: boolean;
  evaluatedCases: number;
  errors: number;
}

export interface LongContextGoodputRow {
  arm: string;
  contextTokens: number;
  concurrency: number;
  totalRequests: number;
  errors: number;
  ttftP50Ms: number;
  ttftP95Ms: number;
  tpotP50Ms: number;
  tpotP95Ms: number;
  itlP95Ms: number;
  interactivityTokPerSec: number;
  aggregateTokPerSec: number;
  slaPassRate: number;
  qualityPassRate: number;
  validSlaGoodputReqPerSec: number;
  validSlaGoodputTokPerSec: number;
  peakKvPoolUtilization: number;
  kvCacheQuantFormat: string;
  activeKvQuantFormat: string;
  hostSwapEnabled: boolean;
  costPer1MValidSlaTokensUsd: number;
  grossMarginUsdPer1M: number;
  grossMarginPct: number;
  meetsQualityFloor: boolean;
}

export interface LongContextArmEconomics {
  arm: string;
  maxContextTokens: number;
  qualityAtMaxContext: number;
  meanQualityAcrossBuckets: number;
  meetsQualityFloorAtMaxContext: boolean;
  peakValidGoodputTokPerSec: number;
  peakInteractivityTokPerSec: number;
  meanKlDivergence: number;
  perplexityDriftPct: number;
  bestCostPer1MValidSlaTokensUsd: number;
  grossMarginUsdPer1M: number;
  grossMarginPct: number;
  roiMultipleVsBaseline: number;
  capexPerHourUsd: number;
  powerOpexPerHourUsd: number;
  coloOpexPerHourUsd: number;
  kvChassisDragPerHourUsd: number;
  totalHourlyCostUsd: number;
  kvCacheQuantFormat: string;
  hostSwapEnabled: boolean;
  peakKvPoolUtilization: number;
}

export interface LongContextParetoPoint {
  id: string;
  arm: string;
  contextTokens: number;
  concurrency: number;
  qualityScore: number;
  interactivityTokPerSec: number;
  costPer1MValidSlaTokensUsd: number;
  meetsQualityFloor: boolean;
  paretoOptimal: boolean;
}

export interface LongContextEconomicsReport {
  schema: string;
  suite: string;
  generatedAt: string;
  baselineArm: string;
  targetModel: string;
  targetProvider: string;
  targetRunner: string;
  contextBuckets: number[];
  concurrencyLevels: number[];
  sloTtftMs: number;
  sloTpotMs: number;
  qualityFloorRatio: number;
  tcoConfig: EvalTcoPreset & {
    qualityFloorRatio?: number;
    degradedSellPricePer1M?: number;
    inputPricePer1M?: number;
    outputPricePer1M?: number;
    cacheReadPricePer1M?: number;
  };
  qualityByContext: LongContextQualityRow[];
  goodputMatrix: LongContextGoodputRow[];
  armEconomics: LongContextArmEconomics[];
  paretoQualityCost: LongContextParetoPoint[];
  paretoInteractivityCost: LongContextParetoPoint[];
}

export interface EvalJobEntry {
  jobId: string;
  suite: string;
  family: string;
  status: 'running' | 'completed' | 'failed' | 'cancelled' | string;
  pid: number;
  startedAt: string;
  finishedAt?: string;
  elapsedMs?: number;
  exitCode?: number;
  evalsDir?: string;
  runsDir?: string;
  logFile?: string;
  compareJsonPath?: string;
  compareMdPath?: string;
  provider?: string;
  runner?: string;
  model?: string;
  effort?: string;
  arms?: string[];
  limit?: number;
  command?: string[];
  commandLine?: string;
  logTail?: string;
  error?: string;
  reportSummary?: EvalReportSummary;
}

export interface EvalJobsResponse {
  ok: boolean;
  total: number;
  running: number;
  completed: number;
  failed: number;
  cancelled: number;
  jobs: EvalJobEntry[];
}

export interface EvalJobDetailResponse {
  ok: boolean;
  job: EvalJobEntry;
}

export interface EvalRunRequest {
  suite: string;
  arms?: string[];
  limit?: number | null;
  topK?: number | null;
  concurrency?: number | null;
  provider?: string | null;
  runner?: string | null;
  auth?: string | null;
  credential?: string | null;
  model?: string | null;
  effort?: string | null;
  apiBase?: string | null;
  mode?: string | null;
  ragbenchDomain?: string | null;
  crawlCorpus?: boolean | null;
  crawlProvider?: string | null;
  crawlAuth?: string | null;
  crawlCredential?: string | null;
  crawlModel?: string | null;
  projectDir?: string | null;
  reuseProject?: string | null;
  jobName?: string | null;
  baseline?: string | null;
  judgeModel?: string | null;
  observerModel?: string | null;
  observerConcurrency?: number | null;
  inProcess?: boolean | null;
  resume?: boolean | null;
  dryRun?: boolean | null;
  extraArgs?: string[];
  workingDirectory?: string | null;
}

export interface EvalRunResponse {
  ok: boolean;
  dryRun?: boolean;
  jobId?: string;
  suite?: string;
  family?: string;
  command?: string[];
  commandLine?: string;
  job?: EvalJobEntry;
  error?: string;
}

export interface EvalReportsResponse {
  ok: boolean;
  total: number;
  reports: EvalReportSummary[];
}

export interface EvalReportDetailResponse {
  ok: boolean;
  reportId: string;
  jsonPath: string;
  mdPath?: string | null;
  modifiedAt: string;
  markdown?: string;
  economicsPath?: string | null;
  economics?: LongContextEconomicsReport;
  report: {
    schema?: string;
    track?: string;
    baseline?: string;
    arms?: Array<{
      arm: string;
      track?: string;
      totalCases: number;
      errors: number;
      primaryScore: number;
      primaryMetricName: string;
      metrics?: Record<string, number>;
      perCasePrimaryScores?: Record<string, number>;
    }>;
    paired?: Array<{
      baseline: string;
      other: string;
      commonCases: number;
      baselineWins: number;
      ties: number;
      baselineLosses: number;
      primaryDeltaPp: number;
      divergentCases?: Array<{
        caseId: string;
        baselineScore: number;
        otherScore: number;
        delta: number;
      }>;
    }>;
  };
}

@Injectable({ providedIn: 'root' })
export class HarnessEvalsService {
  private readonly baseUrl = '/api/agents/chat/evals';

  constructor(private readonly http: HttpClient) {}

  catalog(family?: string, query?: string, workingDirectory?: string): Observable<EvalCatalogResponse> {
    let params = new HttpParams();
    if (family && family !== 'all') params = params.set('family', family);
    if (query) params = params.set('query', query);
    if (workingDirectory) params = params.set('workingDirectory', workingDirectory);
    return this.http.get<EvalCatalogResponse>(`${this.baseUrl}/catalog`, { params });
  }

  models(): Observable<EvalSelectableModelsResponse> {
    return this.http.get<EvalSelectableModelsResponse>(`${this.baseUrl}/models`);
  }

  listJobs(status = 'all', workingDirectory?: string): Observable<EvalJobsResponse> {
    let params = new HttpParams().set('status', status || 'all');
    if (workingDirectory) params = params.set('workingDirectory', workingDirectory);
    return this.http.get<EvalJobsResponse>(`${this.baseUrl}/jobs`, { params });
  }

  getJob(jobId: string, tail = 150, workingDirectory?: string): Observable<EvalJobDetailResponse> {
    let params = new HttpParams().set('tail', String(tail));
    if (workingDirectory) params = params.set('workingDirectory', workingDirectory);
    return this.http.get<EvalJobDetailResponse>(`${this.baseUrl}/jobs/${encodeURIComponent(jobId)}`, { params });
  }

  startRun(request: EvalRunRequest): Observable<EvalRunResponse> {
    return this.http.post<EvalRunResponse>(`${this.baseUrl}/run`, request);
  }

  cancelJob(jobId: string, workingDirectory?: string): Observable<{ ok: boolean; killed: boolean; job: EvalJobEntry }> {
    let params = new HttpParams();
    if (workingDirectory) params = params.set('workingDirectory', workingDirectory);
    return this.http.post<{ ok: boolean; killed: boolean; job: EvalJobEntry }>(
      `${this.baseUrl}/jobs/${encodeURIComponent(jobId)}/cancel`,
      {},
      { params }
    );
  }

  listReports(family?: string, query?: string, limit = 100, workingDirectory?: string): Observable<EvalReportsResponse> {
    let params = new HttpParams().set('limit', String(limit));
    if (family && family !== 'all') params = params.set('family', family);
    if (query) params = params.set('query', query);
    if (workingDirectory) params = params.set('workingDirectory', workingDirectory);
    return this.http.get<EvalReportsResponse>(`${this.baseUrl}/reports`, { params });
  }

  getReport(reportId: string, workingDirectory?: string): Observable<EvalReportDetailResponse> {
    let params = new HttpParams();
    if (workingDirectory) params = params.set('workingDirectory', workingDirectory);
    return this.http.get<EvalReportDetailResponse>(`${this.baseUrl}/reports/${encodeURIComponent(reportId)}`, { params });
  }

  getPeerReport(peer: string, reportId: string, workingDirectory?: string): Observable<EvalReportDetailResponse> {
    let params = new HttpParams();
    if (workingDirectory) params = params.set('workingDirectory', workingDirectory);
    return this.http.get<EvalReportDetailResponse>(
      `${this.baseUrl}/peers/${encodeURIComponent(peer)}/reports/${encodeURIComponent(reportId)}`,
      { params }
    );
  }

  categories(peer = 'all', workingDirectory?: string): Observable<EvalCategoriesResponse> {
    let params = new HttpParams().set('peer', peer || 'all');
    if (workingDirectory) params = params.set('workingDirectory', workingDirectory);
    return this.http.get<EvalCategoriesResponse>(`${this.baseUrl}/categories`, { params });
  }

  tracker(opts: {
    peer?: string;
    category?: string;
    family?: string;
    suite?: string;
    model?: string;
    provider?: string;
    query?: string;
    sortBy?: string;
    limit?: number;
    offset?: number;
    workingDirectory?: string;
  } = {}): Observable<EvalTrackerResponse> {
    let params = new HttpParams().set('peer', opts.peer || 'all');
    if (opts.category && opts.category !== 'all') params = params.set('category', opts.category);
    if (opts.family && opts.family !== 'all') params = params.set('family', opts.family);
    if (opts.suite) params = params.set('suite', opts.suite);
    if (opts.model) params = params.set('model', opts.model);
    if (opts.provider) params = params.set('provider', opts.provider);
    if (opts.query) params = params.set('query', opts.query);
    if (opts.sortBy) params = params.set('sortBy', opts.sortBy);
    if (opts.limit != null) params = params.set('limit', String(opts.limit));
    if (opts.offset != null) params = params.set('offset', String(opts.offset));
    if (opts.workingDirectory) params = params.set('workingDirectory', opts.workingDirectory);
    return this.http.get<EvalTrackerResponse>(`${this.baseUrl}/tracker`, { params });
  }

  recordEval(request: RecordEvalRequest): Observable<{ ok: boolean; record: TrackedEvalRecord }> {
    return this.http.post<{ ok: boolean; record: TrackedEvalRecord }>(`${this.baseUrl}/tracker`, request);
  }

  leaderboard(category?: string, peer = 'all', limit = 50, workingDirectory?: string): Observable<EvalLeaderboardResponse> {
    let params = new HttpParams().set('peer', peer || 'all').set('limit', String(limit));
    if (category && category !== 'all') params = params.set('category', category);
    if (workingDirectory) params = params.set('workingDirectory', workingDirectory);
    return this.http.get<EvalLeaderboardResponse>(`${this.baseUrl}/leaderboard`, { params });
  }

  peerResources(peer = 'all', workingDirectory?: string): Observable<PeerResourcesResponse> {
    let params = new HttpParams().set('peer', peer || 'all');
    if (workingDirectory) params = params.set('workingDirectory', workingDirectory);
    return this.http.get<PeerResourcesResponse>(`${this.baseUrl}/peers/resources`, { params });
  }

  scheduleTask(request: ScheduleTaskRequest): Observable<ScheduleDecisionResponse> {
    return this.http.post<ScheduleDecisionResponse>(`${this.baseUrl}/schedule`, request);
  }
}

export interface EvalLeaderboardRow {
  category: string;
  model: string;
  provider: string;
  peer: string;
  hostname?: string;
  localModel: boolean;
  meanScore: number;
  confidenceAdjustedScore: number;
  sampleCount: number;
  totalCases: number;
  totalErrors: number;
  errorRate: number;
  avgLatencyMs?: number;
  avgTokensPerSec?: number;
  avgCostPer1MUsd?: number;
  latestRecordedAt?: string;
  latestReportId?: string;
  suites?: string[];
}

export interface EvalCategorySummary {
  id: string;
  label: string;
  description: string;
  aliases: string[];
  families: string[];
  suiteCount: number;
  recordCount: number;
  modelCount: number;
  peers: string[];
  latestRecordedAt?: string;
  bestModel?: string;
  bestProvider?: string;
  bestPeer?: string;
  bestScore?: number;
  bestConfidenceScore?: number;
  topModels?: EvalLeaderboardRow[];
}

export interface EvalCategoriesResponse {
  ok: boolean;
  totalCategories: number;
  populatedCategories: number;
  totalRecords: number;
  peerScope?: string;
  peersQueried?: string[];
  peerErrors?: string[];
  categories: EvalCategorySummary[];
}

export interface TrackedEvalRecord {
  recordId: string;
  source: string;
  category: string;
  tags: string[];
  family: string;
  suiteId: string;
  arm: string;
  model: string;
  provider: string;
  peer: string;
  hostname?: string;
  localModel: boolean;
  score: number;
  primaryMetricName: string;
  primaryMetricRaw: number;
  passedCases: number;
  totalCases: number;
  errorCount: number;
  latencyP50Ms?: number;
  tokensPerSec?: number;
  costPer1MTokensUsd?: number;
  qualityFloorPassed?: boolean;
  reportId?: string;
  recordedAt: string;
}

export interface EvalTrackerResponse {
  ok: boolean;
  total: number;
  returned: number;
  offset: number;
  limit: number;
  peerScope?: string;
  peersQueried?: string[];
  peerErrors?: string[];
  records: TrackedEvalRecord[];
}

export interface RecordEvalRequest {
  category: string;
  model: string;
  score: number;
  provider?: string;
  suite?: string;
  family?: string;
  arm?: string;
  passedCases?: number;
  totalCases?: number;
  errorCount?: number;
  latencyP50Ms?: number;
  tokensPerSec?: number;
  localModel?: boolean;
  workingDirectory?: string;
}

export interface EvalLeaderboardResponse {
  ok: boolean;
  category?: string;
  count: number;
  peerScope?: string;
  peersQueried?: string[];
  peerErrors?: string[];
  rankings: EvalLeaderboardRow[];
}

export interface PeerGpuInfo {
  index: number;
  name: string;
  totalVramMb: number;
  usedVramMb: number;
  freeVramMb: number;
  utilizationPct: number;
}

export interface PeerResourceNode {
  peer: string;
  hostname: string;
  homeId?: string;
  osName?: string;
  osArch?: string;
  platform?: string;
  backendProfile?: string;
  online: boolean;
  allowModels: boolean;
  allowEvals: boolean;
  allowHostControl: boolean;
  cpuCores: number;
  cpuLoad: number;
  loadAverage1m: number;
  ramTotalMb: number;
  ramFreeMb: number;
  totalVramMb: number;
  freeVramMb: number;
  gpus: PeerGpuInfo[];
  activeAgents: number;
  runningEvalJobs: number;
  runningModels: string[];
  installedModels: string[];
  availabilityScore: number;
  status: string;
  sampledAt: string;
  error?: string;
}

export interface PeerResourcesResponse {
  ok: boolean;
  peerCount: number;
  onlineCount: number;
  peers: PeerResourceNode[];
  peerErrors?: string[];
}

export interface ScheduleTaskRequest {
  taskType: string;
  localOnly?: boolean;
  preferredModel?: string | null;
  requiredProvider?: string | null;
  allowedPeers?: string[];
  excludedPeers?: string[];
  minQualityScore?: number | null;
  minFreeVramMb?: number | null;
  minFreeRamMb?: number | null;
  maxCpuLoad?: number | null;
  weightQuality?: number | null;
  weightAvailability?: number | null;
  weightPerformance?: number | null;
  limit?: number;
  workingDirectory?: string | null;
}

export interface ScheduledCandidate {
  peer: string;
  hostname: string;
  model: string;
  provider: string;
  localModel: boolean;
  warmModel: boolean;
  dispatchTarget: string;
  compositeScore: number;
  qualityScore: number;
  availabilityScore: number;
  performanceScore: number;
  evidenceSource: string;
  evalSampleCount: number;
  evalMeanScore: number;
  avgLatencyMs?: number;
  avgTokensPerSec?: number;
  peerStatus: string;
  peerFreeVramMb: number;
  peerFreeRamMb: number;
  peerCpuLoad: number;
  reason: string;
}

export interface RejectedScheduleCandidate {
  peer: string;
  model: string;
  provider: string;
  reason: string;
}

export interface ScheduleDecisionResponse {
  ok: boolean;
  category: {
    id: string;
    label: string;
    description: string;
  };
  hasRecommendation: boolean;
  recommended?: ScheduledCandidate | null;
  candidateCount: number;
  rankedCandidates: ScheduledCandidate[];
  rejectedCandidates: RejectedScheduleCandidate[];
  peerResources: PeerResourceNode[];
  peerErrors?: string[];
}

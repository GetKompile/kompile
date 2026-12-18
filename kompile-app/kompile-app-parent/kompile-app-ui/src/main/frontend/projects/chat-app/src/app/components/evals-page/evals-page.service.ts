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
  baseline: string;
  jsonPath: string;
  hasMarkdown: boolean;
  mdPath?: string;
  modifiedAt: string;
  totalCases: number;
  totalErrors: number;
  primaryMetricName: string;
  bestArm?: string;
  bestScore?: number;
  arms: EvalReportArmSummary[];
  paired?: EvalPairedSummary[];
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
}

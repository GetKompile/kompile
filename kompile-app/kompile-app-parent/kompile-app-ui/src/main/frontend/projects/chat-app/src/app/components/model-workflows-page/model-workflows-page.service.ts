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
  abliterationMethods: string[];
  abliterationLayerStrategies: string[];
  optimizationProfiles: string[];
  quantizationDtypes: string[];
  evalBenchmarks: string[];
  models: LocalModelEntry[];
}

export interface ModelWorkflowJob {
  ok?: boolean;
  jobId: string;
  workflowType: string;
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
}

export interface RegisterCatalogModelRequest {
  modelId: string;
  sourcePath: string;
  baseModelId?: string;
  workflowType?: string;
  adapterOnly?: boolean;
  tags?: string[];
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

  cancelJob(jobId: string): Observable<ModelWorkflowJob> {
    return this.http.post<ModelWorkflowJob>(`${this.base}/workflows/jobs/${encodeURIComponent(jobId)}/cancel`, {});
  }

  registerModel(req: RegisterCatalogModelRequest): Observable<{ ok: boolean; model?: LocalModelEntry; message?: string }> {
    return this.http.post<{ ok: boolean; model?: LocalModelEntry; message?: string }>(
      `${this.base}/catalog/register`,
      req
    );
  }
}

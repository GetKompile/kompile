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
import { BaseService } from './base.service';

export interface PslQueryRequest {
  seedNodeIds: string[];
  evidence?: Record<string, number>;
  maxDepth?: number;
  maxNodes?: number;
}

export interface PslRulesRequest {
  seedNodeIds: string[];
  rules: string[];
  evidence?: Record<string, number>;
  maxDepth?: number;
  maxNodes?: number;
}

export interface PslInferenceResult {
  inferredTruth: Record<string, number>;
  observedTruth: Record<string, number>;
  priors: Record<string, number>;
  atomToNodeId: Record<string, string>;
  atomToTitle: Record<string, string>;
  rules: string[];
  topViolations: string[];
  stats: Record<string, any>;
  computedAt?: string;
  computationTimeMs: number;
}

@Injectable({
  providedIn: 'root'
})
export class PslService extends BaseService {
  private readonly apiPath = '/attribution/psl';

  constructor(private readonly http: HttpClient) {
    super();
  }

  infer(request: PslQueryRequest): Observable<PslInferenceResult> {
    return this.http.post<PslInferenceResult>(`${this.backendUrl}${this.apiPath}/infer`, request);
  }

  inferFromNode(nodeId: string, maxDepth: number = 3, maxNodes: number = 100): Observable<PslInferenceResult> {
    const params = new HttpParams()
      .set('nodeId', nodeId)
      .set('maxDepth', maxDepth.toString())
      .set('maxNodes', maxNodes.toString());
    return this.http.get<PslInferenceResult>(`${this.backendUrl}${this.apiPath}/infer`, { params });
  }

  inferWithRules(request: PslRulesRequest): Observable<PslInferenceResult> {
    return this.http.post<PslInferenceResult>(`${this.backendUrl}${this.apiPath}/infer/rules`, request);
  }

  stats(nodeId?: string | null, maxDepth: number = 3, maxNodes: number = 100): Observable<Record<string, any>> {
    let params = new HttpParams()
      .set('maxDepth', maxDepth.toString())
      .set('maxNodes', maxNodes.toString());
    if (nodeId && nodeId.trim()) {
      params = params.set('nodeId', nodeId.trim());
    }
    return this.http.get<Record<string, any>>(`${this.backendUrl}${this.apiPath}/stats`, { params });
  }
}

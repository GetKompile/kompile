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
import { HttpClient } from '@angular/common/http';
import { Observable } from 'rxjs';
import { BaseService } from './base.service';

export type GraphRagSearchType = 'LOCAL' | 'HYBRID' | 'GLOBAL' | 'CAUSAL' | 'PROBABILISTIC';
export type GraphRagContextMode = 'LEGACY_TEXT' | 'COMPACT_GRAPH';

export interface GraphRagSearchTypeInfo {
  id: string;
  name: string;
  description: string;
}

export interface GraphRagInfoResponse {
  available: boolean;
  type: string;
  serviceClass?: string;
  description?: string;
  searchTypes?: GraphRagSearchTypeInfo[];
}

export interface GraphRagSearchRequest {
  query: string;
  searchType?: GraphRagSearchType;
  maxResults?: number;
  conversationId?: string;
  factSheetId?: number | null;
  contextMode?: GraphRagContextMode;
}

export interface GraphRagEntity {
  id?: string;
  name?: string;
  label?: string;
  type?: string;
  category?: string;
  description?: string;
  score?: number;
}

export interface GraphRagRelationship {
  source?: string;
  sourceId?: string;
  target?: string;
  targetId?: string;
  type?: string;
  relation?: string;
  description?: string;
  weight?: number;
}

export interface GraphRagSearchResponse {
  answer?: string;
  context?: string;
  durationMs?: number;
  searchType?: string;
  available?: boolean;
  error?: string;
  entities?: GraphRagEntity[];
  relationships?: GraphRagRelationship[];
  communities?: Array<Record<string, unknown>>;
  sourceChunks?: Array<string | Record<string, unknown>>;
}

@Injectable({ providedIn: 'root' })
export class GraphRagService extends BaseService {
  private readonly baseUrl = `${this.backendUrl}/graph-rag`;

  constructor(private readonly http: HttpClient) {
    super();
  }

  getInfo(): Observable<GraphRagInfoResponse> {
    return this.http.get<GraphRagInfoResponse>(`${this.baseUrl}/info`);
  }

  search(request: GraphRagSearchRequest): Observable<GraphRagSearchResponse> {
    return this.http.post<GraphRagSearchResponse>(`${this.baseUrl}/search`, request);
  }
}

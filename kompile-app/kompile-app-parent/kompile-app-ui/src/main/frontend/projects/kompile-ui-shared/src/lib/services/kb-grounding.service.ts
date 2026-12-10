/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import { Injectable } from '@angular/core';
import { HttpClient, HttpContext } from '@angular/common/http';
import { Observable } from 'rxjs';
import { map } from 'rxjs/operators';
import { BaseService } from './base.service';
import { SKIP_ERROR_SNACKBAR } from './http-error.interceptor';

export type StrengthBand = 'ESTABLISHED' | 'HIGH' | 'PROBABLE' | 'SPECULATIVE' | 'SUPPRESSED';

export function confidenceToStrengthBand(confidence: number): StrengthBand {
  if (confidence >= 0.85) return 'ESTABLISHED';
  if (confidence >= 0.70) return 'HIGH';
  if (confidence >= 0.50) return 'PROBABLE';
  if (confidence >= 0.30) return 'SPECULATIVE';
  return 'SUPPRESSED';
}

export interface OpinionDto {
  belief: number;
  disbelief: number;
  uncertainty: number;
  expectation: number;
}

export interface VerifyRequest {
  atom: string;
  factSheetId?: number | null;
}

export interface GroundingMeta {
  factSheetId: number;
  asOf: string;
  stale: boolean;
  stalenessBudgetMs: number;
  kbVersion: number;
  sessionId?: string;
}

export interface VerifyResponse {
  verdict: 'SUPPORTED' | 'REFUTED' | 'UNKNOWN';
  confidence: number;
  evidenceAtoms: string[];
  activatedRules: string[];
  derivationDepth: number;
  sourceProvenance: string[];
  calibratedConfidence: number;
  strengthBand: StrengthBand;
  meta: GroundingMeta;
}

export interface QueryConjunct {
  predicate: string;
  args: string[];
}

export interface QueryRequest {
  conjuncts?: QueryConjunct[];
  /** Legacy shorthand normalized automatically into {@link conjuncts} before POST. */
  predicate?: string;
  args?: string[];
  factSheetId?: number | null;
  maxResults?: number;
  minConfidence?: number;
}

export interface QueryBinding {
  variable: string;
  value: string;
  displayValue?: string;
  confidence: number;
}

export interface QueryBindingRowDto {
  variables: Record<string, string>;
  confidence: number;
  matchedAtoms?: string[];
  displayVariables?: Record<string, string>;
}

export interface QueryResponse {
  predicate?: string;
  /** Normalized per-row variable bindings populated from backend BindingRow.variables. */
  bindings: QueryBinding[][];
  /** Raw backend binding rows including displayVariables and matchedAtoms. */
  rows?: QueryBindingRowDto[];
  totalBindings: number;
  total: number;
  truncated?: boolean;
  meta?: GroundingMeta;
}

export interface KbFactEntry {
  atom: string;
  predicate: string;
  args: string[];
  displayArgs?: string[];
  value: number;
  confidence: number;
  inferred: boolean;
  hard: boolean;
  source?: string | null;
}

export interface FactsResponse {
  facts: KbFactEntry[];
  total: number;
  observedCount: number;
  inferredCount: number;
  offset: number;
  limit: number;
  hasMore: boolean;
}

export interface KbEntityEntry {
  name: string;
  displayName: string;
  factCount: number;
  predicates: string[];
}

export interface EntitiesResponse {
  entities: KbEntityEntry[];
  total: number;
  offset: number;
  limit: number;
  hasMore: boolean;
}

export interface RetractRequest {
  factSheetId: number;
  atomKey: string;
  mode?: 'retract' | 'revise';
}

export interface RetractResponse {
  status: string;
  atomKey: string;
  dependentAtomsUnsupported?: string[];
  dependentAtomsWeakened?: string[];
  cascadeTriggered?: boolean;
  meta?: GroundingMeta;
}

export interface ExplainRequest {
  atom: string;
  factSheetId?: number | null;
  depth?: number;
}

export interface ConfidenceBreakdownDto {
  pslScore?: number;
  mebnScore?: number;
  embeddingScore?: number;
  groundingScore?: number;
  fusedScore?: number;
}

export interface DerivationTreeNodeDto {
  atom: string;
  /** Human-readable display label; present when the backend resolved the atom key to an entity title. */
  title?: string;
  confidence: number;
  rule?: string;
  source?: string;
  children?: DerivationTreeNodeDto[];
}

export interface EntailmentRecordDto {
  /** Java EntailmentRecord wire field (e.g. "isActive(alice)"). */
  groundedRvOrAtomKey?: string;
  /** Java EntailmentRecord posterior/soft-truth score in [0, 1]. */
  posterior?: number;
  /** Findings/facts supporting this entailment. */
  supportingFindingKeys?: string[];
  /** Rules that fired to produce this entailment. */
  activatedRules?: string[];
  /** Rules that almost fired (distance prefixed with "d=<value>: "). */
  nearMissRules?: string[];
  computedAt?: string;
  inferenceRunId?: string;
  /** Legacy / simplified client fields kept for backwards compatibility. */
  conclusion?: string;
  confidence?: number;
  rule?: string;
}

export interface AttributionStepDto {
  stepId?: string;
  kind?: string;
  summary?: string;
  confidence?: number;
  rule?: string;
  source?: string;
}

export interface TraceGapDto {
  stepId?: string;
  question?: string;
  reason?: string;
  severity?: string;
}

export interface ReasoningTrailDto {
  targetId: string;
  question: string;
  confidence: number;
  breakdown?: ConfidenceBreakdownDto;
  derivationTree?: DerivationTreeNodeDto;
  entailments?: EntailmentRecordDto[];
  evidence?: string[];
  activatedRules?: string[];
  inferenceMode?: string;
  naturalLanguageSummary?: string;
  computedAt?: string;
  stale?: boolean;
  attributionIndex?: AttributionStepDto[];
  traceGaps?: TraceGapDto[];
}

export interface ExplainResponse {
  atom: string;
  verdict?: string;
  confidence?: number;
  summary?: string;
  derivation?: string;
  trail?: ReasoningTrailDto;
  naturalLanguageSummary?: string;
  meta?: GroundingMeta;
}

// Unified explain endpoint — POST /api/explain — GROUNDING | HYBRID | CAUSAL | MEBN | PSL modes
export interface UnifiedExplainRequest {
  target: string;
  factSheetId?: number | null;
  depth?: number;
  mode?: 'GROUNDING' | 'HYBRID' | 'CAUSAL' | 'MEBN' | 'PSL';
  format?: 'json' | 'prov-n' | 'prov-json';
  sessionId?: string;
}

export interface FusedModalityEvidenceDto {
  modality: string;
  confidence: number;
  summary: string;
  trail?: ReasoningTrailDto;
}

export interface FusedExplainResponse {
  targetId: string;
  fusedConfidence: number;
  modalityCount: number;
  activeModalityCount: number;
  naturalLanguageAnswer?: string;
  summaries?: string[];
  computedAt?: string;
  trail?: {
    targetId?: string;
    fusedConfidence?: number;
    modalities?: FusedModalityEvidenceDto[];
  };
  llmContext?: string;
  attributionIndex?: AttributionStepDto[];
  traceGaps?: TraceGapDto[];
}

export interface LearnedRuleWeightsResponse {
  programId: string;
  version: number;
  weights: Record<string, number>;
  availablePrograms: string[];
  message?: string | null;
}

export interface LearnedCausalEdgeWeight {
  mFragName: string;
  conditionDescription: string;
  learnedStrength: number;
}

export interface UnifiedExplainResponse {
  targetId: string;
  inferenceMode: string;
  verdict?: string;
  confidence: number;
  naturalLanguageSummary?: string;
  derivationTreeJson?: string;
  evidence?: string[];
  activatedRules?: string[];
  computedAt?: string;
  trail?: ReasoningTrailDto;
  attributionIndex?: AttributionStepDto[];
  traceGaps?: TraceGapDto[];
}

export interface AssertRequest {
  atom: string;
  value: number;
  source?: string;
  factSheetId?: number | null;
}

export interface AssertResponse {
  status: 'ASSERTED' | 'RETRACTED' | 'CONTRADICTION_DETECTED' | 'CONFLICT_QUEUED' | string;
  version?: number;
  contradictions?: string[];
  cascadeTriggered?: boolean;
  meta?: GroundingMeta;
  /** Legacy compatibility fields */
  atom?: string;
  accepted?: boolean;
  previousValue?: number;
  newValue?: number;
  message?: string;
}

export interface BatchVerifyRequest {
  factSheetId?: number | null;
  atomKeys: string[];
  minConfidence?: number;
}
export interface BatchVerifyResultSummary {
  verdict: string;
  confidence: number;
  evidenceCount: number;
  evaluatedAt: string;
  calibratedConfidence?: number;
  strengthBand?: StrengthBand;
}
export interface BatchVerifyResponse {
  results: Record<string, BatchVerifyResultSummary>;
  totalCount: number;
  factSheetId: number;
  timestamp: string;
}

export interface PredicateEntry {
  name: string;
  count: number;
  inferred: boolean;
  arity?: number;
  sampleAtom?: string | null;
}

export interface PredicatesResponse {
  predicates: PredicateEntry[];
}

@Injectable({ providedIn: 'root' })
export class KbGroundingService extends BaseService {
  private readonly base = `${this.backendUrl}/kb-grounding`;

  constructor(private http: HttpClient) {
    super();
  }

  listPredicates(factSheetId?: number | null, query?: string, entity?: string): Observable<PredicatesResponse> {
    const params: Record<string, string> = {};
    if (factSheetId !== null && factSheetId !== undefined) {
      params['factSheetId'] = String(factSheetId);
    }
    if (query && query.trim()) {
      params['query'] = query.trim();
    }
    if (entity && entity.trim()) {
      params['entity'] = entity.trim();
    }
    return this.http.get<PredicatesResponse>(`${this.base}/predicates`, { params });
  }

  listFacts(opts: {
    factSheetId?: number | null;
    query?: string;
    predicate?: string;
    entity?: string;
    kind?: 'all' | 'observed' | 'inferred';
    limit?: number;
    offset?: number;
  } = {}): Observable<FactsResponse> {
    const params: Record<string, string> = {};
    if (opts.factSheetId !== null && opts.factSheetId !== undefined) {
      params['factSheetId'] = String(opts.factSheetId);
    }
    if (opts.query && opts.query.trim()) params['query'] = opts.query.trim();
    if (opts.predicate && opts.predicate.trim()) params['predicate'] = opts.predicate.trim();
    if (opts.entity && opts.entity.trim()) params['entity'] = opts.entity.trim();
    if (opts.kind && opts.kind !== 'all') params['kind'] = opts.kind;
    if (opts.limit !== undefined) params['limit'] = String(opts.limit);
    if (opts.offset !== undefined) params['offset'] = String(opts.offset);
    return this.http.get<FactsResponse>(`${this.base}/facts`, { params });
  }

  listEntities(opts: {
    factSheetId?: number | null;
    query?: string;
    predicate?: string;
    limit?: number;
    offset?: number;
  } = {}): Observable<EntitiesResponse> {
    const params: Record<string, string> = {};
    if (opts.factSheetId !== null && opts.factSheetId !== undefined) {
      params['factSheetId'] = String(opts.factSheetId);
    }
    if (opts.query && opts.query.trim()) params['query'] = opts.query.trim();
    if (opts.predicate && opts.predicate.trim()) params['predicate'] = opts.predicate.trim();
    if (opts.limit !== undefined) params['limit'] = String(opts.limit);
    if (opts.offset !== undefined) params['offset'] = String(opts.offset);
    return this.http.get<EntitiesResponse>(`${this.base}/entities`, { params });
  }

  verify(req: VerifyRequest): Observable<VerifyResponse> {
    return this.http.post<VerifyResponse>(`${this.base}/verify`, req);
  }

  query(req: QueryRequest): Observable<QueryResponse> {
    const conjuncts: QueryConjunct[] = req.conjuncts && req.conjuncts.length > 0
      ? req.conjuncts
      : (req.predicate ? [{ predicate: req.predicate, args: req.args || [] }] : []);
    return this.http.post<{
      bindings?: QueryBindingRowDto[];
      total?: number;
      truncated?: boolean;
      meta?: GroundingMeta;
    }>(`${this.base}/query`, {
      conjuncts,
      factSheetId: req.factSheetId ?? 0,
      maxResults: req.maxResults ?? 200,
      minConfidence: req.minConfidence ?? 0.0
    }).pipe(
      map(raw => {
        const rows = raw?.bindings || [];
        const normalized: QueryBinding[][] = rows.map(row => {
          const vars = row.variables || {};
          const disp = row.displayVariables || {};
          return Object.keys(vars).map(variable => ({
            variable,
            value: vars[variable],
            displayValue: disp[variable] || vars[variable],
            confidence: row.confidence ?? 0
          }));
        });
        const total = raw?.total ?? normalized.length;
        return {
          predicate: conjuncts[0]?.predicate,
          bindings: normalized,
          rows,
          totalBindings: total,
          total,
          truncated: raw?.truncated,
          meta: raw?.meta
        };
      })
    );
  }

  explain(req: ExplainRequest): Observable<ExplainResponse> {
    return this.http.post<ExplainResponse>(`${this.base}/explain`, req);
  }

  unifiedExplain(req: UnifiedExplainRequest): Observable<UnifiedExplainResponse> {
    return this.http.post<UnifiedExplainResponse>(`${this.backendUrl}/explain`, req);
  }

  explainFused(req: UnifiedExplainRequest): Observable<FusedExplainResponse> {
    return this.http.post<FusedExplainResponse>(`${this.backendUrl}/explain/fused`, req, {
      context: new HttpContext().set(SKIP_ERROR_SNACKBAR, true)
    });
  }

  exportExplainProv(req: UnifiedExplainRequest, fused = false): Observable<string> {
    const endpoint = fused ? `${this.backendUrl}/explain/fused` : `${this.backendUrl}/explain`;
    return this.http.post(endpoint, req, { responseType: 'text' });
  }

  getLearnedRuleWeights(programId = 'default'): Observable<LearnedRuleWeightsResponse> {
    return this.http.get<LearnedRuleWeightsResponse>(
      `${this.backendUrl}/kb/weights`,
      {
        params: { programId },
        context: new HttpContext().set(SKIP_ERROR_SNACKBAR, true)
      }
    );
  }

  getLearnedCausalWeights(factSheetId: number): Observable<LearnedCausalEdgeWeight[]> {
    return this.http.get<LearnedCausalEdgeWeight[]>(
      `${this.backendUrl}/kb/weights/mebn/${factSheetId}`,
      { context: new HttpContext().set(SKIP_ERROR_SNACKBAR, true) }
    );
  }

  assert(req: AssertRequest): Observable<AssertResponse> {
    return this.http.post<AssertResponse>(`${this.base}/assert`, {
      ...req,
      factSheetId: req.factSheetId ?? 0
    });
  }

  retract(req: RetractRequest): Observable<RetractResponse> {
    return this.http.post<RetractResponse>(`${this.base}/retract`, req);
  }

  batchVerify(req: BatchVerifyRequest): Observable<BatchVerifyResponse> {
    return this.http.post<BatchVerifyResponse>(`${this.backendUrl}/kb/verify/batch`, req);
  }
}

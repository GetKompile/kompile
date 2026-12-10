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
import { HttpClient } from '@angular/common/http';
import { Observable } from 'rxjs';
import { BaseService } from './base.service';

export type FolRuleMode = 'ENTAILMENT_AND_PSL' | 'ENTAILMENT_ONLY' | 'PROBABILISTIC';

/**
 * Mirrors ai.kompile.knowledgegraph.reasoning.controller.GraphRulesController.RuleDto.
 *
 * kind values:
 *  - "CUSTOM_FOL" — user-authored true FOL rules (deductive entailment + optional hard PSL)
 *  - "CUSTOM_PSL" — user-authored weighted probabilistic soft rules
 *  - "PSL"        — auto-generated soft propagation rules built from FactStore atoms
 *  - "ONTOLOGY"   — rules compiled from the bound ontology's DOMAIN/RANGE axioms
 *  - "FILE_PSL"   — rules loaded from project-level <dataDir>/rules/*.psl files
 */
export interface RuleDto {
  kind: 'PSL' | 'ONTOLOGY' | 'FILE_PSL' | 'CUSTOM_FOL' | 'CUSTOM_PSL';
  ruleText: string;
  weight: number;
  hard: boolean;
  head: string;
  body: string;
  /** Humanized rule text (derived_/^N stripped, → arrows); falls back to ruleText. */
  displayText?: string;
  id?: string | null;
  name?: string | null;
  mode?: FolRuleMode | null;
  enabled?: boolean;
  deletable?: boolean;
}

export interface DerivedFactPreview {
  atomKey: string;
  value: number;
  confidence: number;
  supportingFacts: string[];
  supportingRules: string[];
}

export interface EntailmentSummary {
  rulesEvaluated: number;
  factsDerived: number;
  roundsCompleted: number;
  complete: boolean;
  elapsedMs: number;
  derivedFacts: DerivedFactPreview[];
  warnings: string[];
}

export interface RulePreviewResult {
  valid: boolean;
  error?: string | null;
  canonicalRuleText: string;
  hard: boolean;
  weight: number;
  datalogEntailable: boolean;
  datalogNote?: string | null;
  previewEntailment: EntailmentSummary;
}

export interface CreateFolRuleRequest {
  name?: string;
  description?: string;
  mode: FolRuleMode;
  ruleText: string;
  weight?: number | null;
  runEntailment?: boolean;
  runProbabilistic?: boolean;
}

export interface CreateFolRuleResponse {
  rule: RuleDto;
  entailment: EntailmentSummary;
  pslRegroundTriggered: boolean;
}

export interface RunEntailmentResponse {
  entailment: EntailmentSummary;
  pslRegroundTriggered: boolean;
  pslVersionsWritten: number;
}

/** Calls the /api/graph/{factSheetId}/rules endpoints. */
@Injectable({ providedIn: 'root' })
export class GraphFolRulesService extends BaseService {

  constructor(private http: HttpClient) {
    super();
  }

  /** Fetch all active rules for the given fact sheet (PSL + ONTOLOGY + FILE_PSL + CUSTOM). */
  getRules(factSheetId: number): Observable<RuleDto[]> {
    return this.http.get<RuleDto[]>(`${this.backendUrl}/graph/${factSheetId}/rules`);
  }

  /** Create a user-authored FOL/probabilistic rule and optionally run entailment immediately. */
  createRule(factSheetId: number, request: CreateFolRuleRequest): Observable<CreateFolRuleResponse> {
    return this.http.post<CreateFolRuleResponse>(`${this.backendUrl}/graph/${factSheetId}/rules`, request);
  }

  /** Delete a user-authored custom FOL rule. */
  deleteRule(factSheetId: number, ruleId: string): Observable<{ deleted: boolean; id: string }> {
    return this.http.delete<{ deleted: boolean; id: string }>(
      `${this.backendUrl}/graph/${factSheetId}/rules/${encodeURIComponent(ruleId)}`
    );
  }

  /** Dry-run preview a rule from the Wizard against the current graph facts without saving. */
  previewRule(
    factSheetId: number,
    request: { mode: FolRuleMode; ruleText: string; weight?: number | null }
  ): Observable<RulePreviewResult> {
    return this.http.post<RulePreviewResult>(`${this.backendUrl}/graph/${factSheetId}/rules/preview`, request);
  }

  /** Run normal deductive FOL entailment (and optionally probabilistic PSL cascade). */
  runEntailment(factSheetId: number, includeProbabilistic = false): Observable<RunEntailmentResponse> {
    return this.http.post<RunEntailmentResponse>(
      `${this.backendUrl}/graph/${factSheetId}/rules/entail`,
      { includeProbabilistic }
    );
  }
}

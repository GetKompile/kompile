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
import { Observable, of } from 'rxjs';
import { tap } from 'rxjs/operators';
import { BaseService } from './base.service';
import { MetricDefinition, OntologySchema } from './process-engine.service';

/** A non-conforming ENTITY node. Mirrors GraphConformanceReport.NodeViolation. */
export interface NodeViolation {
  nodeId: string;
  title: string;
  entityType: string;
  unknownType: boolean;
  messages: string[];
}

/** A non-conforming relationship/edge. Mirrors GraphConformanceReport.EdgeViolation. */
export interface EdgeViolation {
  edgeId: string;
  relationshipType: string;
  sourceType: string;
  targetType: string;
  reason: string;
}

/** An inconsistency detected by the OWL RL reasoner with rule & trace metadata. */
export interface OwlInconsistencyEntry {
  description: string;
  ruleId?: string;
  entityId?: string;
  entityLabel?: string;
  violationDegree?: number;
  premises?: string[];
}

export interface OwlSchemaClassSummary {
  name: string;
  iri?: string;
  superClasses?: string[];
  equivalentClasses?: string[];
  disjointWith?: string[];
  restrictions?: string[];
  entityCount?: number;
}

export interface OwlSchemaObjectPropertySummary {
  name: string;
  iri?: string;
  domain?: string;
  range?: string;
  characteristics?: string[];
  inverseOf?: string;
  subProperties?: string[];
}

export interface OwlSchemaDataPropertySummary {
  name: string;
  iri?: string;
  domain?: string;
  datatype?: string;
  functional?: boolean;
}

export interface OwlSchemaSummary {
  classes?: OwlSchemaClassSummary[];
  objectProperties?: OwlSchemaObjectPropertySummary[];
  dataProperties?: OwlSchemaDataPropertySummary[];
}

export type OwlEntailmentKind = 'INFERRED_TYPE' | 'FUZZY_TYPE' | 'INFERRED_RELATION' | 'INCONSISTENCY';

/** One entailment decision with the OWL RL rule that fired and its step-by-step premises. */
export interface OwlEntailmentDecision {
  kind: OwlEntailmentKind;
  ruleId: string;
  ruleLabel?: string;
  subjectId?: string;
  subjectLabel?: string;
  predicate?: string;
  objectId?: string;
  objectLabel?: string;
  conclusion: string;
  degree: number;
  premises?: string[];
}

/** OWL reasoning status for a fact sheet. Mirrors GET /api/graph-ontology/owl response. */
export interface OwlReasoningStatus {
  factSheetId: number;
  ontologyBound: boolean;
  ontologyName: string | null;
  classCount: number;
  objectPropertyCount: number;
  dataPropertyCount: number;
  axiomCount: number;
  entailmentsMaterialized: number;
  /** Instance-level inferred type assertions (is-a) from the OWL RL pass. */
  inferredTypeCount?: number;
  /** Graded (fuzzy, degree < 1.0) inferred type memberships from the OWL RL pass. */
  inferredFuzzyTypeCount?: number;
  /** Inferred transitive-closure relations (has-a) from the OWL RL pass. */
  inferredRelationCount?: number;
  consistent: boolean;
  inconsistencies?: OwlInconsistencyEntry[];
  sampleEntailments?: string[];
  schema?: OwlSchemaSummary;
  entailmentTraces?: OwlEntailmentDecision[];
  reasonerActive: boolean;
}

/** Result of POST /api/graph-ontology/classify — the full schema + OWL classification run. */
export interface OwlClassificationResult {
  factSheetId: number;
  ontologyBound: boolean;
  ontologyName: string | null;
  inferredTypeCount: number;
  inferredRelationCount: number;
  entitiesClassified: number;
  edgesMaterialized: number;
  consistent: boolean;
  reasonerActive: boolean;
}

/** Result of POST /api/graph-ontology/types/induce — the LLM schema/type enrichment pass. */
export interface OntologyTypeInductionResult {
  changed: boolean;
  aliasesAdded: number;
  typesAdded: number;
  version: number;
}

export interface TypedEntityMatch {
  nodeId: string;
  title?: string;
  matchedTypes: string[];
  directTypes: string[];
  inheritedTypes: string[];
  confidence: number;
}

export interface TypedEntityMatchResponse {
  factSheetId: number;
  queryType: string;
  resolvedType: string;
  includeInherited: boolean;
  matchCount: number;
  matches: TypedEntityMatch[];
}

/** Mirrors ai.kompile.app.web.dto.ontology.GraphConformanceReport. */
export interface OntologyReadinessReport {
  factSheetId: number;
  ready: boolean;
  ontologyBound: boolean;
  ontologyId?: string;
  ontologyName?: string;
  ontologyVersion?: number;
  entityTypeCount: number;
  relationshipTypeCount: number;
  metricCount: number;
  graphEntityCount: number;
  owlConsistent: boolean;
  owlInconsistencyCount: number;
  certifiedEntityCount: number;
  certifiedMetricCount: number;
  certificationRatio: number;
  blockers: string[];
  warnings: string[];
}

export interface OntologyAnswerabilityReport {
  factSheetId: number;
  question: string;
  ontologyBound: boolean;
  verdict: 'ANSWERABLE' | 'PARTIALLY_ANSWERABLE' | 'UNANSWERABLE';
  coverageScore: number;
  extractedConcepts: string[];
  matchedTerms: string[];
  matchedMetrics: string[];
  uncoveredConcepts: string[];
  recommendation: string;
}

export interface OntologyExportResult {
  ontologyId: string;
  version: number;
  format: string;
  contentType: string;
  content: string;
}

export interface OntologySqlValidationResult {
  valid: boolean;
  syntaxError: boolean;
  referencedTables: string[];
  referencedColumns: string[];
  issues: { code: string; severity: string; message: string; identifier?: string; suggestion?: string }[];
}

export interface GraphConformanceReport {
  factSheetId: number;
  ontologyBound: boolean;
  ontologyId?: string;
  ontologyVersion?: number;
  ontologyName?: string;
  entitiesChecked: number;
  unknownTypeCount: number;
  nonConformantCount: number;
  conformanceScore: number | null;
  violations: NodeViolation[];
  edgesChecked: number;
  nonConformantEdgeCount: number;
  edgeViolations: EdgeViolation[];
  message: string;
}

/**
 * Ontology binding + conformance for a fact sheet's graph (graph-as-asset Phase 6/8). Binding lives
 * on the fact sheet's NamedGraph; conformance validates the graph's ENTITY nodes (+ edges) against
 * the bound ontology. Ontology listing for the bind picker is reused from ProcessEngineService.
 */
@Injectable({ providedIn: 'root' })
export class GraphOntologyService extends BaseService {
  private readonly apiPath = '/process/ontology';
  private readonly CACHE_TTL_MS = 30_000;
  private readonly MAX_CACHED_SHEETS = 16;

  private readonly conformanceCache = new Map<number, { data: GraphConformanceReport; ts: number }>();
  private readonly owlCache = new Map<number, { data: OwlReasoningStatus; ts: number }>();

  constructor(private http: HttpClient) {
    super();
  }

  /** Clear cached conformance and OWL status for one fact sheet (or all when omitted). */
  invalidate(factSheetId?: number | null): void {
    if (factSheetId == null) {
      this.conformanceCache.clear();
      this.owlCache.clear();
    } else {
      this.conformanceCache.delete(factSheetId);
      this.owlCache.delete(factSheetId);
    }
  }

  /** Validate the fact sheet's graph against its bound ontology (cached for 30s unless force=true). */
  conformance(factSheetId: number, force = false): Observable<GraphConformanceReport> {
    if (!force) {
      const hit = this.conformanceCache.get(factSheetId);
      if (hit && Date.now() - hit.ts < this.CACHE_TTL_MS) {
        return of(hit.data);
      }
    }
    const params: { [k: string]: string | number | boolean } = { factSheetId };
    if (force) params['refresh'] = true;
    return this.http.get<GraphConformanceReport>(
      `${this.backendUrl}${this.apiPath}/conformance`, { params }).pipe(
      tap(data => {
        if (this.conformanceCache.size >= this.MAX_CACHED_SHEETS) {
          const oldest = this.conformanceCache.keys().next().value;
          if (oldest !== undefined) this.conformanceCache.delete(oldest);
        }
        this.conformanceCache.set(factSheetId, { data, ts: Date.now() });
      })
    );
  }

  /** Bind an ontology to the fact sheet's graph (omit version for the latest). */
  bind(factSheetId: number, ontologySchemaId: string, ontologyVersion?: number): Observable<any> {
    const params: { [k: string]: string | number } = { factSheetId, ontologySchemaId };
    if (ontologyVersion != null) {
      params['ontologyVersion'] = ontologyVersion;
    }
    return this.http.put<any>(`${this.backendUrl}${this.apiPath}/binding`, {}, { params }).pipe(
      tap(() => this.invalidate(factSheetId))
    );
  }

  /** Clear the fact sheet's explicit ontology binding. */
  unbind(factSheetId: number): Observable<void> {
    return this.http.delete<void>(`${this.backendUrl}${this.apiPath}/binding`, { params: { factSheetId } }).pipe(
      tap(() => this.invalidate(factSheetId))
    );
  }

  /** Load OWL reasoning status for the fact sheet (GET /api/graph-ontology/owl, cached 30s unless force=true). */
  owl(factSheetId: number, force = false): Observable<OwlReasoningStatus> {
    if (!force) {
      const hit = this.owlCache.get(factSheetId);
      if (hit && Date.now() - hit.ts < this.CACHE_TTL_MS) {
        return of(hit.data);
      }
    }
    const params: { [k: string]: string | number | boolean } = { factSheetId };
    if (force) params['refresh'] = true;
    return this.http.get<OwlReasoningStatus>(
      `${this.backendUrl}/graph-ontology/owl`, { params }).pipe(
      tap(data => {
        if (this.owlCache.size >= this.MAX_CACHED_SHEETS) {
          const oldest = this.owlCache.keys().next().value;
          if (oldest !== undefined) this.owlCache.delete(oldest);
        }
        this.owlCache.set(factSheetId, { data, ts: Date.now() });
      })
    );
  }

  /** Run the full schema pass: OWL, LLM schema update, then OWL again if changed. */
  classify(factSheetId: number): Observable<OwlClassificationResult> {
    return this.http.post<OwlClassificationResult>(
      `${this.backendUrl}/graph-ontology/classify`, {}, { params: { factSheetId } }).pipe(
      tap(() => this.invalidate(factSheetId))
    );
  }

  /** Run only OWL classification and persist inferred is-a / has-a closure results. */
  classifyOwlOnly(factSheetId: number): Observable<OwlClassificationResult> {
    return this.http.post<OwlClassificationResult>(
      `${this.backendUrl}/graph-ontology/owl/classify`, {}, { params: { factSheetId } }).pipe(
      tap(() => this.invalidate(factSheetId))
    );
  }

  /** Run only the post-OWL LLM schema/type induction pass. */
  induceTypes(factSheetId: number): Observable<OntologyTypeInductionResult> {
    return this.http.post<OntologyTypeInductionResult>(
      `${this.backendUrl}/graph-ontology/types/induce`, {}, { params: { factSheetId } }).pipe(
      tap(() => this.invalidate(factSheetId))
    );
  }

  /** Find entities that directly have or inherit a canonical type/alias/localized label. */
  entitiesByType(
    factSheetId: number,
    type: string,
    includeInherited = true,
    minConfidence = 0
  ): Observable<TypedEntityMatchResponse> {
    return this.http.get<TypedEntityMatchResponse>(
      `${this.backendUrl}/graph-ontology/types/entities`,
      { params: { factSheetId, type, includeInherited, minConfidence } });
  }

  /** Check overall ontology + graph readiness for a fact sheet. */
  readiness(factSheetId: number): Observable<OntologyReadinessReport> {
    return this.http.get<OntologyReadinessReport>(
      `${this.backendUrl}/graph-ontology/readiness`, { params: { factSheetId } });
  }

  /** Fast answerability pre-flight checking whether the ontology covers a question. */
  checkAnswerable(factSheetId: number, question: string): Observable<OntologyAnswerabilityReport> {
    return this.http.post<OntologyAnswerabilityReport>(
      `${this.backendUrl}/graph-ontology/answerable`, { factSheetId, question });
  }

  /** Certify or uncertify an ontology entity type, field, relationship, or metric. */
  certify(
    ontologyId: string,
    body: {
      targetKind: 'ENTITY_TYPE' | 'FIELD' | 'RELATIONSHIP' | 'METRIC';
      targetName: string;
      fieldName?: string;
      certified: boolean;
      certifiedBy?: string;
      note?: string;
    }
  ): Observable<OntologySchema> {
    return this.http.patch<OntologySchema>(
      `${this.backendUrl}${this.apiPath}/${encodeURIComponent(ontologyId)}/certify`, body);
  }

  /** Add a governed metric definition (validated against the ontology catalog). */
  addMetric(ontologyId: string, metric: MetricDefinition, validate = true): Observable<OntologySchema> {
    return this.http.post<OntologySchema>(
      `${this.backendUrl}${this.apiPath}/${encodeURIComponent(ontologyId)}/metrics`,
      metric, { params: { validate } });
  }

  /** Delete a governed metric definition. */
  deleteMetric(ontologyId: string, metricId: string): Observable<OntologySchema> {
    return this.http.delete<OntologySchema>(
      `${this.backendUrl}${this.apiPath}/${encodeURIComponent(ontologyId)}/metrics/${encodeURIComponent(metricId)}`);
  }

  /** Validate a SQL query against the ontology catalog and join uniqueness rules. */
  validateSql(ontologyId: string, sql: string): Observable<OntologySqlValidationResult> {
    return this.http.post<OntologySqlValidationResult>(
      `${this.backendUrl}${this.apiPath}/${encodeURIComponent(ontologyId)}/sql/validate`,
      { sql, requireSelectQuery: true });
  }

  /** Export an ontology in Apache Ossie YAML, Auto-Ontology YAML, OWL Turtle, or JSON. */
  exportOntology(ontologyId: string, format: string, version?: number): Observable<OntologyExportResult> {
    return this.http.post<OntologyExportResult>(
      `${this.backendUrl}${this.apiPath}/export`,
      { ontologyId, format, version });
  }

  /** Import an ontology from Ossie YAML, Auto-Ontology YAML, OWL Turtle, or JSON. */
  importOntology(body: {
    content: string;
    format?: string;
    targetOntologyId?: string;
    replace?: boolean;
    dryRun?: boolean;
    allowCertifiedOverwrite?: boolean;
  }): Observable<any> {
    return this.http.post<any>(`${this.backendUrl}${this.apiPath}/import`, body);
  }
}

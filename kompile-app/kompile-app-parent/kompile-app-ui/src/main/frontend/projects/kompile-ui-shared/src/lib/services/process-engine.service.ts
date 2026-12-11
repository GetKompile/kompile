/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import { Injectable } from '@angular/core';
import { HttpClient, HttpParams } from '@angular/common/http';
import { Observable } from 'rxjs';
import { BaseService } from './base.service';
import {
  ProcessReasoningTrace,
  ProcessSuggestionListResponse,
  ProcessSuggestionSummary
} from '../models/process-reasoning-models';

// ─── Interfaces ───────────────────────────────────────────────────────────────

export interface CertificationMetadata {
  certified?: boolean;
  nameCertified?: boolean;
  descriptionCertified?: boolean;
  generationStatus?: 'GENERATED' | 'FALLBACK' | 'MANUAL';
  certifiedBy?: string;
  certifiedAt?: string;
  ownerGroup?: string;
  note?: string;
}

export interface FieldProfile {
  distinctRatio?: number;
  nullRatio?: number;
  unique?: boolean;
  allNull?: boolean;
  sampleValues?: any[];
  detectedDateFormat?: string;
  pii?: boolean;
  piiCategory?: string;
  physicalColumnRef?: string;
}

export interface JoinEvidence {
  method?: string;
  sourceColumn?: string;
  targetColumn?: string;
  joinVerified?: boolean;
  containment?: number;
  vectorDistance?: number;
  useInJoinPaths?: boolean;
  junctionTable?: boolean;
  rationale?: string;
}

export interface MetricDefinition {
  id?: string;
  name: string;
  entityType?: string;
  description?: string;
  expression: string;
  dialect?: 'SQL' | 'CYPHER' | 'CEL';
  unit?: string;
  grain?: string;
  numerator?: string;
  denominator?: string;
  sourceBindings?: string[];
  source?: 'MANUAL' | 'TABLE' | 'HISTORY' | 'BRIDGE';
  certification?: CertificationMetadata;
}

export interface OntologySchema {
  id?: string;
  name: string;
  version?: number;
  templateId?: string;
  createdAt?: string;
  updatedAt?: string;
  updatedBy?: string;
  entityTypes?: EntityTypeDefinition[];
  relationshipTypes?: RelationshipTypeDefinition[];
  globalRules?: ValidationRule[];
  metrics?: MetricDefinition[];
  metadata?: Record<string, any>;
}

/** Verbatim citation of the source evidence that produced a derived ontology element. */
export interface ProvenanceCitation {
  /** Source type enum value as serialized by the backend (e.g. DOCUMENT, CONVERSATION). */
  sourceType?: string;
  /** Source identifier, e.g. "operations-procedure-v3.2.docx". */
  sourceId?: string;
  /** Location within the source, e.g. "§3.2", "cell D60". */
  location?: string;
  /** Verbatim quote or summary of the extracted claim. */
  extractedText?: string;
  /** Confidence [0..1] of the extraction. */
  confidence?: number;
  /** ISO-8601 timestamp when the claim was extracted. */
  extractedAt?: string;
  /** SHA-256 of the source document at extraction time. */
  contentHash?: string;
  /** Knowledge graph node ID of the source document. */
  graphNodeId?: string;
}

export interface EntityTypeDefinition {
  name: string;
  description?: string;
  /** Classification bucket: REFERENCE, TRANSACTIONAL, PATTERN, CONTROL, METRIC, ACTOR. */
  classification?: string;
  /** Parent type name (OWL subClassOf / is-a) — the broader type this one specialises. */
  parentType?: string;
  /** Derivation confidence [0..1] — backend serializes the primitive double. */
  confidence?: number;
  /** Which cross-customer template seeded this entity type. */
  templateSource?: string;
  templateVersion?: number;
  fields?: FieldDefinition[];
  rules?: ValidationRule[];
  provenance?: ProvenanceCitation[];
  certification?: CertificationMetadata;
  termFamily?: string;
  physicalTableRef?: string;
  junctionTable?: boolean;
}

export interface FieldDefinition {
  name: string;
  /** FieldType enum serialized as string (e.g. STRING, NUMBER, BOOLEAN, ENUM, ENUM_ARRAY, DATE). */
  type: string;
  required?: boolean;
  /** Marks the field as a primary-key component. */
  primaryKey?: boolean;
  /** Prevents the field value from being changed after creation. */
  immutable?: boolean;
  /** Maximum character length (STRING fields). */
  maxLength?: number;
  /** Validation regex pattern. */
  regex?: string;
  /** Foreign key reference, e.g. "CurrencyRegistry.code". */
  fkReference?: string;
  /** Allowed values for ENUM / ENUM_ARRAY fields. */
  enumValues?: string[];
  /** Minimum numeric value. */
  min?: number;
  /** Maximum numeric value. */
  max?: number;
  defaultValue?: string;
  description?: string;
  certification?: CertificationMetadata;
  profile?: FieldProfile;
}

export interface RelationshipTypeDefinition {
  /** Relationship label as serialized by the backend (e.g. "FEEDS_INTO"). */
  type?: string;
  /** Legacy alias for {@link type}; retained for backward compatibility. */
  name?: string;
  sourceEntityType: string;
  targetEntityType: string;
  cardinality?: string;
  /** owl:TransitiveProperty (has-a / part-of): A→B and B→C imply A→C. */
  transitive?: boolean;
  description?: string;
}

export interface ValidationRule {
  id?: string;
  name: string;
  description?: string;
  /** RuleType enum value as string (e.g. RANGE, FORMAT, REFERENTIAL, COMPLETENESS, BALANCE). */
  ruleType?: string;
  /** Executable expression compatible with CEL / SpEL. */
  expression?: string;
  /** RuleSeverity enum value as string: INFO, WARNING, ERROR, CRITICAL. */
  severity?: string;
  /** Action on violation: "escalate", "auto_correct", "halt", "log". */
  onViolation?: string;
  /** Role or person to escalate to when the rule fires. */
  escalateTo?: string;
  /** Runtime parameters such as thresholds, budgets, etc. */
  parameters?: Record<string, any>;
  provenance?: ProvenanceCitation[];
}

/** Request to derive an ontology from a fact sheet's crawl graph (LLM-prompt or wizard mode). */
export interface DeriveOntologyRequest {
  factSheetId: number;
  name?: string;
  guidance?: string;
  maxEntityTypes?: number;
  includeRelationships?: boolean;
  includeValidationRules?: boolean;
  focusClassifications?: string[];
  seedEntityTypes?: string[];
  maxConcepts?: number;
  /** Provider id to generate with: a CLI agent (e.g. "claude-cli"), a kompile-hosted model, or "default". */
  modelProvider?: string;
  /** Model id within the chosen provider (omit for the provider default). */
  modelName?: string;
}

/** Status of an asynchronous derivation job (live logs/transcript stream on taskId). */
export interface DerivationJob {
  jobId: string;
  taskId: string;
  status: 'RUNNING' | 'COMPLETED' | 'FAILED' | string;
  draft?: OntologySchema;
  error?: string;
}

/** A crawl-graph concept proposed as a seed entity type (wizard step 2). */
export interface OntologyCandidate {
  concept: string;
  mentions: number;
  suggestedEntityName: string;
  suggestedClassification: string;
}

/** An edge-type signal proposed as a seed relationship (wizard step 2). */
export interface RelationshipHint {
  type: string;
  count: number;
  example?: string;
}

/** Graph-grounded candidates returned by GET /ontology/derive/candidates. */
export interface OntologyCandidatesResponse {
  factSheetId: number;
  factSheetName: string;
  graphAvailable: boolean;
  entityCount: number;
  documentCount: number;
  distinctConcepts: number;
  totalNodes: number;
  totalEdges: number;
  candidateEntityTypes: OntologyCandidate[];
  relationshipHints: RelationshipHint[];
  classifications: string[];
}

export interface ProcessDefinition {
  id?: string;
  name: string;
  version?: number;
  ontologySchemaId?: string;
  ontologyVersion?: number;
  status?: string;
  approvedBy?: string;
  approvedAt?: string;
  phases?: ProcessPhase[];
  controls?: ControlDefinitionRef[];
  agentSpecs?: string[];
  metadata?: Record<string, any>;
  /** ID of the parent process if this is a sub-process. */
  parentProcessId?: string;
  /** IDs of child (sub) processes nested within this process. */
  childProcessIds?: string[];
}

export interface ProcessPhase {
  id: string;
  name: string;
  order: number;
  steps?: ProcessStep[];
}

export interface ProcessStep {
  id: string;
  name: string;
  description?: string;
  stepType: 'AUTO' | 'APPROVE' | 'HUMAN' | 'CONTROL_GATE' | 'TOOL_CALL' | 'HTTP_CALL' | 'SCRIPT' | 'EXCEL_COMPUTE' | 'PIPELINE' | 'CAMEL_ROUTE' | 'DROOLS_RULE' | 'DROOLS_INFERENCE' | 'DROOLS_DECISION_TABLE' | 'WORKFLOW' | 'FOL_RULE' | 'PSL_RULE' | 'TABULAR_RULE';
  inputKeys?: string[];
  outputKeys?: string[];
  agentSpecId?: string;
  approvalPolicy?: ApprovalPolicy;
  executionExpressions?: Record<string, string>;
  toolName?: string;
  toolArguments?: Record<string, string>;
  httpMethod?: string;
  httpUrl?: string;
  httpHeaders?: Record<string, string>;
  httpBody?: string;
  httpResponseKey?: string;
  scriptLanguage?: string;
  scriptBody?: string;
  scriptOutputKey?: string;
  excelGraphJson?: string;
  excelCellOverrides?: Record<string, any>;
  excelTargetLanguage?: string;
  excelOutputKey?: string;
  excelGeneratedCode?: string;
  pipelineDefinitionJson?: string;
  pipelineInputMapping?: Record<string, string>;
  pipelineOutputKey?: string;
  camelRouteId?: string;
  camelInlineScript?: string;
  camelOutputKey?: string;
  droolsRuleDrl?: string;
  droolsAgendaGroup?: string;
  droolsMaxFirings?: number;
  droolsDecisionTable?: string;
  droolsInputType?: 'CSV' | 'XLS' | 'XLSX';
  droolsWorksheetName?: string;
  droolsOutputKey?: string;
  droolsDecisionKey?: string;
  workflowEngineType?: 'xircuits' | 'n8n';
  workflowName?: string;
  workflowInlineContent?: string;
  workflowTimeoutSeconds?: number;
  workflowInputMapping?: Record<string, string>;
  workflowOutputKey?: string;
  controlIds?: string[];
  dependsOn?: string[];
  conditionExpression?: string;
  conditionLabel?: string;
  requiredRoles?: string[];
  requiredPermissions?: string[];
  graphNodeIds?: string[];
  confidence?: number;
  metadata?: Record<string, any>;
}

export interface ApprovalPolicy {
  approverPool?: string[];
  mode?: string;
  allowPartialApproval?: boolean;
  dollarThreshold?: number;
  maxAutoCorrections?: number;
}

export interface ControlDefinitionRef {
  controlId: string;
  triggerAfterStep: string;
}

export interface WorkflowRun {
  id?: string;
  processDefinitionId: string;
  processVersion?: number;
  status?: string;
  startedAt?: string;
  completedAt?: string;
  stepExecutions?: StepExecution[];
  pendingApprovals?: ApprovalRequest[];
  controlResults?: ControlAttestation[];
  runData?: Record<string, any>;
  graphNodeIds?: string[];
  metrics?: Record<string, any>;
}

export interface StepExecution {
  stepId: string;
  stepName?: string;
  status: string;
  startedAt?: string;
  completedAt?: string;
  executedBy?: string;
  inputs?: Record<string, any>;
  outputs?: Record<string, any>;
  inputHash?: string;
  outputHash?: string;
  evidenceReliedOn?: string[];
  graphNodeIds?: string[];
  error?: string;
}

export interface ControlDefinition {
  id?: string;
  name: string;
  description?: string;
  gateType?: 'HARD' | 'SOFT';
  expression?: string;
  triggerAfterStep?: string;
  inputKeys?: string[];
  regulatoryReference?: string;
  severity?: 'LOW' | 'MEDIUM' | 'HIGH' | 'CRITICAL';
}

export interface ApprovalRequest {
  id?: string;
  workflowRunId?: string;
  stepId?: string;
  stepName?: string;
  status?: string;
  createdAt?: string;
  slaDeadline?: string;
  assignedTo?: string;
  items?: any[];
  context?: Record<string, any>;
}

export interface ApprovalResponse {
  requestId: string;
  respondedBy: string;
  respondedAt?: string;
  action: 'APPROVE' | 'APPROVE_WITH_EDITS' | 'REJECT' | 'ESCALATE' | 'DELEGATE' | 'REQUEST_INFO';
  comment?: string;
  delegateTo?: string;
}

export interface ControlAttestation {
  id?: string;
  controlId: string;
  workflowRunId?: string;
  stepId?: string;
  evaluatedAt?: string;
  passed: boolean;
  expressionEvaluated?: string;
  inputValues?: Record<string, any>;
  inputHash?: string;
  outputHash?: string;
  evaluatedBy?: string;
  overrideReason?: string;
  overrideApprovedBy?: string;
}

export interface SpelResult {
  result: any;
  type: string;
  error: string | null;
}

export interface ExcelConversionResult {
  code: string;
  language: string;
  workbookName: string;
  inputCells: string[];
  outputCells: string[];
  formulaCount: number;
  dependencyCount: number;
}

export interface SubmissionManifest {
  id?: string;
  workflowRunId?: string;
  sourceRegion?: string;
  authoritativeFileId?: string;
  authoritativeFileName?: string;
  fileContentHash?: string;
  versionAssertedBy?: string;
}

// ─── Service ──────────────────────────────────────────────────────────────────

@Injectable({
  providedIn: 'root'
})
export class ProcessEngineService extends BaseService {

  private readonly baseUrl = `${this.backendUrl}/process`;

  constructor(private http: HttpClient) {
    super();
  }

  // ── Ontology ──────────────────────────────────────────────────────────────

  listOntologies(): Observable<OntologySchema[]> {
    return this.http.get<OntologySchema[]>(`${this.baseUrl}/ontology`);
  }

  createOntology(schema: OntologySchema): Observable<OntologySchema> {
    return this.http.post<OntologySchema>(`${this.baseUrl}/ontology`, schema);
  }

  getOntology(id: string, version: number = 1): Observable<OntologySchema> {
    const params = new HttpParams().set('version', version.toString());
    return this.http.get<OntologySchema>(`${this.baseUrl}/ontology/${id}`, { params });
  }

  updateOntology(id: string, schema: OntologySchema): Observable<OntologySchema> {
    return this.http.put<OntologySchema>(`${this.baseUrl}/ontology/${id}`, schema);
  }

  validateData(
    ontologyId: string,
    entityType: string,
    version: number,
    data: Record<string, any>
  ): Observable<ValidationRule[]> {
    return this.http.post<ValidationRule[]>(
      `${this.baseUrl}/ontology/${ontologyId}/validate`,
      { entityType, version, data }
    );
  }

  /** Derive an unsaved draft ontology from a fact sheet's crawl graph. */
  deriveOntology(request: DeriveOntologyRequest): Observable<OntologySchema> {
    return this.http.post<OntologySchema>(`${this.baseUrl}/ontology/derive`, request);
  }

  /** Graph-grounded entity-type / relationship candidates that seed the derivation wizard. */
  getDerivationCandidates(factSheetId: number, limit: number = 60): Observable<OntologyCandidatesResponse> {
    const params = new HttpParams()
      .set('factSheetId', factSheetId.toString())
      .set('limit', limit.toString());
    return this.http.get<OntologyCandidatesResponse>(`${this.baseUrl}/ontology/derive/candidates`, { params });
  }

  /** Start an async derivation that streams live logs + transcript; returns the job/task ids. */
  deriveOntologyAsync(request: DeriveOntologyRequest): Observable<DerivationJob> {
    return this.http.post<DerivationJob>(`${this.baseUrl}/ontology/derive/async`, request);
  }

  /** Poll an async derivation job; when COMPLETED the draft is populated. */
  getDerivationJob(jobId: string): Observable<DerivationJob> {
    return this.http.get<DerivationJob>(`${this.baseUrl}/ontology/derive/jobs/${jobId}`);
  }

  // ── Process Definitions ───────────────────────────────────────────────────

  listProcessDefinitions(): Observable<ProcessDefinition[]> {
    return this.http.get<ProcessDefinition[]>(`${this.baseUrl}/definition`);
  }

  createProcess(definition: ProcessDefinition): Observable<ProcessDefinition> {
    return this.http.post<ProcessDefinition>(`${this.baseUrl}/definition`, definition);
  }

  getProcess(id: string, version: number = 1): Observable<ProcessDefinition> {
    const params = new HttpParams().set('version', version.toString());
    return this.http.get<ProcessDefinition>(`${this.baseUrl}/definition/${id}`, { params });
  }

  approveProcess(id: string, approvedBy: string): Observable<ProcessDefinition> {
    return this.http.post<ProcessDefinition>(
      `${this.baseUrl}/definition/${id}/approve`,
      { approvedBy }
    );
  }

  // ── Workflow Runs ─────────────────────────────────────────────────────────

  startRun(processDefinitionId: string, initialData?: Record<string, any>): Observable<WorkflowRun> {
    return this.http.post<WorkflowRun>(`${this.baseUrl}/run`, {
      processDefinitionId,
      initialData: initialData ?? {}
    });
  }

  getRun(id: string): Observable<WorkflowRun> {
    return this.http.get<WorkflowRun>(`${this.baseUrl}/run/${id}`);
  }

  listActiveRuns(): Observable<WorkflowRun[]> {
    return this.http.get<WorkflowRun[]>(`${this.baseUrl}/run/active`);
  }

  listAllRuns(): Observable<WorkflowRun[]> {
    return this.http.get<WorkflowRun[]>(`${this.baseUrl}/run/all`);
  }

  cancelRun(runId: string): Observable<WorkflowRun> {
    return this.http.post<WorkflowRun>(`${this.baseUrl}/run/${runId}/cancel`, {});
  }

  completeHumanStep(
    runId: string,
    stepId: string,
    completedBy: string,
    outputs?: Record<string, any>
  ): Observable<WorkflowRun> {
    return this.http.post<WorkflowRun>(
      `${this.baseUrl}/run/${runId}/complete-step`,
      { stepId, completedBy, outputs: outputs ?? {} }
    );
  }

  resumeAfterApproval(runId: string, response: ApprovalResponse): Observable<WorkflowRun> {
    return this.http.post<WorkflowRun>(`${this.baseUrl}/run/${runId}/resume`, response);
  }

  // ── Approvals ─────────────────────────────────────────────────────────────

  getPendingApprovals(assignedTo?: string): Observable<ApprovalRequest[]> {
    let params = new HttpParams();
    if (assignedTo) {
      params = params.set('assignedTo', assignedTo);
    }
    return this.http.get<ApprovalRequest[]>(`${this.baseUrl}/approval/pending`, { params });
  }

  getApprovalRequest(id: string): Observable<ApprovalRequest> {
    return this.http.get<ApprovalRequest>(`${this.baseUrl}/approval/${id}`);
  }

  submitApproval(id: string, response: ApprovalResponse): Observable<WorkflowRun> {
    return this.http.post<WorkflowRun>(`${this.baseUrl}/approval/${id}/respond`, response);
  }

  // ── Controls ──────────────────────────────────────────────────────────────

  createControl(control: ControlDefinition): Observable<ControlDefinition> {
    return this.http.post<ControlDefinition>(`${this.baseUrl}/control`, control);
  }

  listControls(): Observable<ControlDefinition[]> {
    return this.http.get<ControlDefinition[]>(`${this.baseUrl}/control`);
  }

  getControl(id: string): Observable<ControlDefinition> {
    return this.http.get<ControlDefinition>(`${this.baseUrl}/control/${id}`);
  }

  evaluateControl(
    controlId: string,
    runId: string,
    data: Record<string, any>
  ): Observable<ControlAttestation> {
    return this.http.post<ControlAttestation>(
      `${this.baseUrl}/control/${controlId}/evaluate`,
      { runId, data }
    );
  }

  getControlResults(runId: string): Observable<ControlAttestation[]> {
    return this.http.get<ControlAttestation[]>(`${this.baseUrl}/control/results/${runId}`);
  }

  // ── SpEL Evaluation ───────────────────────────────────────────────────────

  evaluateSpelExpression(expression: string, context: Record<string, any>): Observable<SpelResult> {
    return this.http.post<SpelResult>(`${this.baseUrl}/spel/evaluate`, { expression, context });
  }

  // ── Excel Formula Conversion / Execution ──────────────────────────────────

  convertExcelFormulas(spreadsheetGraphJson: string, targetLanguage = 'javascript'): Observable<ExcelConversionResult> {
    return this.http.post<ExcelConversionResult>(`${this.baseUrl}/excel/convert`, {
      spreadsheetGraphJson, targetLanguage
    });
  }

  executeExcelFormulas(
    spreadsheetGraphJson: string,
    cellOverrides?: Record<string, any>,
    targetLanguage = 'javascript',
    generatedCode?: string
  ): Observable<Record<string, any>> {
    return this.http.post<Record<string, any>>(`${this.baseUrl}/excel/execute`, {
      spreadsheetGraphJson, cellOverrides, targetLanguage, generatedCode
    });
  }

  // ── Manifests ─────────────────────────────────────────────────────────────

  createManifest(manifest: SubmissionManifest): Observable<SubmissionManifest> {
    return this.http.post<SubmissionManifest>(`${this.baseUrl}/manifest`, manifest);
  }

  assertAuthoritativeVersion(
    manifestId: string,
    fileId: string,
    assertedBy: string
  ): Observable<SubmissionManifest> {
    return this.http.post<SubmissionManifest>(
      `${this.baseUrl}/manifest/${manifestId}/assert-version`,
      { fileId, assertedBy }
    );
  }

  // ── Process Discovery ─────────────────────────────────────────────────────

  discoverProcesses(graphNodeIds?: string[], options?: any): Observable<any> {
    return this.http.post<any>(`${this.backendUrl}/process/discovery/suggest`, { graphNodeIds, options });
  }

  /**
   * Run the LLM-free mining + entailment engine over every fact sheet that has a graph.
   * Suggestions land in the same store the legacy engine writes to, carrying ENTAILED /
   * FUSION / CONTRADICTION evidence and mined step dependencies.
   */
  mineAllProcesses(): Observable<any> {
    return this.http.post<any>(`${this.backendUrl}/process/mining/discover-all`, {});
  }

  /** Run graph event mining and reasoning for one fact sheet. */
  mineProcesses(factSheetId: number): Observable<ProcessSuggestionSummary | null> {
    return this.http.get<ProcessSuggestionSummary | null>(
      `${this.backendUrl}/process/mining/discover`, { params: { factSheetId } });
  }

  /** Mermaid sources of the mined process map: dfg (directly-follows) + tree (Inductive Miner blocks). */
  miningMermaid(factSheetId: number): Observable<{ dfg: string; tree: string }> {
    return this.http.get<{ dfg: string; tree: string }>(
      `${this.backendUrl}/process/mining/mermaid`, { params: { factSheetId: factSheetId } });
  }

  analyzeEmailFlows(graphNodeIds?: string[]): Observable<any> {
    return this.http.post<any>(`${this.backendUrl}/process/discovery/email-flows`, { graphNodeIds });
  }

  analyzeExcelFlows(graphNodeIds?: string[]): Observable<any> {
    return this.http.post<any>(`${this.backendUrl}/process/discovery/excel-flows`, { graphNodeIds });
  }

  acceptSuggestion(suggestion: any): Observable<any> {
    return this.http.post<any>(`${this.backendUrl}/process/discovery/accept`, suggestion);
  }

  analyzeDocumentFlows(graphNodeIds?: string[]): Observable<any> {
    return this.http.post<any>(`${this.backendUrl}/process/discovery/document-flows`, { graphNodeIds });
  }

  analyzeCrossDocumentFlows(graphNodeIds?: string[]): Observable<any> {
    return this.http.post<any>(`${this.backendUrl}/process/discovery/cross-document-flows`, { graphNodeIds });
  }

  // ── Process Suggestion Store ──────────────────────────────────────────────

  listStoredSuggestions(
    factSheetId?: number,
    pendingOnly: boolean = false
  ): Observable<ProcessSuggestionListResponse> {
    let params: any = {};
    if (factSheetId != null) params.factSheetId = factSheetId.toString();
    if (pendingOnly) params.pendingOnly = 'true';
    return this.http.get<ProcessSuggestionListResponse>(
      `${this.backendUrl}/process/discovery/suggestions`, { params });
  }

  getStoredSuggestion(id: string): Observable<any> {
    return this.http.get<any>(`${this.backendUrl}/process/discovery/suggestions/${id}`);
  }

  getStoredSuggestionTrace(id: string): Observable<ProcessReasoningTrace> {
    return this.http.get<ProcessReasoningTrace>(
      `${this.backendUrl}/process/discovery/suggestions/${id}/trace`);
  }

  acceptStoredSuggestion(id: string): Observable<any> {
    return this.http.post<any>(`${this.backendUrl}/process/discovery/suggestions/${id}/accept`, {});
  }

  deleteStoredSuggestion(id: string): Observable<any> {
    return this.http.delete<any>(`${this.backendUrl}/process/discovery/suggestions/${id}`);
  }

  // ── Integration Discovery ─────────────────────────────────────────────────

  listIntegrations(): Observable<any> {
    return this.http.get<any>(`${this.baseUrl}/integrations`);
  }

  listStepTypes(): Observable<Array<{ type: string; description: string }>> {
    return this.http.get<Array<{ type: string; description: string }>>(`${this.baseUrl}/step-types`);
  }

  // ── Run Inspection ────────────────────────────────────────────────────────

  getRunSteps(runId: string): Observable<any> {
    return this.http.get<any>(`${this.baseUrl}/run/${runId}/steps`);
  }

  getRunContext(runId: string): Observable<any> {
    return this.http.get<any>(`${this.baseUrl}/run/${runId}/context`);
  }

  getStepResult(runId: string, stepId: string): Observable<any> {
    return this.http.get<any>(`${this.baseUrl}/run/${runId}/step/${stepId}`);
  }

  updateRunData(runId: string, data: Record<string, any>): Observable<any> {
    return this.http.put<any>(`${this.baseUrl}/run/${runId}/data`, data);
  }

  // ── Email Value Extraction ────────────────────────────────────────────────

  extractEmailValues(emailBody: string, subject?: string, messageId?: string): Observable<any> {
    return this.http.post<any>(`${this.backendUrl}/email/extract-values/extract`, {
      body: emailBody, subject, messageId
    });
  }

  mapEmailValuesToCells(emailBody: string, spreadsheetGraphJson: string): Observable<any> {
    return this.http.post<any>(`${this.backendUrl}/email/extract-values/map-to-cells`, {
      body: emailBody, spreadsheetGraphJson
    });
  }
}

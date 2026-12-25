/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
import { HttpClient, HttpParams } from '@angular/common/http';
import { Injectable } from '@angular/core';
import { Observable } from 'rxjs';

export interface ManagedProcessEntry {
  id: string;
  sessionId: string;
  parentSessionId?: string;
  agentName?: string;
  roleName?: string;
  kind: 'command' | 'subagent' | 'judge' | 'enforcer' | string;
  resourceClass?: string;
  lanes?: string[];
  command: string;
  description: string;
  pid: number;
  alive: boolean;
  state: 'RUNNING' | 'COMPLETED' | 'FAILED' | 'KILLED' | 'LOST' | string;
  startedAt?: string | null;
  endedAt?: string | null;
  durationMs?: number | null;
  exitCode?: number | null;
  lastHeartbeat?: string | null;
  outputFile?: string;
  monitored?: boolean;
  monitorMessage?: string;
  details?: Record<string, string>;
}

export interface CoordinatedAgentEntry {
  sessionId: string;
  agentName?: string;
  roleName?: string;
  agentType?: string;
  parentSessionId?: string;
  depth: number;
  task?: string;
  workDir?: string;
  pid: number;
  alive: boolean;
  wakeBridge?: boolean;
  startedAt?: string | null;
  lastHeartbeat?: string | null;
}

export interface RegisteredInstanceEntry {
  name: string;
  type: string;
  port: number;
  pid: number;
  alive: boolean;
  projectDir?: string;
  url?: string;
  startedAt?: string | null;
}

export interface ProcessSummaryCounts {
  totalProcesses: number;
  runningProcesses: number;
  completedProcesses: number;
  failedProcesses: number;
  killedProcesses: number;
  activeSubagents: number;
  activeAgents: number;
  monitoredCount: number;
  registeredInstances: number;
}

export interface ProcessesListResponse {
  ok: boolean;
  workingDirectory?: string;
  summary: ProcessSummaryCounts;
  processes: ManagedProcessEntry[];
  agents: CoordinatedAgentEntry[];
  instances: RegisteredInstanceEntry[];
  error?: string;
}

export interface ProcessOutputResponse {
  ok: boolean;
  processId: string;
  sessionId?: string;
  state?: string;
  pid?: number;
  alive?: boolean;
  exitCode?: number | null;
  outputFile?: string;
  fileBytes?: number;
  tailLines?: number;
  output: string;
  error?: string;
}

export interface ProcessLogEntry {
  logId: string;
  peer?: string;
  hostname?: string;
  remoteLogId?: string;
  scope: 'project-process' | 'global-process' | 'runtime' | 'subprocess' | 'lsp' | string;
  sessionId?: string;
  processId?: string;
  fileName: string;
  sizeBytes: number;
  modifiedAt?: string;
  state?: string;
  pid?: number;
  exitCode?: number | null;
  description?: string;
  command?: string;
}

export interface ProcessLogsListResponse {
  ok: boolean;
  peer?: string;
  peers?: string[];
  peerErrors?: Record<string, string>;
  workingDirectory?: string;
  scope: string;
  query?: string;
  totalCount: number;
  offset: number;
  limit: number;
  count: number;
  hasMore: boolean;
  scopes?: string[];
  logs: ProcessLogEntry[];
  error?: string;
}

export interface ProcessLogReadResponse {
  ok: boolean;
  logId: string;
  peer?: string;
  hostname?: string;
  remoteLogId?: string;
  scope?: string;
  sessionId?: string;
  processId?: string;
  fileName?: string;
  path?: string;
  mode: 'tail' | 'read' | 'search' | 'grep' | string;
  fileBytes: number;
  totalLines: number;
  returnedLines: number;
  startLine: number;
  endLine: number;
  offset?: number;
  limit?: number;
  tailLines?: number;
  totalMatches?: number;
  shownMatches?: number;
  contextLines?: number;
  caseInsensitive?: boolean;
  hasMore: boolean;
  truncated: boolean;
  state?: string;
  pid?: number;
  exitCode?: number | null;
  description?: string;
  command?: string;
  output: string;
  error?: string;
}

export interface KillProcessResponse {
  ok: boolean;
  processId: string;
  sessionId?: string;
  pid?: number;
  killed: boolean;
  previousState?: string;
  state?: string;
  message?: string;
  error?: string;
}

export interface CleanupResponse {
  ok: boolean;
  evictedEntries: number;
  evictedInstances: number;
  message?: string;
  error?: string;
}

export interface ProcessLimitsConfigDto {
  ok?: boolean;
  path?: string;
  enabled: boolean;
  maxRuntimeMinutes: number;
  testTimeoutMinutes: number;
  idleTimeoutMinutes: number | null;
  maxConcurrent: number;
  testPatterns: string[];
  excludePatterns: string[];
  message?: string;
  error?: string;
}

export interface SubagentTypeEntry {
  name: string;
  displayName?: string;
  description?: string;
  custom: boolean;
  canSpawnSubagents?: boolean;
  modelHint?: string;
  provider?: string;
  model?: string;
  thinking?: string;
  roleName?: string;
  tokenBudget?: number | null;
  costBudgetUsd?: number | null;
}

export interface DurableSubagentRow {
  sessionId: string;
  name?: string;
  agentType?: string;
  parentSession?: string;
  model?: string;
  lastActivity?: string;
  lastModified?: number;
  locked: boolean;
}

export interface SubagentBreakdownSummary {
  id: string;
  label?: string;
  route?: string;
  model?: string;
  parentSessionId?: string;
  requestCount: number;
  eventCount: number;
  inputTokens: number;
  outputTokens: number;
  billedTokens: number;
  costUsd: number | null;
  stopReason?: string | null;
}

export interface SubagentHarnessPolicyDto {
  defaultTokenBudget: number;
  defaultContextCeilingTok: number;
  defaultWallClockMinutes: number;
  workerAutoResume: boolean;
  workerResumeGraceSeconds: number;
  defaultSessionTokenBudget: number;
}

export interface SubagentPolicyConfigDto {
  menu?: string;
  maxConcurrent: number;
  bannedModels: string[];
  failover?: { enabled: boolean; rungs: unknown[] };
  harness?: SubagentHarnessPolicyDto;
  routes?: unknown;
  routesError?: string;
  error?: string;
}

export interface SubagentsOverviewResponse {
  ok: boolean;
  workingDirectory?: string;
  types: SubagentTypeEntry[];
  activeProcesses: ManagedProcessEntry[];
  activeAgents: CoordinatedAgentEntry[];
  saved: DurableSubagentRow[];
  breakdowns: SubagentBreakdownSummary[];
  config?: SubagentPolicyConfigDto;
  error?: string;
}

export interface DurableSubagentDetailResponse {
  ok: boolean;
  sessionId: string;
  name?: string;
  agentType?: string;
  parentSession?: string;
  model?: string;
  lastActivity?: string;
  lastModified?: number;
  locked: boolean;
  history: { role: string; content: string }[];
  breakdown?: string | null;
  error?: string;
}

export interface SubagentBreakdownReportResponse {
  ok: boolean;
  id: string;
  report: string;
  error?: string;
}

export interface SubagentConfigSaveResponse {
  ok: boolean;
  message?: string;
  error?: string;
  config?: SubagentPolicyConfigDto;
}

export interface CommandEnforcerConfigDto {
  menu?: 'process-enforcer' | 'build-enforcer' | string;
  enabled: boolean;
  bannedPatterns: string[];
  path?: string;
  builtInBuildTools?: string[];
  error?: string;
}

export interface CommandEnforcersResponse {
  ok: boolean;
  processEnforcer?: CommandEnforcerConfigDto;
  buildEnforcer?: CommandEnforcerConfigDto;
  error?: string;
}

export interface CommandEnforcerSaveResponse {
  ok: boolean;
  message?: string;
  error?: string;
  config?: CommandEnforcerConfigDto;
}

@Injectable({ providedIn: 'root' })
export class HarnessProcessesService {
  private readonly baseUrl = '/api/agents/chat/processes';

  constructor(private readonly http: HttpClient) {}

  listProcesses(options?: { workingDirectory?: string; state?: string; kind?: string }): Observable<ProcessesListResponse> {
    let params = new HttpParams();
    if (options?.workingDirectory) params = params.set('workingDirectory', options.workingDirectory);
    if (options?.state) params = params.set('state', options.state);
    if (options?.kind) params = params.set('kind', options.kind);
    return this.http.get<ProcessesListResponse>(this.baseUrl, { params });
  }

  getProcessOutput(id: string, options?: { sessionId?: string; workingDirectory?: string; tail?: number }): Observable<ProcessOutputResponse> {
    let params = new HttpParams();
    if (options?.sessionId) params = params.set('sessionId', options.sessionId);
    if (options?.workingDirectory) params = params.set('workingDirectory', options.workingDirectory);
    if (options?.tail != null) params = params.set('tail', String(options.tail));
    return this.http.get<ProcessOutputResponse>(`${this.baseUrl}/${encodeURIComponent(id)}/output`, { params });
  }

  killProcess(id: string, body?: { sessionId?: string; workingDirectory?: string; force?: boolean }): Observable<KillProcessResponse> {
    return this.http.post<KillProcessResponse>(`${this.baseUrl}/${encodeURIComponent(id)}/kill`, body || {});
  }

  cleanup(workingDirectory?: string): Observable<CleanupResponse> {
    return this.http.post<CleanupResponse>(`${this.baseUrl}/cleanup`, workingDirectory ? { workingDirectory } : {});
  }

  getProcessConfig(): Observable<ProcessLimitsConfigDto> {
    return this.http.get<ProcessLimitsConfigDto>(`${this.baseUrl}/config`);
  }

  saveProcessConfig(draft: Partial<ProcessLimitsConfigDto>): Observable<ProcessLimitsConfigDto> {
    return this.http.put<ProcessLimitsConfigDto>(`${this.baseUrl}/config`, draft);
  }

  getSubagents(workingDirectory?: string): Observable<SubagentsOverviewResponse> {
    let params = new HttpParams();
    if (workingDirectory) params = params.set('workingDirectory', workingDirectory);
    return this.http.get<SubagentsOverviewResponse>(`${this.baseUrl}/subagents`, { params });
  }

  showDurableSubagent(sessionId: string, workingDirectory?: string): Observable<DurableSubagentDetailResponse> {
    let params = new HttpParams();
    if (workingDirectory) params = params.set('workingDirectory', workingDirectory);
    return this.http.get<DurableSubagentDetailResponse>(`${this.baseUrl}/subagents/${encodeURIComponent(sessionId)}`, { params });
  }

  getSubagentBreakdown(id: string, workingDirectory?: string): Observable<SubagentBreakdownReportResponse> {
    let params = new HttpParams();
    if (workingDirectory) params = params.set('workingDirectory', workingDirectory);
    return this.http.get<SubagentBreakdownReportResponse>(`${this.baseUrl}/subagents/${encodeURIComponent(id)}/breakdown`, { params });
  }

  saveSubagentConfig(draft: Record<string, unknown>): Observable<SubagentConfigSaveResponse> {
    return this.http.put<SubagentConfigSaveResponse>(`${this.baseUrl}/subagents/config`, draft);
  }

  getEnforcers(): Observable<CommandEnforcersResponse> {
    return this.http.get<CommandEnforcersResponse>(`${this.baseUrl}/enforcers`);
  }

  saveProcessEnforcer(draft: { enabled: boolean; bannedPatterns: string[] }): Observable<CommandEnforcerSaveResponse> {
    return this.http.put<CommandEnforcerSaveResponse>(`${this.baseUrl}/enforcers/process`, draft);
  }

  saveBuildEnforcer(draft: { enabled: boolean; bannedPatterns: string[] }): Observable<CommandEnforcerSaveResponse> {
    return this.http.put<CommandEnforcerSaveResponse>(`${this.baseUrl}/enforcers/build`, draft);
  }

  listLogs(options?: {
    workingDirectory?: string;
    scope?: string;
    peer?: string;
    query?: string;
    offset?: number;
    limit?: number;
  }): Observable<ProcessLogsListResponse> {
    let params = new HttpParams();
    if (options?.workingDirectory) params = params.set('workingDirectory', options.workingDirectory);
    if (options?.scope) params = params.set('scope', options.scope);
    if (options?.peer && options.peer.trim()) params = params.set('peer', options.peer.trim());
    if (options?.query && options.query.trim()) params = params.set('query', options.query.trim());
    if (options?.offset != null) params = params.set('offset', String(Math.max(0, options.offset)));
    if (options?.limit != null) params = params.set('limit', String(options.limit));
    return this.http.get<ProcessLogsListResponse>(`${this.baseUrl}/logs`, { params });
  }

  readLog(options: {
    logId: string;
    mode: 'tail' | 'read' | 'search' | 'grep';
    peer?: string;
    offset?: number;
    limit?: number;
    tail?: number;
    query?: string;
    pattern?: string;
    caseInsensitive?: boolean;
    context?: number;
    maxMatches?: number;
    workingDirectory?: string;
  }): Observable<ProcessLogReadResponse> {
    let params = new HttpParams()
      .set('logId', options.logId)
      .set('mode', options.mode);
    if (options.peer && options.peer.trim()) params = params.set('peer', options.peer.trim());
    if (options.offset != null) params = params.set('offset', String(Math.max(1, options.offset)));
    if (options.limit != null) params = params.set('limit', String(options.limit));
    if (options.tail != null) params = params.set('tail', String(options.tail));
    if (options.query) params = params.set('query', options.query);
    if (options.pattern) params = params.set('pattern', options.pattern);
    if (options.caseInsensitive != null) params = params.set('caseInsensitive', String(options.caseInsensitive));
    if (options.context != null) params = params.set('context', String(Math.max(0, options.context)));
    if (options.maxMatches != null) params = params.set('maxMatches', String(options.maxMatches));
    if (options.workingDirectory) params = params.set('workingDirectory', options.workingDirectory);
    return this.http.get<ProcessLogReadResponse>(`${this.baseUrl}/logs/read`, { params });
  }
}

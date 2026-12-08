/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

import { Injectable } from '@angular/core';
import { HttpClient } from '@angular/common/http';
import { Observable, BehaviorSubject, interval, switchMap, takeUntil, Subject } from 'rxjs';
import { tap, catchError, map } from 'rxjs/operators';
import { BaseService } from './base.service';
import {
  AgentProvider,
  ApiAgentConfigRequest,
  ProcessStatus,
  AgentDiagnosticSummary,
  AgentFullDiagnosticReport,
  AgentAvailabilityResponse,
  AgentCountSummary,
  ActiveProcessResponse,
  AgentSelectionInfo,
  toAgentSelectionInfo,
  KompileLocalModelStatus
} from '../models/api-models';

/**
 * Model configuration info for an agent.
 */
export interface AgentModelInfo {
  agentName: string;
  displayName: string;
  available: boolean;
  currentModel: string | null;
  availableModels: string[];
  modelSource?: string;
}

export interface ChatHarnessPersona {
  name: string;
  displayName: string;
  description: string;
  selectorType: 'agent' | 'role';
  selectorValue: string;
  defaultPersona: boolean;
  custom: boolean;
  available: boolean;
}

export interface UsageRegressionAlarm {
  id: string;
  severity: 'CRITICAL' | 'WARNING' | 'INFO';
  kind: 'QUOTA_BURN_REGRESSION' | 'CROSS_WINDOW_DIVERGENCE' | 'CACHE_HIT_DROP' | 'PER_REQUEST_SPIKE' | 'WEEKLY_VOLUME_SURGE' | string;
  provider: string;
  account?: string;
  accountLabel?: string;
  model?: string;
  window?: string;
  baselineValue: number;
  currentValue: number;
  ratio: number;
  unit: string;
  summary: string;
  detail?: string;
}

export interface ChatHarnessCapabilities {
  engine: string;
  available: boolean;
  status: string;
  provider: string;
  model: string;
  chatMode: string;
  contextWindow: number;
  maxOutputTokens: number;
  inputBudgetTokens: number;
  compactTriggerRatio: number;
  memoryEnabled: boolean;
  ragEnabled: boolean;
  workflowEnabled: boolean;
  attachmentsSupported: boolean;
  personas: ChatHarnessPersona[];
  /** The CLI's ChatCommandCatalog: every builtin, its web support and the terminal's menu description. */
  commands?: HarnessCatalogCommand[];
  /** Cached week-over-week provider quota and token-usage regression alarms. */
  usageAlarms?: UsageRegressionAlarm[];
}

export interface HarnessSlashSubcommand {
  name: string;
  description: string;
}

export interface HarnessCatalogCommand {
  name: string;
  kind?: string;
  webSupport: string;
  description?: string;
  live?: boolean;
  subcommands?: HarnessSlashSubcommand[];
}

export interface HarnessSlashCommand {
  command: string;
  description: string;
  /** Answered by the running harness mid-run (process/job controls); others wait for the run to end. */
  live?: boolean;
  /** Authoritative CLI subcommands from ChatCompleter.SUB_ARGS when the command accepts subcommands. */
  subcommands?: HarnessSlashSubcommand[];
}

/**
 * Service for managing local AI agents (Claude Code, Codex, Gemini CLI).
 *
 * Provides functionality for:
 * - Listing and checking agent availability
 * - Monitoring process execution
 * - Managing agent selection
 */
@Injectable({
  providedIn: 'root'
})
export class AgentService extends BaseService {

  private readonly agentsUrl: string;

  // State management
  private agentsSubject = new BehaviorSubject<AgentProvider[]>([]);
  private selectedAgentSubject = new BehaviorSubject<AgentProvider | null>(null);
  private diagnosticSummarySubject = new BehaviorSubject<AgentDiagnosticSummary | null>(null);
  private loadingSubject = new BehaviorSubject<boolean>(false);
  private errorSubject = new BehaviorSubject<string | null>(null);
  private harnessCommandsSubject = new BehaviorSubject<HarnessSlashCommand[]>([]);
  private usageAlarmsSubject = new BehaviorSubject<UsageRegressionAlarm[]>([]);

  // Polling control
  private pollingStop$ = new Subject<void>();
  private isPolling = false;

  // Public observables
  agents$ = this.agentsSubject.asObservable();
  selectedAgent$ = this.selectedAgentSubject.asObservable();
  diagnosticSummary$ = this.diagnosticSummarySubject.asObservable();
  loading$ = this.loadingSubject.asObservable();
  error$ = this.errorSubject.asObservable();
  usageAlarms$ = this.usageAlarmsSubject.asObservable();

  /** The harness's web slash commands from the last capabilities read; empty until one arrives. */
  get harnessCommands(): HarnessSlashCommand[] {
    return this.harnessCommandsSubject.value;
  }

  /** Week-over-week provider usage/quota regression alarms from the last capabilities read. */
  get usageAlarms(): UsageRegressionAlarm[] {
    return this.usageAlarmsSubject.value;
  }

  constructor(private http: HttpClient) {
    super();
    this.agentsUrl = `${this.backendUrl}/agents`;
  }

  // ═══════════════════════════════════════════════════════════════════════════════
  // AGENT LISTING & SELECTION
  // ═══════════════════════════════════════════════════════════════════════════════

  /**
   * Get all registered agents.
   */
  getAllAgents(): Observable<AgentProvider[]> {
    this.loadingSubject.next(true);
    return this.http.get<AgentProvider[]>(this.agentsUrl).pipe(
      tap(agents => {
        this.agentsSubject.next(agents);
        this.loadingSubject.next(false);
        this.errorSubject.next(null);

        // Auto-select default agent if none selected
        if (!this.selectedAgentSubject.value) {
          const defaultAgent = agents.find(a => a.isDefault && a.available)
            || agents.find(a => a.available);
          if (defaultAgent) {
            this.selectedAgentSubject.next(defaultAgent);
          }
        }
      }),
      catchError(err => {
        this.loadingSubject.next(false);
        this.errorSubject.next(err.message || 'Failed to load agents');
        throw err;
      })
    );
  }

  /**
   * Load the authoritative kompile-cli-main personas/roles used by the Chat SPA.
   * Provider/model configuration stays inside the CLI harness rather than becoming
   * a second web-owned agent registry.
   */
  getChatHarnessAgents(refresh: boolean = false,
                       workingDirectory?: string, sessionId?: string): Observable<AgentProvider[]> {
    this.loadingSubject.next(true);
    this.errorSubject.next(null);
    const params: { [key: string]: string } = { refresh: String(refresh) };
    if (workingDirectory) params['workingDirectory'] = workingDirectory;
    if (sessionId) params['sessionId'] = sessionId;
    return this.http.get<ChatHarnessCapabilities>(
      `${this.backendUrl}/agents/chat/capabilities`, { params }).pipe(
      tap(capabilities => {
        if (!capabilities.available) {
          throw new Error(capabilities.status || 'Kompile chat harness is unavailable');
        }
        // The slash menu offers what web input answers: supported commands and the live-run controls.
        this.harnessCommandsSubject.next((capabilities.commands || []).filter(item =>
          typeof item?.name === 'string' && /^\/[a-z][a-z-]*$/.test(item.name)
          && (item.webSupport === 'SUPPORTED' || item.live === true))
          .map(item => {
            const subcommands = Array.isArray(item.subcommands)
              ? item.subcommands
                  .filter(sub => typeof sub?.name === 'string' && sub.name.trim().length > 0)
                  .map(sub => ({
                    name: sub.name.trim(),
                    description: typeof sub.description === 'string' ? sub.description : ''
                  }))
              : [];
            return {
              command: item.name,
              description: typeof item.description === 'string' ? item.description : '',
              live: item.live === true,
              ...(subcommands.length ? { subcommands } : {})
            };
          }));
        const alarms = Array.isArray(capabilities.usageAlarms)
          ? capabilities.usageAlarms.filter((item): item is UsageRegressionAlarm =>
              !!item && typeof item.id === 'string' && item.id.trim().length > 0
              && typeof item.summary === 'string' && item.summary.trim().length > 0)
          : [];
        this.usageAlarmsSubject.next(alarms);
      }),
      map(capabilities => (capabilities.personas || []).map(persona => ({
        name: persona.name,
        displayName: persona.displayName,
        command: 'kompile chat',
        skipPermissionsFlag: '--dangerously-skip-permissions',
        skipPermissions: false,
        args: [],
        environment: {},
        available: capabilities.available && persona.available,
        isDefault: persona.defaultPersona,
        description: persona.description,
        agentType: 'HARNESS' as const,
        modelName: capabilities.model,
        maxTokens: capabilities.maxOutputTokens,
        supportsVision: capabilities.attachmentsSupported
      }))),
      tap(agents => {
        this.agentsSubject.next(agents);
        this.loadingSubject.next(false);
        this.errorSubject.next(null);
        const current = this.selectedAgentSubject.value;
        const selected = current
          ? agents.find(agent => agent.name === current.name && agent.available)
          : undefined;
        this.selectedAgentSubject.next(selected
          || agents.find(agent => agent.isDefault && agent.available)
          || agents.find(agent => agent.available)
          || null);
      }),
      catchError(err => {
        this.loadingSubject.next(false);
        const message = [err.error?.message, err.error?.detail, err.error, err.message]
          .find(value => typeof value === 'string' && value.trim())
          || 'Failed to load Kompile chat harness';
        this.agentsSubject.next([]);
        this.selectedAgentSubject.next(null);
        this.errorSubject.next(message);
        // Give subscribers the backend reason, not Angular's generic HTTP failure text.
        throw Object.assign(new Error(message), { status: err.status, cause: err });
      })
    );
  }

  refreshChatHarnessAgents(workingDirectory?: string, sessionId?: string): Observable<AgentProvider[]> {
    return this.getChatHarnessAgents(true, workingDirectory, sessionId);
  }

  /**
   * Get only available agents.
   */
  getAvailableAgents(): Observable<AgentProvider[]> {
    return this.http.get<AgentProvider[]>(`${this.agentsUrl}/available`);
  }

  /**
   * Get the default agent.
   */
  getDefaultAgent(): Observable<AgentProvider> {
    return this.http.get<AgentProvider>(`${this.agentsUrl}/default`);
  }

  /**
   * Get a specific agent by name.
   */
  getAgent(name: string): Observable<AgentProvider> {
    return this.http.get<AgentProvider>(`${this.agentsUrl}/${name}`);
  }

  /**
   * Set the currently selected agent.
   */
  selectAgent(agent: AgentProvider | null): void {
    this.selectedAgentSubject.next(agent);
  }

  /**
   * Get the currently selected agent.
   */
  getSelectedAgent(): AgentProvider | null {
    return this.selectedAgentSubject.value;
  }

  /**
   * Get agents formatted for UI selection.
   */
  getAgentSelectionList(): Observable<AgentSelectionInfo[]> {
    return this.agents$.pipe(
      map(agents => agents.map(toAgentSelectionInfo))
    );
  }

  // ═══════════════════════════════════════════════════════════════════════════════
  // AVAILABILITY CHECKS
  // ═══════════════════════════════════════════════════════════════════════════════

  /**
   * Check availability of a specific agent.
   */
  checkAgentAvailability(agentName: string): Observable<AgentAvailabilityResponse> {
    return this.http.post<AgentAvailabilityResponse>(
      `${this.agentsUrl}/${agentName}/check`, {}
    );
  }

  /**
   * Refresh availability status for all agents.
   */
  refreshAllAgents(): Observable<AgentProvider[]> {
    this.loadingSubject.next(true);
    return this.http.post<AgentProvider[]>(`${this.agentsUrl}/refresh`, {}).pipe(
      tap(agents => {
        this.agentsSubject.next(agents);
        this.loadingSubject.next(false);
        this.errorSubject.next(null);
      }),
      catchError(err => {
        this.loadingSubject.next(false);
        this.errorSubject.next(err.message || 'Failed to refresh agents');
        throw err;
      })
    );
  }

  /**
   * Get agent count summary.
   */
  getAgentCounts(): Observable<AgentCountSummary> {
    return this.http.get<AgentCountSummary>(`${this.agentsUrl}/count`);
  }

  // ═══════════════════════════════════════════════════════════════════════════════
  // DIAGNOSTICS
  // ═══════════════════════════════════════════════════════════════════════════════

  /**
   * Get diagnostic summary for quick status check.
   */
  getDiagnosticSummary(): Observable<AgentDiagnosticSummary> {
    return this.http.get<AgentDiagnosticSummary>(`${this.agentsUrl}/diagnostics/summary`).pipe(
      tap(summary => this.diagnosticSummarySubject.next(summary))
    );
  }

  /**
   * Get full diagnostic report including process history.
   */
  getFullDiagnosticReport(): Observable<AgentFullDiagnosticReport> {
    return this.http.get<AgentFullDiagnosticReport>(`${this.agentsUrl}/diagnostics/report`);
  }

  /**
   * Get current active process (if any).
   */
  getCurrentProcess(): Observable<ProcessStatus | null> {
    return this.http.get<ProcessStatus>(`${this.agentsUrl}/diagnostics/current`).pipe(
      catchError(() => {
        // 204 No Content returns null
        return [null];
      })
    );
  }

  /**
   * Get specific process by ID.
   */
  getProcess(processId: string): Observable<ProcessStatus> {
    return this.http.get<ProcessStatus>(`${this.agentsUrl}/diagnostics/process/${processId}`);
  }

  /**
   * Get process history.
   */
  getProcessHistory(): Observable<ProcessStatus[]> {
    return this.http.get<ProcessStatus[]>(`${this.agentsUrl}/diagnostics/history`);
  }

  /**
   * Clear process history.
   */
  clearProcessHistory(): Observable<void> {
    return this.http.delete<void>(`${this.agentsUrl}/diagnostics/history`);
  }

  /**
   * Check if there's an active process.
   */
  hasActiveProcess(): Observable<ActiveProcessResponse> {
    return this.http.get<ActiveProcessResponse>(`${this.agentsUrl}/diagnostics/active`);
  }

  // ═══════════════════════════════════════════════════════════════════════════════
  // POLLING
  // ═══════════════════════════════════════════════════════════════════════════════

  /**
   * Start polling diagnostic summary at specified interval.
   */
  startDiagnosticPolling(intervalMs: number = 2000): void {
    if (this.isPolling) {
      return;
    }

    this.isPolling = true;
    interval(intervalMs).pipe(
      takeUntil(this.pollingStop$),
      switchMap(() => this.getDiagnosticSummary())
    ).subscribe({
      error: (err) => {
        console.error('Diagnostic polling error:', err);
      }
    });
  }

  /**
   * Stop diagnostic polling.
   */
  stopDiagnosticPolling(): void {
    if (this.isPolling) {
      this.pollingStop$.next();
      this.isPolling = false;
    }
  }

  // ═══════════════════════════════════════════════════════════════════════════════
  // UTILITY METHODS
  // ═══════════════════════════════════════════════════════════════════════════════

  /**
   * Get agents from cache (synchronous).
   */
  getCachedAgents(): AgentProvider[] {
    return this.agentsSubject.value;
  }

  /**
   * Check if any agents are available.
   */
  hasAvailableAgents(): boolean {
    return this.agentsSubject.value.some(a => a.available);
  }

  /**
   * Get the first available agent.
   */
  getFirstAvailableAgent(): AgentProvider | undefined {
    return this.agentsSubject.value.find(a => a.available);
  }

  /**
   * Clear any error state.
   */
  clearError(): void {
    this.errorSubject.next(null);
  }

  // ═══════════════════════════════════════════════════════════════════════════════
  // API AGENT CONFIGURATION
  // ═══════════════════════════════════════════════════════════════════════════════

  /**
   * List configured API agents.
   */
  getApiAgentConfigs(): Observable<AgentProvider[]> {
    return this.http.get<AgentProvider[]>(`${this.agentsUrl}/api-config`);
  }

  /**
   * Add a new API agent endpoint.
   */
  addApiAgentConfig(config: ApiAgentConfigRequest): Observable<any> {
    return this.http.post(`${this.agentsUrl}/api-config`, config);
  }

  /**
   * Update an existing API agent configuration.
   */
  updateApiAgentConfig(name: string, config: ApiAgentConfigRequest): Observable<any> {
    return this.http.put(`${this.agentsUrl}/api-config/${name}`, config);
  }

  /**
   * Delete an API agent configuration.
   */
  deleteApiAgentConfig(name: string): Observable<any> {
    return this.http.delete(`${this.agentsUrl}/api-config/${name}`);
  }

  /**
   * Test connectivity to a named API agent.
   */
  testApiAgentConnection(name: string): Observable<any> {
    return this.http.post(`${this.agentsUrl}/api-config/${name}/test`, {});
  }

  /**
   * Test connectivity to an arbitrary endpoint.
   */
  testApiEndpoint(config: ApiAgentConfigRequest): Observable<any> {
    return this.http.post(`${this.agentsUrl}/api-config/test-endpoint`, config);
  }

  // ═══════════════════════════════════════════════════════════════════════════════
  // KOMPILE LOCAL MODEL
  // ═══════════════════════════════════════════════════════════════════════════════

  getKompileLocalStatus(): Observable<KompileLocalModelStatus> {
    return this.http.get<KompileLocalModelStatus>(`${this.agentsUrl}/kompile-local/status`);
  }

  discoverKompileLocal(): Observable<any> {
    return this.http.post(`${this.agentsUrl}/kompile-local/discover`, {});
  }

  connectKompileLocal(stagingUrl: string): Observable<any> {
    return this.http.post(`${this.agentsUrl}/kompile-local/connect`, { stagingUrl });
  }

  disconnectKompileLocal(): Observable<any> {
    return this.http.post(`${this.agentsUrl}/kompile-local/disconnect`, {});
  }

  // ═══════════════════════════════════════════════════════════════════════════════
  // AGENT SKIP-PERMISSIONS
  // ═══════════════════════════════════════════════════════════════════════════════

  updateSkipPermissions(agentName: string, skipPermissions: boolean): Observable<any> {
    return this.http.put(`${this.agentsUrl}/chat/agents/${agentName}/skip-permissions`, { skipPermissions });
  }

  // ═══════════════════════════════════════════════════════════════════════════════
  // AGENT MODEL CONFIGURATION
  // ═══════════════════════════════════════════════════════════════════════════════

  getAllAgentModels(refresh: boolean = false): Observable<AgentModelInfo[]> {
    const params: Record<string, string> = refresh ? { refresh: 'true' } : {};
    return this.http.get<AgentModelInfo[]>(`${this.agentsUrl}/models`, { params });
  }

  setAgentModel(agentName: string, model: string | null): Observable<void> {
    // Backend route is POST /api/agents/models/{name} (CliAgentModelController)
    return this.http.post<void>(`${this.agentsUrl}/models/${agentName}`, { model });
  }
}

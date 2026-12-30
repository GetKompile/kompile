/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
import { CommonModule } from '@angular/common';
import { Component, OnDestroy, OnInit, Optional } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { ActivatedRoute } from '@angular/router';
import { Subscription } from 'rxjs';
import { MatButtonModule } from '@angular/material/button';
import { MatCardModule } from '@angular/material/card';
import { MatCheckboxModule } from '@angular/material/checkbox';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatIconModule } from '@angular/material/icon';
import { MatInputModule } from '@angular/material/input';
import { MatProgressSpinnerModule } from '@angular/material/progress-spinner';
import { MatSelectModule } from '@angular/material/select';
import { MatSlideToggleModule } from '@angular/material/slide-toggle';
import { MatSnackBar, MatSnackBarModule } from '@angular/material/snack-bar';
import { MatTabsModule } from '@angular/material/tabs';
import { MatTooltipModule } from '@angular/material/tooltip';
import { finalize } from 'rxjs/operators';
import { formatProcessDuration, processStateIcon } from '../unified-chat/harness-processes';
import {
  CommandEnforcerConfigDto,
  CoordinatedAgentEntry,
  DurableSubagentDetailResponse,
  DurableSubagentRow,
  HarnessProcessesService,
  ManagedProcessEntry,
  ProcessLimitsConfigDto,
  ProcessLogEntry,
  ProcessLogReadResponse,
  ProcessOutputResponse,
  ProcessSummaryCounts,
  RegisteredInstanceEntry,
  SubagentBreakdownSummary,
  SubagentPolicyConfigDto,
  SubagentTypeEntry
} from './processes-page.service';

@Component({
  selector: 'app-processes-page',
  standalone: true,
  imports: [
    CommonModule,
    FormsModule,
    MatButtonModule,
    MatCardModule,
    MatCheckboxModule,
    MatFormFieldModule,
    MatIconModule,
    MatInputModule,
    MatProgressSpinnerModule,
    MatSelectModule,
    MatSlideToggleModule,
    MatSnackBarModule,
    MatTabsModule,
    MatTooltipModule
  ],
  templateUrl: './processes-page.component.html',
  styleUrls: ['./processes-page.component.css']
})
export class ProcessesPageComponent implements OnInit, OnDestroy {
  selectedTabIndex = 0;

  loading = false;
  loadingSubagents = false;
  loadingLog = false;
  killing = false;
  cleaningUp = false;
  savingProcessConfig = false;
  savingSubagentConfig = false;
  savingProcessEnforcer = false;
  savingBuildEnforcer = false;

  error = '';
  workingDirectory = '';
  autoRefresh = true;
  private pollHandle: ReturnType<typeof setInterval> | null = null;

  // Processes & Agents & Instances
  summary: ProcessSummaryCounts = {
    totalProcesses: 0,
    runningProcesses: 0,
    completedProcesses: 0,
    failedProcesses: 0,
    killedProcesses: 0,
    activeSubagents: 0,
    activeAgents: 0,
    monitoredCount: 0,
    registeredInstances: 0
  };
  processes: ManagedProcessEntry[] = [];
  agents: CoordinatedAgentEntry[] = [];
  instances: RegisteredInstanceEntry[] = [];

  stateFilter: 'all' | 'running' | 'completed' | 'failed' | 'killed' = 'all';
  kindFilter: 'all' | 'command' | 'subagent' | 'watcher' = 'all';
  searchQuery = '';

  selectedProcess: ManagedProcessEntry | null = null;
  selectedLog: ProcessOutputResponse | null = null;
  tailLines = 200;
  confirmKillTarget: { id: string; sessionId: string; force: boolean } | null = null;

  // Process Logs Browser (Tab 4)
  readonly logScopeOptions: Array<{ value: string; label: string }> = [
    { value: 'all', label: 'All' },
    { value: 'project-process', label: 'Project' },
    { value: 'global-process', label: 'Global' },
    { value: 'runtime', label: 'Runtime' },
    { value: 'subprocess', label: 'Subprocess' },
    { value: 'transcript', label: 'Transcripts' },
    { value: 'lsp', label: 'LSP' }
  ];
  logScope = 'all';
  logPeer = 'local';
  availableLogPeers: string[] = [];
  logPeerErrors: Array<{ peer: string; error: string }> = [];
  logListQuery = '';
  logListOffset = 0;
  readonly logListPageSize = 50;
  logListTotal = 0;
  logListHasMore = false;
  loadingLogsList = false;
  browserLogs: ProcessLogEntry[] = [];
  selectedBrowserLog: ProcessLogEntry | null = null;
  selectedBrowserLogId = '';
  browserLogContent: ProcessLogReadResponse | null = null;
  loadingBrowserLog = false;
  logReadMode: 'tail' | 'read' | 'search' | 'grep' = 'tail';
  logReadTail = 200;
  logReadOffset = 1;
  logReadLimit = 200;
  logSearchText = '';
  logIgnoreCase = true;
  logContextLines = 2;

  // Subagents
  subagentTypes: SubagentTypeEntry[] = [];
  activeSubagentProcesses: ManagedProcessEntry[] = [];
  activeSubagentSessions: CoordinatedAgentEntry[] = [];
  savedChildren: DurableSubagentRow[] = [];
  breakdowns: SubagentBreakdownSummary[] = [];
  selectedChild: DurableSubagentDetailResponse | null = null;
  loadingChild = false;
  selectedBreakdownId = '';
  selectedBreakdownReport = '';
  loadingBreakdown = false;

  // Global Process Limits editor
  processConfigPath = '';
  procEnabled = true;
  procMaxRuntimeMinutes = 0;
  procTestTimeoutMinutes = 0;
  procIdleTimeoutMinutes = '';
  procMaxConcurrent = 0;
  procTestPatternsText = '';
  procExcludePatternsText = '';

  // Subagent Policy editor
  private rawSubagentConfig: SubagentPolicyConfigDto | null = null;
  subMaxConcurrent = -1;
  subBannedModelsText = '';
  subFailoverEnabled = false;
  subDefaultTokenBudget = 0;
  subDefaultContextCeilingTok = 0;
  subDefaultWallClockMinutes = 0;
  subDefaultSessionTokenBudget = 0;
  subWorkerAutoResume = true;
  subWorkerResumeGraceSeconds = 0;
  subRoutesError = '';

  // Process & Build Enforcers (/process-enforcer, /build-enforcer)
  processEnforcerPath = '';
  processEnforcerEnabled = true;
  processEnforcerBansText = '';
  buildEnforcerPath = '';
  buildEnforcerEnabled = true;
  buildEnforcerBansText = '';
  buildEnforcerBuiltInTools: string[] = [];

  private routeQuerySub?: Subscription;

  constructor(
    private readonly service: HarnessProcessesService,
    private readonly snackBar: MatSnackBar,
    @Optional() private readonly route?: ActivatedRoute
  ) {}

  ngOnInit(): void {
    this.applyInitialUrlQuery();
    this.refreshAll();
    this.configurePolling();
    if (this.route?.queryParamMap) {
      let initialEmission = true;
      this.routeQuerySub = this.route.queryParamMap.subscribe(q => {
        const shouldReloadLogs = this.applyQueryParams(
          q.get('tab'),
          q.get('peer'),
          this.route?.snapshot?.data?.['initialTab']
        );
        if (shouldReloadLogs && (!initialEmission || this.selectedTabIndex === 4)) {
          this.loadBrowserLogs(true);
        } else if (initialEmission && this.selectedTabIndex === 4) {
          this.loadBrowserLogs(true);
        }
        initialEmission = false;
      });
    } else if (this.selectedTabIndex === 4) {
      this.loadBrowserLogs(true);
    }
  }

  private applyInitialUrlQuery(): void {
    try {
      const hash = window.location.hash || '';
      const hashQueryIdx = hash.indexOf('?');
      const hashParams = hashQueryIdx >= 0 ? new URLSearchParams(hash.slice(hashQueryIdx + 1)) : null;
      const searchParams = new URLSearchParams(window.location.search || '');
      const hashRoute = (hashQueryIdx >= 0 ? hash.slice(0, hashQueryIdx) : hash).replace(/^#\/?/, '').toLowerCase();
      const tab = hashParams?.get('tab') || searchParams.get('tab') || (hashRoute === 'logs' ? 'logs' : '');
      const peer = hashParams?.get('peer') || searchParams.get('peer') || '';
      this.applyQueryParams(tab, peer, this.route?.snapshot?.data?.['initialTab']);
    } catch {
      // Ignore query parsing failures in non-browser test runners.
    }
  }

  private applyQueryParams(
    rawTab: string | null | undefined,
    rawPeer: string | null | undefined,
    initialTabData?: string | null
  ): boolean {
    const tab = (rawTab || initialTabData || '').trim().toLowerCase();
    const peer = (rawPeer || '').trim();
    if (peer) {
      const changed = this.logPeer !== peer || this.selectedTabIndex !== 4;
      this.logPeer = peer;
      this.selectedTabIndex = 4;
      return changed;
    }
    if (tab === 'logs') {
      const changed = this.selectedTabIndex !== 4;
      this.selectedTabIndex = 4;
      return changed;
    }
    return false;
  }

  ngOnDestroy(): void {
    this.routeQuerySub?.unsubscribe();
    this.stopPolling();
  }

  toggleAutoRefresh(): void {
    this.configurePolling();
  }

  private configurePolling(): void {
    this.stopPolling();
    if (this.autoRefresh) {
      this.pollHandle = setInterval(() => {
        if (document.visibilityState === 'hidden') {
          return;
        }
        if (!this.loading && !this.killing) {
          this.loadProcesses(true);
          if (this.selectedTabIndex === 1 && !this.loadingSubagents) {
            this.loadSubagents(true);
          }
          if (this.selectedProcess && this.selectedTabIndex === 0 && !this.loadingLog && this.isRunning(this.selectedProcess)) {
            this.loadLog(this.selectedProcess, true);
          }
        }
      }, 5000);
    }
  }

  private stopPolling(): void {
    if (this.pollHandle !== null) {
      clearInterval(this.pollHandle);
      this.pollHandle = null;
    }
  }

  refreshAll(): void {
    this.error = '';
    this.loadProcesses(false);
    this.loadSubagents(false);
    this.loadProcessConfig();
    this.loadEnforcers();
  }

  onTabChanged(index: number): void {
    this.selectedTabIndex = index;
    if (index === 1 && !this.subagentTypes.length && !this.loadingSubagents) {
      this.loadSubagents(false);
    } else if (index === 3 && !this.processConfigPath) {
      this.loadProcessConfig();
    } else if (index === 4 && !this.browserLogs.length && !this.loadingLogsList) {
      this.loadBrowserLogs(true);
    }
  }

  loadProcesses(silent = false): void {
    if (!silent) this.loading = true;
    this.service.listProcesses({ state: this.stateFilter, kind: this.kindFilter })
      .pipe(finalize(() => { if (!silent) this.loading = false; }))
      .subscribe({
        next: res => {
          this.workingDirectory = res.workingDirectory || this.workingDirectory;
          if (res.summary) this.summary = res.summary;
          this.processes = res.processes || [];
          this.agents = res.agents || [];
          this.instances = res.instances || [];
          if (this.selectedProcess) {
            const updated = this.processes.find(
              p => p.id === this.selectedProcess!.id && p.sessionId === this.selectedProcess!.sessionId
            );
            if (updated) {
              this.selectedProcess = updated;
            }
          } else if (this.processes.length > 0 && !silent) {
            this.selectProcess(this.processes[0]);
          }
        },
        error: err => {
          if (!silent) this.error = this.errMsg(err, 'Failed to load processes.');
        }
      });
  }

  get filteredProcesses(): ManagedProcessEntry[] {
    const q = this.searchQuery.trim().toLowerCase();
    if (!q) return this.processes;
    return this.processes.filter(p =>
      (p.id || '').toLowerCase().includes(q)
      || String(p.pid || '').includes(q)
      || (p.description || '').toLowerCase().includes(q)
      || (p.command || '').toLowerCase().includes(q)
      || (p.sessionId || '').toLowerCase().includes(q)
      || (p.agentName || '').toLowerCase().includes(q)
      || (p.kind || '').toLowerCase().includes(q)
    );
  }

  setStateFilter(state: 'all' | 'running' | 'completed' | 'failed' | 'killed'): void {
    this.stateFilter = state;
    this.loadProcesses(false);
  }

  setKindFilter(kind: 'all' | 'command' | 'subagent' | 'watcher'): void {
    this.kindFilter = kind;
    this.loadProcesses(false);
  }

  selectProcess(proc: ManagedProcessEntry): void {
    this.selectedProcess = proc;
    this.confirmKillTarget = null;
    this.loadLog(proc, false);
  }

  inspectProcessFromSubagents(proc: ManagedProcessEntry): void {
    this.selectedTabIndex = 0;
    this.selectProcess(proc);
  }

  openProcessInLogBrowser(proc: ManagedProcessEntry): void {
    const ref = proc.sessionId ? `${proc.sessionId}/${proc.id}` : proc.id;
    this.selectedTabIndex = 4;
    this.selectedBrowserLogId = ref;
    this.selectedBrowserLog = {
      logId: ref,
      scope: 'project-process',
      sessionId: proc.sessionId,
      processId: proc.id,
      fileName: `${proc.id}.log`,
      sizeBytes: this.selectedLog?.fileBytes || 0,
      state: proc.state,
      description: proc.description
    };
    this.logReadMode = 'tail';
    this.loadSelectedBrowserLog();
    if (!this.browserLogs.length && !this.loadingLogsList) {
      this.loadBrowserLogs(false);
    }
  }

  loadBrowserLogs(resetOffset = false): void {
    if (resetOffset) this.logListOffset = 0;
    this.loadingLogsList = true;
    this.logPeerErrors = [];
    this.service.listLogs({
      scope: this.logScope,
      ...(this.logPeer && this.logPeer !== 'local' ? { peer: this.logPeer } : {}),
      query: this.logListQuery,
      offset: this.logListOffset,
      limit: this.logListPageSize
    }).pipe(finalize(() => this.loadingLogsList = false)).subscribe({
      next: res => {
        if (res.ok === false) {
          this.error = res.error || 'Failed to list process logs.';
          return;
        }
        if (Array.isArray(res.peers)) {
          this.availableLogPeers = res.peers;
        }
        if (res.peerErrors && typeof res.peerErrors === 'object') {
          this.logPeerErrors = Object.entries(res.peerErrors).map(([peer, error]) => ({ peer, error }));
        }
        this.browserLogs = res.logs || [];
        this.logListTotal = res.totalCount || 0;
        this.logListHasMore = !!res.hasMore;
        if (!this.selectedBrowserLogId && this.browserLogs.length > 0) {
          this.selectBrowserLog(this.browserLogs[0]);
        }
      },
      error: err => {
        this.error = this.errMsg(err, 'Failed to list process logs.');
      }
    });
  }

  setLogPeer(peer: string): void {
    this.logPeer = peer || 'local';
    this.selectedBrowserLog = null;
    this.selectedBrowserLogId = '';
    this.browserLogContent = null;
    this.loadBrowserLogs(true);
  }

  get selectableLogPeers(): string[] {
    const out = [...this.availableLogPeers];
    if (this.logPeer && this.logPeer !== 'local' && this.logPeer !== 'all' && this.logPeer !== 'peers'
        && !out.includes(this.logPeer)) {
      out.unshift(this.logPeer);
    }
    return out;
  }

  setLogScope(scope: string): void {
    this.logScope = scope;
    this.loadBrowserLogs(true);
  }

  prevLogsPage(): void {
    if (this.logListOffset <= 0 || this.loadingLogsList) return;
    this.logListOffset = Math.max(0, this.logListOffset - this.logListPageSize);
    this.loadBrowserLogs(false);
  }

  nextLogsPage(): void {
    if (!this.logListHasMore || this.loadingLogsList) return;
    this.logListOffset += this.logListPageSize;
    this.loadBrowserLogs(false);
  }

  get logListRangeLabel(): string {
    if (this.logListTotal <= 0 || !this.browserLogs.length) return '0 logs';
    const start = this.logListOffset + 1;
    const end = this.logListOffset + this.browserLogs.length;
    return `${start}–${end} of ${this.logListTotal}`;
  }

  selectBrowserLog(entry: ProcessLogEntry): void {
    this.selectedBrowserLog = entry;
    this.selectedBrowserLogId = entry.logId;
    this.logReadOffset = 1;
    this.loadSelectedBrowserLog();
  }

  setLogReadMode(mode: 'tail' | 'read' | 'search' | 'grep'): void {
    this.logReadMode = mode;
    if (mode === 'tail' || mode === 'read') {
      this.loadSelectedBrowserLog();
    } else if (this.logSearchText.trim()) {
      this.loadSelectedBrowserLog();
    }
  }

  loadSelectedBrowserLog(): void {
    const id = this.selectedBrowserLogId;
    if (!id) return;
    if ((this.logReadMode === 'search' || this.logReadMode === 'grep') && !this.logSearchText.trim()) {
      this.error = this.logReadMode === 'search'
        ? 'Enter text to search inside this log.'
        : 'Enter a regex pattern to grep inside this log.';
      return;
    }
    this.loadingBrowserLog = true;
    this.error = '';
    this.service.readLog({
      logId: id,
      mode: this.logReadMode,
      offset: this.logReadOffset,
      limit: this.logReadLimit,
      tail: this.logReadTail,
      query: this.logReadMode === 'search' ? this.logSearchText.trim() : undefined,
      pattern: this.logReadMode === 'grep' ? this.logSearchText.trim() : undefined,
      caseInsensitive: this.logIgnoreCase,
      context: (this.logReadMode === 'search' || this.logReadMode === 'grep') ? this.logContextLines : undefined
    }).pipe(finalize(() => this.loadingBrowserLog = false)).subscribe({
      next: res => {
        if (res.ok === false) {
          this.error = res.error || 'Failed to read process log.';
          return;
        }
        this.browserLogContent = res;
      },
      error: err => {
        this.error = this.errMsg(err, 'Failed to read process log.');
      }
    });
  }

  prevLogLinesPage(): void {
    if (this.logReadMode !== 'read' || this.logReadOffset <= 1) return;
    this.logReadOffset = Math.max(1, this.logReadOffset - this.logReadLimit);
    this.loadSelectedBrowserLog();
  }

  nextLogLinesPage(): void {
    if (this.logReadMode !== 'read' || !this.browserLogContent?.hasMore) return;
    this.logReadOffset = (this.browserLogContent.endLine || this.logReadOffset) + 1;
    this.loadSelectedBrowserLog();
  }

  copyBrowserLog(): void {
    const text = this.browserLogContent?.output || '';
    if (!text) return;
    navigator.clipboard?.writeText(text).then(
      () => this.toast('Copied log view to clipboard'),
      () => this.toast('Clipboard unavailable')
    );
  }

  downloadBrowserLog(): void {
    if (!this.selectedBrowserLogId) return;
    const a = document.createElement('a');
    a.href = this.rawBrowserLogUrl(this.selectedBrowserLogId, true);
    a.download = this.selectedBrowserLog?.fileName || this.browserLogContent?.fileName || 'process.log';
    document.body.appendChild(a);
    a.click();
    a.remove();
  }

  rawBrowserLogUrl(logId: string, download = false): string {
    const params = new URLSearchParams({ logId });
    if (download) {
      params.set('download', 'true');
    } else {
      params.set('tail', '2000');
    }
    if (this.workingDirectory) {
      params.set('workingDirectory', this.workingDirectory);
    }
    if (this.logPeer && this.logPeer !== 'local' && this.logPeer !== 'all' && this.logPeer !== 'peers'
        && !logId.startsWith('peer:')) {
      params.set('peer', this.logPeer);
    }
    return `/api/agents/chat/processes/logs/raw?${params.toString()}`;
  }

  trackBrowserLog(_idx: number, entry: ProcessLogEntry): string {
    return entry.logId;
  }

  loadLog(proc: ManagedProcessEntry, silent = false): void {
    if (!silent) this.loadingLog = true;
    this.service.getProcessOutput(proc.id, { sessionId: proc.sessionId, tail: this.tailLines })
      .pipe(finalize(() => { if (!silent) this.loadingLog = false; }))
      .subscribe({
        next: res => {
          if (this.selectedProcess?.id === proc.id && this.selectedProcess?.sessionId === proc.sessionId) {
            this.selectedLog = res;
          }
        },
        error: err => {
          if (!silent) this.error = this.errMsg(err, `Failed to load output for ${proc.id}.`);
        }
      });
  }

  requestKill(proc: ManagedProcessEntry, force: boolean): void {
    this.confirmKillTarget = { id: proc.id, sessionId: proc.sessionId, force };
  }

  cancelKill(): void {
    this.confirmKillTarget = null;
  }

  confirmKill(): void {
    const target = this.confirmKillTarget;
    if (!target || this.killing) return;
    this.killing = true;
    this.error = '';
    this.service.killProcess(target.id, { sessionId: target.sessionId, force: target.force })
      .pipe(finalize(() => { this.killing = false; this.confirmKillTarget = null; }))
      .subscribe({
        next: res => {
          this.toast(res.message || (res.killed ? `Terminated ${target.id}` : `Signaled ${target.id}`));
          this.loadProcesses(false);
          this.loadSubagents(true);
        },
        error: err => {
          this.error = this.errMsg(err, `Failed to terminate ${target.id}.`);
        }
      });
  }

  runCleanup(): void {
    if (this.cleaningUp) return;
    this.cleaningUp = true;
    this.error = '';
    this.service.cleanup()
      .pipe(finalize(() => this.cleaningUp = false))
      .subscribe({
        next: res => {
          this.toast(res.message || `Evicted ${res.evictedEntries} stale entries and ${res.evictedInstances} dead instances.`);
          this.loadProcesses(false);
        },
        error: err => {
          this.error = this.errMsg(err, 'Failed to clean up stale entries.');
        }
      });
  }

  loadSubagents(silent = false): void {
    if (!silent) this.loadingSubagents = true;
    this.service.getSubagents()
      .pipe(finalize(() => { if (!silent) this.loadingSubagents = false; }))
      .subscribe({
        next: res => {
          this.workingDirectory = res.workingDirectory || this.workingDirectory;
          this.subagentTypes = res.types || [];
          this.activeSubagentProcesses = res.activeProcesses || [];
          this.activeSubagentSessions = res.activeAgents || [];
          this.savedChildren = res.saved || [];
          this.breakdowns = res.breakdowns || [];
          if (res.config) {
            this.populateSubagentConfigForm(res.config);
          }
        },
        error: err => {
          if (!silent) this.error = this.errMsg(err, 'Failed to load subagents.');
        }
      });
  }

  openDurableChild(row: DurableSubagentRow): void {
    this.loadingChild = true;
    this.error = '';
    this.service.showDurableSubagent(row.sessionId)
      .pipe(finalize(() => this.loadingChild = false))
      .subscribe({
        next: detail => {
          this.selectedChild = detail;
        },
        error: err => {
          this.error = this.errMsg(err, `Failed to open durable child ${row.sessionId}.`);
        }
      });
  }

  openBreakdown(id: string): void {
    this.selectedBreakdownId = id;
    this.loadingBreakdown = true;
    this.error = '';
    this.service.getSubagentBreakdown(id)
      .pipe(finalize(() => this.loadingBreakdown = false))
      .subscribe({
        next: res => {
          this.selectedBreakdownReport = res.report || '';
        },
        error: err => {
          this.error = this.errMsg(err, `Failed to load breakdown for ${id}.`);
        }
      });
  }

  loadProcessConfig(): void {
    this.service.getProcessConfig().subscribe({
      next: cfg => this.populateProcessConfigForm(cfg),
      error: () => { /* non-fatal on initial load */ }
    });
  }

  private populateProcessConfigForm(cfg: ProcessLimitsConfigDto): void {
    this.processConfigPath = cfg.path || '';
    this.procEnabled = cfg.enabled !== false;
    this.procMaxRuntimeMinutes = cfg.maxRuntimeMinutes || 0;
    this.procTestTimeoutMinutes = cfg.testTimeoutMinutes || 0;
    this.procIdleTimeoutMinutes = cfg.idleTimeoutMinutes == null ? '' : String(cfg.idleTimeoutMinutes);
    this.procMaxConcurrent = cfg.maxConcurrent || 0;
    this.procTestPatternsText = (cfg.testPatterns || []).join('\n');
    this.procExcludePatternsText = (cfg.excludePatterns || []).join('\n');
  }

  saveProcessConfig(): void {
    if (this.savingProcessConfig) return;
    const idleTrim = this.procIdleTimeoutMinutes.trim();
    const idleVal = idleTrim === '' ? null : Number(idleTrim);
    if (idleVal !== null && (!Number.isInteger(idleVal) || idleVal < 0)) {
      this.error = 'Idle timeout must be blank or a non-negative integer (minutes).';
      return;
    }
    const payload: Partial<ProcessLimitsConfigDto> = {
      enabled: this.procEnabled,
      maxRuntimeMinutes: Math.max(0, Math.floor(Number(this.procMaxRuntimeMinutes) || 0)),
      testTimeoutMinutes: Math.max(0, Math.floor(Number(this.procTestTimeoutMinutes) || 0)),
      idleTimeoutMinutes: idleVal,
      maxConcurrent: Math.max(0, Math.floor(Number(this.procMaxConcurrent) || 0)),
      testPatterns: this.splitLines(this.procTestPatternsText),
      excludePatterns: this.splitLines(this.procExcludePatternsText)
    };
    this.savingProcessConfig = true;
    this.error = '';
    this.service.saveProcessConfig(payload)
      .pipe(finalize(() => this.savingProcessConfig = false))
      .subscribe({
        next: saved => {
          if (saved.ok === false) {
            this.error = saved.error || 'Process limits rejected.';
            return;
          }
          this.populateProcessConfigForm(saved);
          this.toast(saved.message || 'Global process limits saved.');
        },
        error: err => {
          this.error = this.errMsg(err, 'Failed to save process limits.');
        }
      });
  }

  private populateSubagentConfigForm(cfg: SubagentPolicyConfigDto): void {
    this.rawSubagentConfig = cfg;
    this.subMaxConcurrent = cfg.maxConcurrent ?? -1;
    this.subBannedModelsText = (cfg.bannedModels || []).join('\n');
    this.subFailoverEnabled = !!cfg.failover?.enabled;
    this.subRoutesError = cfg.routesError || '';
    if (cfg.harness) {
      this.subDefaultTokenBudget = cfg.harness.defaultTokenBudget ?? 0;
      this.subDefaultContextCeilingTok = cfg.harness.defaultContextCeilingTok ?? 0;
      this.subDefaultWallClockMinutes = cfg.harness.defaultWallClockMinutes ?? 0;
      this.subDefaultSessionTokenBudget = cfg.harness.defaultSessionTokenBudget ?? 0;
      this.subWorkerAutoResume = cfg.harness.workerAutoResume !== false;
      this.subWorkerResumeGraceSeconds = cfg.harness.workerResumeGraceSeconds ?? 0;
    }
  }

  saveSubagentConfig(): void {
    if (this.savingSubagentConfig) return;
    const parsedMax = Number(this.subMaxConcurrent);
    const maxConcurrent = Number.isFinite(parsedMax) ? Math.max(-1, Math.floor(parsedMax)) : -1;
    const payload: Record<string, unknown> = {
      maxConcurrent,
      bannedModels: this.splitLines(this.subBannedModelsText),
      failoverEnabled: this.subFailoverEnabled,
      failoverRungs: this.rawSubagentConfig?.failover?.rungs || [],
      harness: {
        defaultTokenBudget: Math.max(0, Math.floor(Number(this.subDefaultTokenBudget) || 0)),
        defaultContextCeilingTok: Math.max(0, Math.floor(Number(this.subDefaultContextCeilingTok) || 0)),
        defaultWallClockMinutes: Math.max(0, Math.floor(Number(this.subDefaultWallClockMinutes) || 0)),
        defaultSessionTokenBudget: Math.max(0, Math.floor(Number(this.subDefaultSessionTokenBudget) || 0)),
        workerAutoResume: this.subWorkerAutoResume,
        workerResumeGraceSeconds: Math.max(0, Math.floor(Number(this.subWorkerResumeGraceSeconds) || 0))
      }
    };
    this.savingSubagentConfig = true;
    this.error = '';
    this.service.saveSubagentConfig(payload)
      .pipe(finalize(() => this.savingSubagentConfig = false))
      .subscribe({
        next: res => {
          if (!res.ok) {
            this.error = res.error || res.message || 'Subagent configuration rejected.';
            return;
          }
          if (res.config) this.populateSubagentConfigForm(res.config);
          this.toast(res.message || 'Subagent policy saved.');
        },
        error: err => {
          this.error = this.errMsg(err, 'Failed to save subagent policy.');
        }
      });
  }

  loadEnforcers(): void {
    if (typeof this.service.getEnforcers !== 'function') return;
    this.service.getEnforcers().subscribe({
      next: res => {
        if (res.processEnforcer) this.populateProcessEnforcerForm(res.processEnforcer);
        if (res.buildEnforcer) this.populateBuildEnforcerForm(res.buildEnforcer);
      },
      error: () => { /* non-fatal on initial load */ }
    });
  }

  private populateProcessEnforcerForm(cfg: CommandEnforcerConfigDto): void {
    this.processEnforcerPath = cfg.path || '';
    this.processEnforcerEnabled = cfg.enabled !== false;
    this.processEnforcerBansText = (cfg.bannedPatterns || []).join('\n');
  }

  private populateBuildEnforcerForm(cfg: CommandEnforcerConfigDto): void {
    this.buildEnforcerPath = cfg.path || '';
    this.buildEnforcerEnabled = cfg.enabled !== false;
    this.buildEnforcerBansText = (cfg.bannedPatterns || []).join('\n');
    this.buildEnforcerBuiltInTools = cfg.builtInBuildTools || [];
  }

  saveProcessEnforcer(): void {
    if (this.savingProcessEnforcer) return;
    const payload = {
      enabled: this.processEnforcerEnabled,
      bannedPatterns: this.splitLines(this.processEnforcerBansText)
    };
    this.savingProcessEnforcer = true;
    this.error = '';
    this.service.saveProcessEnforcer(payload)
      .pipe(finalize(() => this.savingProcessEnforcer = false))
      .subscribe({
        next: res => {
          if (!res.ok) {
            this.error = res.error || res.message || 'Process enforcer policy rejected.';
            return;
          }
          if (res.config) this.populateProcessEnforcerForm(res.config);
          this.toast(res.message || 'Process enforcer saved.');
        },
        error: err => {
          this.error = this.errMsg(err, 'Failed to save process enforcer policy.');
        }
      });
  }

  saveBuildEnforcer(): void {
    if (this.savingBuildEnforcer) return;
    const payload = {
      enabled: this.buildEnforcerEnabled,
      bannedPatterns: this.splitLines(this.buildEnforcerBansText)
    };
    this.savingBuildEnforcer = true;
    this.error = '';
    this.service.saveBuildEnforcer(payload)
      .pipe(finalize(() => this.savingBuildEnforcer = false))
      .subscribe({
        next: res => {
          if (!res.ok) {
            this.error = res.error || res.message || 'Build enforcer policy rejected.';
            return;
          }
          if (res.config) this.populateBuildEnforcerForm(res.config);
          this.toast(res.message || 'Build enforcer saved.');
        },
        error: err => {
          this.error = this.errMsg(err, 'Failed to save build enforcer policy.');
        }
      });
  }

  copyLog(): void {
    const text = this.selectedLog?.output || '';
    if (!text) return;
    navigator.clipboard?.writeText(text)
      .then(() => this.toast('Copied process log output.'))
      .catch(() => this.toast('Clipboard unavailable.'));
  }

  isRunning(proc: ManagedProcessEntry): boolean {
    return proc.state === 'RUNNING' || proc.alive;
  }

  stateIcon(state: string): string {
    return processStateIcon(state);
  }

  formatDuration(ms: number | null | undefined): string {
    if (ms == null) return '';
    return formatProcessDuration(ms);
  }

  formatBytes(bytes: number | undefined): string {
    if (!bytes) return '0 B';
    if (bytes < 1024) return `${bytes} B`;
    if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
    return `${(bytes / (1024 * 1024)).toFixed(2)} MB`;
  }

  formatTokens(n: number | null | undefined): string {
    if (n == null) return '—';
    if (n >= 1_000_000_000) return `${(n / 1_000_000_000).toFixed(2)}B`;
    if (n >= 1_000_000) return `${(n / 1_000_000).toFixed(2)}M`;
    if (n >= 1_000) return `${(n / 1_000).toFixed(1)}k`;
    return String(n);
  }

  formatCost(usd: number | null | undefined): string {
    if (usd == null) return 'unpriced';
    return `$${usd.toFixed(4)}`;
  }

  detailEntries(proc: ManagedProcessEntry): { key: string; value: string }[] {
    return Object.entries(proc.details || {}).map(([key, value]) => ({ key, value }));
  }

  trackProcess(_index: number, item: ManagedProcessEntry): string {
    return `${item.sessionId}:${item.id}`;
  }

  private splitLines(raw: string): string[] {
    return raw.split(/\r?\n/).map(s => s.trim()).filter(Boolean);
  }

  private toast(msg: string): void {
    this.snackBar.open(msg, 'Dismiss', { duration: 4000 });
  }

  private errMsg(err: any, fallback: string): string {
    return err?.error?.message || err?.error?.error || err?.message || fallback;
  }
}

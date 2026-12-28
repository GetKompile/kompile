/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
import { TestBed } from '@angular/core/testing';
import { NoopAnimationsModule } from '@angular/platform-browser/animations';
import { ActivatedRoute, convertToParamMap } from '@angular/router';
import { BehaviorSubject, of } from 'rxjs';
import { ProcessesPageComponent } from './processes-page.component';
import { HarnessProcessesService } from './processes-page.service';

describe('ProcessesPageComponent', () => {
  let serviceSpy: jasmine.SpyObj<HarnessProcessesService>;

  beforeEach(async () => {
    serviceSpy = jasmine.createSpyObj<HarnessProcessesService>('HarnessProcessesService', [
      'listProcesses',
      'getProcessOutput',
      'killProcess',
      'cleanup',
      'getProcessConfig',
      'saveProcessConfig',
      'getSubagents',
      'showDurableSubagent',
      'getSubagentBreakdown',
      'saveSubagentConfig',
      'getEnforcers',
      'saveProcessEnforcer',
      'saveBuildEnforcer',
      'listLogs',
      'readLog'
    ]);

    serviceSpy.listProcesses.and.returnValue(of({
      ok: true,
      workingDirectory: '/tmp/proj',
      summary: {
        totalProcesses: 1,
        runningProcesses: 1,
        completedProcesses: 0,
        failedProcesses: 0,
        killedProcesses: 0,
        activeSubagents: 1,
        activeAgents: 1,
        monitoredCount: 1,
        registeredInstances: 1
      },
      processes: [{
        id: 'proc-001',
        sessionId: 'sess-1',
        agentName: 'worker',
        kind: 'subagent',
        command: 'mvn test',
        description: 'Run subagent build',
        pid: 4242,
        alive: true,
        state: 'RUNNING',
        durationMs: 12500,
        monitored: true,
        details: { kind: 'subagent', vendor: 'anthropic', model: 'claude-sonnet' }
      }],
      agents: [{
        sessionId: 'sess-1',
        agentName: 'worker',
        depth: 1,
        pid: 4242,
        alive: true
      }],
      instances: [{
        name: 'kompile-chat',
        type: 'app',
        port: 8081,
        pid: 1111,
        alive: true
      }]
    }));
    serviceSpy.getProcessOutput.and.returnValue(of({
      ok: true,
      processId: 'proc-001',
      output: 'compiling...\nall green',
      fileBytes: 24,
      tailLines: 200
    }));
    serviceSpy.killProcess.and.returnValue(of({
      ok: true,
      processId: 'proc-001',
      killed: true,
      state: 'KILLED',
      message: 'Terminated proc-001'
    }));
    serviceSpy.cleanup.and.returnValue(of({
      ok: true,
      evictedEntries: 2,
      evictedInstances: 1
    }));
    serviceSpy.getProcessConfig.and.returnValue(of({
      ok: true,
      path: '/home/user/.kompile/process-limits.json',
      enabled: true,
      maxRuntimeMinutes: 60,
      testTimeoutMinutes: 20,
      idleTimeoutMinutes: 15,
      maxConcurrent: 4,
      testPatterns: ['mvn test'],
      excludePatterns: []
    }));
    serviceSpy.saveProcessConfig.and.returnValue(of({
      ok: true,
      enabled: true,
      maxRuntimeMinutes: 45,
      testTimeoutMinutes: 20,
      idleTimeoutMinutes: 15,
      maxConcurrent: 6,
      testPatterns: ['mvn test'],
      excludePatterns: []
    }));
    serviceSpy.getSubagents.and.returnValue(of({
      ok: true,
      workingDirectory: '/tmp/proj',
      types: [{ name: 'general', description: 'General worker', custom: false }],
      activeProcesses: [],
      activeAgents: [],
      saved: [{ sessionId: 'subagent-abc', name: 'scout', agentType: 'explorer', model: 'claude-sonnet', locked: false }],
      breakdowns: [{
        id: 'bd-1',
        label: 'scout',
        route: 'anthropic/claude-sonnet',
        requestCount: 3,
        eventCount: 5,
        inputTokens: 12000,
        outputTokens: 1800,
        billedTokens: 13800,
        costUsd: null
      }],
      config: {
        maxConcurrent: 4,
        bannedModels: ['gpt-4o-mini'],
        failover: { enabled: true, rungs: [] },
        harness: {
          defaultTokenBudget: 250000,
          defaultContextCeilingTok: 120000,
          defaultWallClockMinutes: 20,
          workerAutoResume: true,
          workerResumeGraceSeconds: 30,
          defaultSessionTokenBudget: 1000000
        }
      }
    }));
    serviceSpy.showDurableSubagent.and.returnValue(of({
      ok: true,
      sessionId: 'subagent-abc',
      name: 'scout',
      agentType: 'explorer',
      locked: false,
      history: [{ role: 'user', content: 'Find callers' }, { role: 'assistant', content: 'Found 3 callers.' }],
      breakdown: 'Total billed: 13.8k'
    }));
    serviceSpy.getSubagentBreakdown.and.returnValue(of({
      ok: true,
      id: 'bd-1',
      report: 'Breakdown report for bd-1'
    }));
    serviceSpy.saveSubagentConfig.and.returnValue(of({
      ok: true,
      message: 'Subagent configuration saved.'
    }));
    serviceSpy.getEnforcers.and.returnValue(of({
      ok: true,
      processEnforcer: {
        menu: 'process-enforcer',
        enabled: true,
        bannedPatterns: ['pkill\\s+-9'],
        path: '/home/user/.kompile/config/process-enforcer-config.json'
      },
      buildEnforcer: {
        menu: 'build-enforcer',
        enabled: true,
        bannedPatterns: ['mvn.*deploy'],
        builtInBuildTools: ['gradle', 'mvn'],
        path: '/home/user/.kompile/config/build-enforcer-config.json'
      }
    }));
    serviceSpy.saveProcessEnforcer.and.returnValue(of({
      ok: true,
      message: 'Process Enforcer configuration saved; applies immediately.',
      config: { enabled: true, bannedPatterns: ['pkill\\s+-9', 'rm\\s+-rf'] }
    }));
    serviceSpy.saveBuildEnforcer.and.returnValue(of({
      ok: true,
      message: 'Build Enforcer configuration saved; applies immediately.',
      config: { enabled: false, bannedPatterns: ['mvn.*deploy'], builtInBuildTools: ['gradle', 'mvn'] }
    }));
    serviceSpy.listLogs.and.returnValue(of({
      ok: true,
      scope: 'all',
      totalCount: 1,
      offset: 0,
      limit: 50,
      count: 1,
      hasMore: false,
      logs: [{
        logId: 'project:sess-1/proc-001.log',
        scope: 'project-process',
        sessionId: 'sess-1',
        processId: 'proc-001',
        fileName: 'proc-001.log',
        sizeBytes: 512,
        state: 'RUNNING'
      }]
    }));
    serviceSpy.readLog.and.returnValue(of({
      ok: true,
      logId: 'project:sess-1/proc-001.log',
      scope: 'project-process',
      fileName: 'proc-001.log',
      mode: 'tail',
      fileBytes: 512,
      totalLines: 20,
      returnedLines: 2,
      startLine: 19,
      endLine: 20,
      hasMore: true,
      truncated: true,
      output: '19\tcompiling\n20\tBUILD SUCCESS'
    }));

    await TestBed.configureTestingModule({
      imports: [NoopAnimationsModule, ProcessesPageComponent],
      providers: [{ provide: HarnessProcessesService, useValue: serviceSpy }]
    }).compileComponents();
  });

  it('loads processes, auto-selects the first process, and displays live logs', () => {
    const fixture = TestBed.createComponent(ProcessesPageComponent);
    const comp = fixture.componentInstance;
    comp.autoRefresh = false;
    fixture.detectChanges();

    expect(comp.processes.length).toBe(1);
    expect(comp.selectedProcess?.id).toBe('proc-001');
    expect(serviceSpy.getProcessOutput).toHaveBeenCalledWith('proc-001', { sessionId: 'sess-1', tail: 200 });
    expect(comp.selectedLog?.output).toContain('all green');
    expect(comp.formatCost(null)).toBe('unpriced');
  });

  it('terminates a selected process only after explicit confirmation', () => {
    const fixture = TestBed.createComponent(ProcessesPageComponent);
    const comp = fixture.componentInstance;
    comp.autoRefresh = false;
    fixture.detectChanges();

    comp.requestKill(comp.processes[0], true);
    expect(serviceSpy.killProcess).not.toHaveBeenCalled();

    comp.confirmKill();
    expect(serviceSpy.killProcess).toHaveBeenCalledWith('proc-001', { sessionId: 'sess-1', force: true });
  });

  it('loads durable child history, breakdowns, and saves process & subagent configs', () => {
    const fixture = TestBed.createComponent(ProcessesPageComponent);
    const comp = fixture.componentInstance;
    comp.autoRefresh = false;
    fixture.detectChanges();

    comp.openDurableChild(comp.savedChildren[0]);
    expect(comp.selectedChild?.history.length).toBe(2);

    comp.openBreakdown('bd-1');
    expect(comp.selectedBreakdownReport).toContain('Breakdown report for bd-1');

    comp.procMaxConcurrent = 6;
    comp.saveProcessConfig();
    expect(serviceSpy.saveProcessConfig).toHaveBeenCalled();

    comp.subMaxConcurrent = -1;
    comp.saveSubagentConfig();
    expect(serviceSpy.saveSubagentConfig).toHaveBeenCalledWith(jasmine.objectContaining({ maxConcurrent: -1 }));

    expect(comp.processEnforcerBansText).toBe('pkill\\s+-9');
    expect(comp.buildEnforcerBansText).toBe('mvn.*deploy');

    comp.processEnforcerBansText = 'pkill\\s+-9\nrm\\s+-rf';
    comp.saveProcessEnforcer();
    expect(serviceSpy.saveProcessEnforcer).toHaveBeenCalledWith({
      enabled: true,
      bannedPatterns: ['pkill\\s+-9', 'rm\\s+-rf']
    });

    comp.buildEnforcerEnabled = false;
    comp.saveBuildEnforcer();
    expect(serviceSpy.saveBuildEnforcer).toHaveBeenCalledWith({
      enabled: false,
      bannedPatterns: ['mvn.*deploy']
    });
  });

  it('browses managed process logs, switches read/search modes, and jumps from Tab 0', () => {
    const fixture = TestBed.createComponent(ProcessesPageComponent);
    const comp = fixture.componentInstance;
    comp.autoRefresh = false;
    fixture.detectChanges();

    comp.onTabChanged(4);
    expect(serviceSpy.listLogs).toHaveBeenCalled();
    expect(comp.browserLogs.length).toBe(1);
    expect(comp.selectedBrowserLogId).toBe('project:sess-1/proc-001.log');
    expect(comp.browserLogContent?.output).toContain('BUILD SUCCESS');

    comp.logReadMode = 'grep';
    comp.logSearchText = 'BUILD';
    comp.loadSelectedBrowserLog();
    expect(serviceSpy.readLog).toHaveBeenCalledWith(jasmine.objectContaining({
      logId: 'project:sess-1/proc-001.log',
      mode: 'grep',
      pattern: 'BUILD'
    }));

    comp.openProcessInLogBrowser(comp.processes[0]);
    expect(comp.selectedTabIndex).toBe(4);
    expect(comp.selectedBrowserLogId).toBe('sess-1/proc-001');
  });

  it('switches log browser host to a paired peer and builds direct raw peer log URL', () => {
    const fixture = TestBed.createComponent(ProcessesPageComponent);
    const comp = fixture.componentInstance;
    comp.autoRefresh = false;
    fixture.detectChanges();

    serviceSpy.listLogs.and.returnValue(of({
      ok: true,
      peer: 'spark',
      peers: ['spark', 'gpu-box'],
      scope: 'all',
      totalCount: 1,
      offset: 0,
      limit: 50,
      count: 1,
      hasMore: false,
      logs: [{
        logId: 'peer:spark/subprocess:model-serving/run-77.log',
        peer: 'spark',
        scope: 'subprocess',
        fileName: 'run-77.log',
        sizeBytes: 4096
      }]
    }));
    serviceSpy.readLog.and.returnValue(of({
      ok: true,
      logId: 'peer:spark/subprocess:model-serving/run-77.log',
      peer: 'spark',
      scope: 'subprocess',
      fileName: 'run-77.log',
      mode: 'tail',
      fileBytes: 4096,
      totalLines: 40,
      returnedLines: 2,
      startLine: 39,
      endLine: 40,
      hasMore: false,
      truncated: false,
      output: 'DSP_DIAG KERNEL_FAILURE (50)'
    }));

    comp.setLogPeer('spark');
    expect(serviceSpy.listLogs).toHaveBeenCalledWith(jasmine.objectContaining({
      peer: 'spark',
      scope: 'all'
    }));
    expect(comp.availableLogPeers).toEqual(['spark', 'gpu-box']);
    expect(comp.selectedBrowserLogId).toBe('peer:spark/subprocess:model-serving/run-77.log');
    expect(comp.browserLogContent?.output).toContain('KERNEL_FAILURE (50)');
    expect(comp.rawBrowserLogUrl(comp.selectedBrowserLogId, false))
      .toContain('/api/agents/chat/processes/logs/raw?logId=peer%3Aspark%2Fsubprocess%3Amodel-serving%2Frun-77.log');
    expect(comp.rawBrowserLogUrl(comp.selectedBrowserLogId, false)).toContain('tail=2000');
    const downloadUrl = comp.rawBrowserLogUrl(comp.selectedBrowserLogId, true);
    expect(downloadUrl).toContain('/api/agents/chat/processes/logs/raw?logId=peer%3Aspark%2Fsubprocess%3Amodel-serving%2Frun-77.log');
    expect(downloadUrl).toContain('download=true');
    expect(downloadUrl).not.toContain('tail=');
  });

  it('opens directly on Process Logs tab when routed via /logs or queryParamMap peer/tab', async () => {
    const queryParams$ = new BehaviorSubject(convertToParamMap({ peer: 'spark' }));
    TestBed.overrideProvider(ActivatedRoute, {
      useValue: {
        snapshot: { data: { initialTab: 'logs' } },
        queryParamMap: queryParams$.asObservable()
      }
    });

    const fixture = TestBed.createComponent(ProcessesPageComponent);
    const comp = fixture.componentInstance;
    comp.autoRefresh = false;
    fixture.detectChanges();

    expect(comp.selectedTabIndex).toBe(4);
    expect(comp.logPeer).toBe('spark');
    expect(serviceSpy.listLogs).toHaveBeenCalledWith(jasmine.objectContaining({
      peer: 'spark'
    }));

    queryParams$.next(convertToParamMap({ peer: 'gpu-box' }));
    expect(comp.logPeer).toBe('gpu-box');
    expect(serviceSpy.listLogs).toHaveBeenCalledWith(jasmine.objectContaining({
      peer: 'gpu-box'
    }));

    fixture.detectChanges();
    const logLevelLink: HTMLAnchorElement | null = fixture.nativeElement.querySelector(
      '[data-testid="logs-configure-log-level-link"]'
    );
    expect(logLevelLink).toBeTruthy();
    expect(logLevelLink?.getAttribute('href')).toBe('#/models?section=diagnostics');
  });
});

/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
import { TestBed } from '@angular/core/testing';
import { RouterTestingModule } from '@angular/router/testing';
import {
  buildDashboardModel,
  DashboardReportComponent,
  inferDashboardTopic,
  isDashboardCommand,
  parseByteSize
} from './dashboard-report.component';

describe('DashboardReportComponent', () => {
  beforeEach(() => {
    try { localStorage.removeItem('kompile.dashboardReport.view'); } catch { /* ignore */ }
  });
  // The Raw toggle persists the view; clear it after too so hosts tested later (in random order) start visual.
  afterEach(() => {
    try { localStorage.removeItem('kompile.dashboardReport.view'); } catch { /* ignore */ }
  });

  it('recognises /dashboard, /dashboard-<topic>, and /timeline commands while excluding panel controls', () => {
    expect(isDashboardCommand('/dashboard')).toBeTrue();
    expect(isDashboardCommand('/dashboard tokens last 7 days')).toBeTrue();
    expect(isDashboardCommand('/dashboard-disk')).toBeTrue();
    expect(isDashboardCommand('/dashboard-tasks session:abc')).toBeTrue();
    expect(isDashboardCommand('/timeline tokens last 7 days')).toBeTrue();

    expect(isDashboardCommand('/dashboard refresh')).toBeFalse();
    expect(isDashboardCommand('/dashboard show')).toBeFalse();
    expect(isDashboardCommand('/dashboard hide')).toBeFalse();
    expect(isDashboardCommand('/dashboard status')).toBeFalse();
    expect(isDashboardCommand('/cost 7d')).toBeFalse();
    expect(isDashboardCommand('/processes')).toBeFalse();
  });

  it('infers dashboard topic from explicit topic, data payload, or command line', () => {
    expect(inferDashboardTopic('/dashboard', null, 'disk')).toBe('disk');
    expect(inferDashboardTopic('/dashboard', { topic: 'tests' })).toBe('tests');
    expect(inferDashboardTopic('/dashboard-tokens last 7 days')).toBe('tokens');
    expect(inferDashboardTopic('/dashboard judge last 24 hours')).toBe('judge');
    expect(inferDashboardTopic('/timeline')).toBe('timeline');
    expect(inferDashboardTopic('/dashboard')).toBe('summary');
  });

  it('parses byte sizes accurately for disk bar proportions', () => {
    expect(parseByteSize('2 GiB')).toBe(2 * 1024 ** 3);
    expect(parseByteSize('500 MB')).toBe(500e6);
    expect(parseByteSize('12.5 KiB')).toBe(12.5 * 1024);
    expect(parseByteSize('unknown')).toBeNull();
  });

  it('renders clickable summary overview cards and emits topicSelected when clicked', () => {
    TestBed.configureTestingModule({
      imports: [DashboardReportComponent, RouterTestingModule]
    });
    const fixture = TestBed.createComponent(DashboardReportComponent);
    const selected: string[] = [];
    fixture.componentInstance.topicSelected.subscribe(t => selected.push(t));
    fixture.componentInstance.topic = 'summary';
    fixture.componentInstance.command = '/dashboard summary';
    fixture.componentInstance.text = [
      'Judge: 12 checks across 2 sessions; 1 flagged',
      'Tools: 84 calls across 2 sessions; 0 errors',
      'Tests: 3 modules; 100% passing',
      'Disk: 120.5 GiB free of 500.0 GiB'
    ].join('\n');
    fixture.componentInstance.ngOnChanges();
    fixture.detectChanges();

    const cards = fixture.nativeElement.querySelectorAll('[data-testid="dash-summary-grid"] .dr-summary-card');
    expect(cards.length).toBe(4);
    (cards[2] as HTMLButtonElement).click();
    expect(selected).toEqual(['tests']);
  });

  it('renders /dashboard tokens with KPIs, token mix split bar, ranked model bars, and subagent table', () => {
    const text = [
      'Project token usage · /repo · 2026-11-24 00:00 → 2026-12-01 00:00 (UTC)',
      '  Total 1,500,000 tokens (1.5M) · in 200K · out 100K · cache read 1.1M · cache write 100K · 42 requests across 3 chats and 2 subagent runs',
      '  Cost $4.25 · input $0.60 · output $1.50 · cache read $1.65 · cache write $0.50',
      '  By model: claude-sonnet 1.0M $3.00 (66.7%) · gemini-pro 500K $1.25 (33.3%)',
      '',
      'Subagents · 2 runs · 300K tokens (20.0% of total) · model time 45s',
      '  RUN                        AGENT          MODEL                  REQ    INPUT   OUTPUT  CACHE R  CACHE W    TOTAL MODEL TIME       SPAN      COST  PARENT',
      '  sub-1                      coder          claude-sonnet           10      50K      20K     130K       0K     200K        30s        40s     $0.80  sess-1'
    ].join('\n');

    const model = buildDashboardModel('tokens', text, { topic: 'tokens' });
    expect(model.kpis.some(k => k.label === 'Total Tokens' && k.value === '1.5M')).toBeTrue();
    expect(model.kpis.some(k => k.label === 'Estimated Cost' && k.value === '$4.25')).toBeTrue();
    expect(model.split?.parts.length).toBe(4);
    expect(model.bars.length).toBe(1);
    expect(model.bars[0].bars.map(b => b.label)).toEqual(['claude-sonnet', 'gemini-pro']);
    expect(model.tables.length).toBe(1);
    expect(model.tables[0].rows[0].cells[0]).toBe('sub-1');
  });

  it('renders /dashboard timeline tokens as vertical column chart + per-model table', () => {
    const text = [
      'Token usage · project /repo · 2026-11-28 00:00 → 2026-12-01 00:00 (UTC) · by day',
      'Coverage: 50 requests across 4 chats',
      '  Cost $6.10 · input $1.10 · output $5.00',
      '',
      'Timeline (total = input + output + cache read + cache write)',
      '  2026-11-29 Sun   ████████████               400K  in 100K · out 50K · cache 250K · 15 req · $1.80',
      '  2026-11-30 Mon   ████████████████████████   800K  in 200K · out 100K · cache 500K · 35 req · $4.30',
      '',
      'By model',
      '  MODEL            PROVIDER    REQ  SESSIONS   INPUT  OUTPUT  CACHE R  CACHE W   TOTAL    COST  SHARE',
      '  gemini-pro       google       50         4    300K    150K     600K     150K    1.2M   $6.10   100.0%',
      '  TOTAL                         50         4    300K    150K     600K     150K    1.2M   $6.10    100%'
    ].join('\n');

    const model = buildDashboardModel('timeline', text, { topic: 'timeline', mode: 'tokens' });
    expect(model.columns?.bars.length).toBe(2);
    expect(model.columns?.peak.label).toBe('2026-11-30 Mon');
    expect(model.tables.length).toBe(1);
    expect(model.tables[0].rows.some(r => r.total)).toBeTrue();
  });

  it('parses real TokenUsageTimelineReport Per model table with single-space gaps and trailing Filters line', () => {
    const text = [
      'Token usage · project /repo · 2026-12-22 19:44 → 2026-12-29 19:44 (Asia/Tokyo) · by day',
      'Coverage: 10108 requests across 104 chats (68 session journals scanned).',
      '  Cost $2,356.72 · uncached input $604.21 · new context written $0.00 · carried context re-read $1,262.12 · output $490.39',
      '',
      'Timeline (total = input + output + cache read + cache write)',
      '  2026-12-26 Sat   ████████████████████████  1910.0M  in 39.8M · out 7.2M · cache 1863.0M · 1999 req · $507.39',
      '  2026-12-29 Tue   ████████                   604.9M  in 18.2M · out 2.3M · cache 584.4M · 701 req · $176.85',
      '',
      'Per model (all chats in this project)',
      '  MODEL              PROVIDER        REQ CHATS     INPUT    OUTPUT   CACHE R   CACHE W     TOTAL       COST  SHARE',
      '  gemini-4-neon-high gemini        10108   104    201.4M     32.7M   8414.1M         0   8648.2M  $2,356.72 100.0%',
      '  TOTAL                            10108   104    201.4M     32.7M   8414.1M         0   8648.2M  $2,356.72   100%',
      'Filters: /dashboard-timeline tokens [from:ISO to:ISO | last N hours|days|weeks] (default: last 7 days)'
    ].join('\n');

    const model = buildDashboardModel('timeline', text, { topic: 'timeline', mode: 'tokens' });
    expect(model.columns?.bars.length).toBe(2);
    expect(model.kpis.some(k => k.label === 'Total Tokens' && k.value === '8648.2M')).toBeTrue();
    expect(model.kpis.some(k => k.label === 'Requests' && k.value === '10108')).toBeTrue();
    expect(model.kpis.some(k => k.label === 'Cost' && k.value === '$2,356.72')).toBeTrue();
    expect(model.bars.length).toBe(1);
    expect(model.bars[0].bars[0].label).toBe('gemini-4-neon-high');
    expect(model.tables.length).toBe(1);
    expect(model.tables[0].columns).toEqual([
      'MODEL', 'PROVIDER', 'REQ', 'CHATS', 'INPUT', 'OUTPUT', 'CACHE R', 'CACHE W', 'TOTAL', 'COST', 'SHARE'
    ]);
    expect(model.tables[0].rows.length).toBe(2);
    expect(model.tables[0].rows[0].cells).toEqual([
      'gemini-4-neon-high', 'gemini', '10108', '104', '201.4M', '32.7M', '8414.1M', '0', '8648.2M', '$2,356.72', '100.0%'
    ]);
    expect(model.tables[0].rows[1].total).toBeTrue();
  });

  it('renders session activity timeline rows cleanly', () => {
    const text = [
      'Timeline · sess-42 · journal coverage: complete',
      '2026-12-01T10:12:00Z · lead · tool_call · ok · tool=read · durationMs=42 · id:evt-1',
      '2026-12-01T10:13:00Z · lead · judge · blocked · phase=JUDGE_TOOL · id:evt-2'
    ].join('\n');
    const model = buildDashboardModel('timeline', text, { topic: 'timeline' });
    expect(model.timelineEvents.length).toBe(2);
    expect(model.timelineEvents[0].actor).toBe('lead');
    expect(model.timelineEvents[0].eventId).toBe('evt-1');
    expect(model.timelineEvents[1].tone).toBe('error');
  });

  it('renders /dashboard disk with storage meter and ranked directory bars', () => {
    const data = {
      topic: 'disk',
      storage: {
        ok: true,
        kompileHomeFormatted: '4.2 GiB',
        managedCachesFormatted: '3.1 GiB',
        filesystem: {
          storeName: '/dev/nvme0n1',
          totalBytes: 500 * 1024 ** 3,
          usableBytes: 125 * 1024 ** 3,
          totalFormatted: '500.0 GiB',
          usableFormatted: '125.0 GiB'
        },
        topDirectories: [
          { name: 'cache', sizeBytes: 3 * 1024 ** 3, sizeFormatted: '3.0 GiB', percentOfHome: 71.4 },
          { name: 'conversations', sizeBytes: 1.2 * 1024 ** 3, sizeFormatted: '1.2 GiB', percentOfHome: 28.6 }
        ]
      }
    };
    const model = buildDashboardModel('disk', 'Disk: 125.0 GiB free of 500.0 GiB', data);
    expect(model.storageMeter?.usedPercent).toBe(75);
    expect(model.bars[0].bars.map(b => b.label)).toEqual(['cache', 'conversations']);
  });

  it('renders /dashboard processes and /dashboard tasks from structured data', () => {
    const procModel = buildDashboardModel('processes', '', {
      topic: 'processes',
      processesReport: {
        ok: true,
        summary: { totalProcesses: 2, runningProcesses: 1, completedProcesses: 1, failedProcesses: 0, killedProcesses: 0, activeAgents: 1, registeredInstances: 1 },
        processes: [{ id: 'proc-1', kind: 'command', state: 'RUNNING', pid: 4321, alive: true, durationMs: 5200, description: 'mvn test' }],
        agents: [],
        instances: []
      }
    });
    expect(procModel.processes?.rows.length).toBe(1);
    expect(procModel.processes?.rows[0].duration).toBe('5s');

    const taskModel = buildDashboardModel('tasks', '', {
      topic: 'tasks',
      counts: { total: 2, pending: 1, inProgress: 0, completed: 1, cancelled: 0 },
      items: [
        { id: '1', subject: 'Ship dashboard', status: 'completed', priority: 'high' },
        { id: '2', subject: 'Verify tests', status: 'pending', priority: 'medium' }
      ],
      subagentRuns: [{ taskId: 'sub-1', agentName: 'reviewer', status: 'completed', totalTokens: 12000, costUsd: 0.12 }]
    });
    expect(taskModel.tasks?.total).toBe(2);
    expect(taskModel.tasks?.subagentRuns.length).toBe(1);
  });

  it('toggles between Visual and Raw CLI text views', () => {
    TestBed.configureTestingModule({
      imports: [DashboardReportComponent, RouterTestingModule]
    });
    const fixture = TestBed.createComponent(DashboardReportComponent);
    fixture.componentInstance.topic = 'tests';
    fixture.componentInstance.command = '/dashboard tests';
    fixture.componentInstance.text = [
      'Tests: 2 modules; 100% passing',
      '',
      'module       latest   tests    took',
      'kompile-cli  pass     42/42    12s'
    ].join('\n');
    fixture.componentInstance.ngOnChanges();
    fixture.detectChanges();

    expect(fixture.nativeElement.querySelector('[data-testid="dash-table"]')).not.toBeNull();
    expect(fixture.nativeElement.querySelector('[data-testid="dashboard-raw-text"]')).toBeNull();

    (fixture.nativeElement.querySelector('[data-testid="dashboard-view-raw"]') as HTMLButtonElement).click();
    fixture.detectChanges();

    expect(fixture.nativeElement.querySelector('[data-testid="dashboard-raw-text"]')?.textContent).toContain('kompile-cli');
  });
});

/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
import { ChangeDetectionStrategy, Component, EventEmitter, Input, OnChanges, Output } from '@angular/core';
import { CommonModule } from '@angular/common';
import { RouterModule } from '@angular/router';
import { ToolCallChartComponent } from '@shared/components/tool-call-chart/tool-call-chart.component';
import { ToolCallChart } from '@shared/models/api-models';
import { ToolUsageReport } from '@shared/services/local-agent-chat.service';
import { ToolUsageDetailsComponent } from '../tool-usage-details/tool-usage-details.component';
import { formatShare, parseAmount } from '../cost-report/cost-report.component';

const VIEW_KEY = 'kompile.dashboardReport.view';
const BAR_ROOM = 76;
const MAX_BARS = 14;

const DASHBOARD_CONTROLS = new Set(['refresh', 'reload', 'show', 'on', 'hide', 'off', 'status']);
const DASHBOARD_TOPICS = new Set([
  'summary', 'tokens', 'tasks', 'processes', 'tools', 'judge',
  'tests', 'disk', 'messages', 'crawl', 'graph', 'timeline'
]);

/** Categorical color slots matching CostReportComponent so token splits keep one hue everywhere. */
const TOKEN_SLOTS: Record<string, number> = {
  'input': 1, 'in': 1,
  'output': 2, 'out': 2,
  'cache read': 3, 'cache r': 3,
  'cache write': 4, 'cache w': 4
};

export type Tone = 'ok' | 'info' | 'warn' | 'error' | 'muted';

export interface DashboardKpi {
  label: string;
  value: string;
  detail?: string;
  tone?: Tone;
}

export interface DashboardSummaryCard {
  topic: string;
  label: string;
  headline: string;
  tone: Tone;
}

export interface DashboardBar {
  label: string;
  value: number;
  display: string;
  detail?: string;
}

export interface DashboardSplitPart {
  label: string;
  value: number;
  display: string;
  share: number;
  slot: number;
}

export interface DashboardTable {
  heading?: string;
  columns: string[];
  numericColumns: boolean[];
  rows: { cells: string[]; total?: boolean }[];
}

export interface DashboardTaskItem {
  id: string;
  subject: string;
  status: string;
  priority: string;
  sessionId?: string;
  updatedAt?: string;
}

export interface DashboardSubagentRun {
  taskId: string;
  agentName: string;
  model?: string;
  status: string;
  ran?: string;
  modelTime?: string;
  requests?: number;
  inputTokens?: number;
  outputTokens?: number;
  totalTokens?: number;
  costUsd?: number | null;
  parentSessionId?: string;
}

export interface DashboardProcessRow {
  id: string;
  kind: string;
  state: string;
  pid?: number;
  alive?: boolean;
  duration?: string;
  description: string;
  sessionId?: string;
}

export interface DashboardTimelineEvent {
  timestamp: string;
  actor: string;
  eventType: string;
  outcome: string;
  tone: Tone;
  details: string[];
  eventId: string;
}

export interface DashboardStorageMeter {
  label: string;
  usedPercent: number;
  freeText: string;
  totalText: string;
  usedText?: string;
  mount?: string;
}

export interface DashboardViewModel {
  topic: string;
  headline?: string;
  scope?: string;
  kpis: DashboardKpi[];
  warnings: string[];
  coverage: string[];
  summaryCards: DashboardSummaryCard[];
  storageMeter?: DashboardStorageMeter;
  split?: { caption: string; parts: DashboardSplitPart[] };
  columns?: { caption: string; bars: DashboardBar[]; max: number; peak: DashboardBar };
  bars: { caption: string; bars: DashboardBar[]; max: number; folded: number }[];
  tables: DashboardTable[];
  tasks?: {
    total: number;
    pending: number;
    inProgress: number;
    completed: number;
    cancelled: number;
    items: DashboardTaskItem[];
    subagentRuns: DashboardSubagentRun[];
  };
  processes?: {
    summary: DashboardKpi[];
    rows: DashboardProcessRow[];
    agents: { name: string; type: string; pid: number; alive: boolean; task: string }[];
    instances: { name: string; type: string; port: number; pid: number; alive: boolean; url: string }[];
  };
  timelineEvents: DashboardTimelineEvent[];
  notes: string[];
  chart?: ToolCallChart | null;
  usage?: ToolUsageReport | null;
  hasVisualContent: boolean;
}

/** True for a /dashboard, /dashboard-<topic>, or /timeline report command (excluding terminal panel controls). */
export function isDashboardCommand(command: string | null | undefined): boolean {
  const trimmed = (command ?? '').trim();
  if (!trimmed) return false;
  if (/^\/timeline(\s|$)/i.test(trimmed)) return true;
  const alias = /^\/dashboard-([a-z]+)(\s|$)/i.exec(trimmed);
  if (alias) return DASHBOARD_TOPICS.has(alias[1].toLowerCase());
  const base = /^\/dashboard(?:\s+(\S+))?/i.exec(trimmed);
  if (!base) return false;
  const firstArg = (base[1] ?? '').toLowerCase();
  return !firstArg || !DASHBOARD_CONTROLS.has(firstArg);
}

/** Infers the canonical dashboard topic from explicit topic, structured data, or CLI command string. */
export function inferDashboardTopic(
  command?: string | null,
  data?: Record<string, unknown> | null,
  explicitTopic?: string | null
): string {
  const fromExplicit = (explicitTopic ?? '').trim().toLowerCase();
  if (DASHBOARD_TOPICS.has(fromExplicit)) return fromExplicit;
  const fromData = typeof data?.['topic'] === 'string' ? data['topic'].trim().toLowerCase() : '';
  if (DASHBOARD_TOPICS.has(fromData)) return fromData;
  const trimmed = (command ?? '').trim();
  if (/^\/timeline(\s|$)/i.test(trimmed)) return 'timeline';
  const alias = /^\/dashboard-([a-z]+)/i.exec(trimmed);
  if (alias && DASHBOARD_TOPICS.has(alias[1].toLowerCase())) return alias[1].toLowerCase();
  const collapsed = /^\/dashboard\s+([a-z]+)/i.exec(trimmed);
  if (collapsed && DASHBOARD_TOPICS.has(collapsed[1].toLowerCase())) return collapsed[1].toLowerCase();
  return 'summary';
}

/** Parses size strings like "12.4 GB", "512 MiB", "4.2 KB", "880 B" into bytes for proportional bar sizing. */
export function parseByteSize(text: string | null | undefined): number | null {
  const m = /^([0-9][0-9,]*(?:\.[0-9]+)?)\s*(B|KB|KiB|MB|MiB|GB|GiB|TB|TiB)$/i.exec((text ?? '').trim());
  if (!m) return null;
  const n = Number(m[1].replace(/,/g, ''));
  if (!Number.isFinite(n)) return null;
  const unit = m[2].toUpperCase();
  const mult: Record<string, number> = {
    B: 1,
    KB: 1e3, KIB: 1024,
    MB: 1e6, MIB: 1024 ** 2,
    GB: 1e9, GIB: 1024 ** 3,
    TB: 1e12, TIB: 1024 ** 4
  };
  return n * (mult[unit] ?? 1);
}

function compactCount(value: number): string {
  if (value >= 1e9) return `${(value / 1e9).toFixed(1)}B`;
  if (value >= 1e6) return `${(value / 1e6).toFixed(1)}M`;
  if (value >= 1e3) return `${(value / 1e3).toFixed(1)}K`;
  return String(Math.round(value));
}

function formatDurationMs(ms: number | null | undefined): string {
  if (ms == null || !Number.isFinite(ms) || ms < 0) return '—';
  if (ms < 1000) return `${Math.round(ms)}ms`;
  const sec = Math.floor(ms / 1000);
  if (sec < 60) return `${sec}s`;
  const min = Math.floor(sec / 60);
  const remSec = sec % 60;
  if (min < 60) return `${min}m ${remSec}s`;
  const hr = Math.floor(min / 60);
  return `${hr}h ${min % 60}m`;
}

function formatBytes(bytes: number): string {
  if (!Number.isFinite(bytes) || bytes < 0) return '—';
  if (bytes >= 1024 ** 3) return `${(bytes / (1024 ** 3)).toFixed(1)} GiB`;
  if (bytes >= 1024 ** 2) return `${(bytes / (1024 ** 2)).toFixed(1)} MiB`;
  if (bytes >= 1024) return `${(bytes / 1024).toFixed(1)} KiB`;
  return `${Math.round(bytes)} B`;
}

function inferTone(text: string): Tone {
  const lower = text.toLowerCase();
  if (/\b(fail|failed|error|errors|stopped|blocked|regress|unavailable|killed)\b/.test(lower)
      && !/\b0 (errors?|fail|failed|flagged|stopped|blocked|regressions?)\b/.test(lower)) {
    return /\b(fail|failed|error|stopped|blocked|killed)\b/.test(lower) ? 'error' : 'warn';
  }
  if (/\b(warn|flagged|interrupted|expired|pending|paused|truncated)\b/.test(lower)
      && !/\b0 (flagged|pending|expired)\b/.test(lower)) {
    return 'warn';
  }
  if (/\b(pass|passed|green|running|active|completed|100%)\b/.test(lower)) return 'ok';
  if (/\b(no |none|empty|0 )\b/.test(lower)) return 'muted';
  return 'info';
}

function isCliDiscoveryNoise(line: string): boolean {
  const t = line.trim();
  return t.startsWith('Reports: /dashboard')
    || t.startsWith('disk messages crawl graph')
    || t.startsWith('Timeline: /dashboard timeline')
    || t.startsWith('(aliases: /timeline')
    || t.startsWith('Tokens: /dashboard tokens')
    || t.startsWith('Controls: /dashboard refresh')
    || t.startsWith('Filters: session:ID')
    || t.startsWith('Filters: /dashboard-timeline')
    || t.startsWith('Ask about one topic for detail:')
    || t.startsWith('/timeline next —')
    || t.startsWith('/timeline inspect:EVENT_ID')
    || t.startsWith('All chats in this project; per-model table')
    || t.startsWith('This chat and the subagents it launched; whole project:');
}

function isCoverageLine(line: string): boolean {
  const lower = line.trim().toLowerCase();
  return lower.startsWith('coverage:')
    || lower.startsWith('totals include')
    || lower.startsWith('token coverage')
    || lower.startsWith('rows are limited')
    || lower.startsWith('[dashboard display bounded')
    || lower.startsWith('recorded by:')
    || lower.includes('insights.json')
    || lower.startsWith('tokens are each run\'s last usage report')
    || lower.startsWith('* ') && lower.includes('unpriced');
}

function rankedBars(caption: string, bars: DashboardBar[]): { caption: string; bars: DashboardBar[]; max: number; folded: number } {
  const sorted = [...bars].sort((a, b) => b.value - a.value);
  let folded = 0;
  let shown = sorted;
  if (sorted.length > MAX_BARS) {
    const tail = sorted.slice(MAX_BARS - 1);
    folded = tail.length;
    const sum = tail.reduce((acc, b) => acc + b.value, 0);
    shown = [
      ...sorted.slice(0, MAX_BARS - 1),
      { label: `Other (${folded})`, value: sum, display: compactCount(sum), detail: `${folded} smaller rows` }
    ];
  }
  return { caption, bars: shown, max: Math.max(...shown.map(b => b.value), 0), folded };
}

const MULTI_WORD_HEADERS: ReadonlySet<string> = new Set(['CACHE R', 'CACHE W', 'MODEL TIME']);

/**
 * Parses right-aligned uppercase CLI tables (e.g. TokenUsageTimelineReport's "Per model" / "Subagents")
 * by exact header column positions so single-space gaps between wide values never merge adjacent cells.
 */
function tryParseFixedWidthTable(nonEmpty: string[], heading?: string): DashboardTable | null {
  const headerLine = nonEmpty[0];
  const rawTokens = [...headerLine.matchAll(/\S+/g)].map(m => ({
    text: m[0],
    start: m.index!,
    end: m.index! + m[0].length
  }));
  const cols: { text: string; start: number; end: number }[] = [];
  for (let k = 0; k < rawTokens.length; k++) {
    const cur = rawTokens[k];
    const next = rawTokens[k + 1];
    if (next && next.start - cur.end === 1 && MULTI_WORD_HEADERS.has(`${cur.text} ${next.text}`)) {
      cols.push({ text: `${cur.text} ${next.text}`, start: cur.start, end: next.end });
      k++;
    } else {
      cols.push(cur);
    }
  }
  const reqIdx = cols.findIndex(c => c.text === 'REQ');
  if (reqIdx < 1 || !cols.some(c => c.text === 'TOTAL')) return null;
  if (!cols.every(c => !/[a-z]/.test(c.text))) return null;

  const rows: { cells: string[]; total?: boolean }[] = [];
  for (let i = 1; i < nonEmpty.length; i++) {
    const line = nonEmpty[i];
    if (/^\s*(\+\d+\s+|\*\s+)/.test(line)) continue;
    for (let k = reqIdx; k < cols.length - 1; k++) {
      if (line[cols[k].end] !== undefined && line[cols[k].end] !== ' ') return null;
    }
    const cells: string[] = [];
    for (let k = 0; k < reqIdx - 1; k++) {
      cells.push(line.slice(cols[k].start, cols[k + 1].start).trim());
    }
    const reqSpan = line.slice(cols[reqIdx - 1].start, cols[reqIdx].end).trimEnd();
    const reqMatch = /^(.*?)(?:^|\s)(\S+)$/.exec(reqSpan);
    if (!reqMatch) return null;
    cells.push(reqMatch[1].trim(), reqMatch[2].trim());
    for (let k = reqIdx + 1; k < cols.length; k++) {
      const start = cols[k - 1].end;
      const end = k === cols.length - 1 ? undefined : cols[k].end;
      cells.push(line.slice(start, end).trim());
    }
    if (cells.every(c => !c)) continue;
    rows.push({
      cells,
      total: cells[0].toUpperCase() === 'TOTAL'
    });
  }
  if (!rows.length) return null;
  const headerCells = cols.map(c => c.text);
  const numericColumns = headerCells.map((_, idx) => {
    if (idx === 0) return false;
    const sample = rows.filter(r => !r.total && r.cells[idx] && r.cells[idx] !== '-');
    if (!sample.length) return false;
    const numericCount = sample.filter(r =>
      /^[\$~]?[0-9][0-9,.:]*[kKMB%s]?(\s*(ms|s|m|h|B|KB|KiB|MB|MiB|GB|GiB|TB|TiB|\/[0-9,]+))?\*?$/i.test(r.cells[idx])
    ).length;
    return numericCount >= Math.ceil(sample.length * 0.6);
  });
  return { heading, columns: headerCells, numericColumns, rows };
}

/** Parses 2+-space-separated TextTable or fixed-column CLI tables from contiguous lines. */
function tryParseAlignedTable(lines: string[], heading?: string): DashboardTable | null {
  const nonEmpty = lines.map(l => l.replace(/\s+$/, '')).filter(l => l.trim().length > 0);
  if (nonEmpty.length < 2) return null;
  const fixed = tryParseFixedWidthTable(nonEmpty, heading);
  if (fixed) return fixed;
  const splitCells = (line: string) => line.trim().split(/\s{2,}/);
  const headerCells = splitCells(nonEmpty[0]);
  if (headerCells.length < 2 || headerCells.length > 14) return null;
  // Reject prose sentences mistaken for headers.
  if (headerCells.some(c => c.length > 26 || /[.!?:]$/.test(c))) return null;
  const rows: { cells: string[]; total?: boolean }[] = [];
  for (let i = 1; i < nonEmpty.length; i++) {
    const line = nonEmpty[i];
    if (/^\s*(\+\d+\s+|\*\s+)/.test(line)) continue;
    const cells = splitCells(line);
    if (cells.length < 2) return null;
    // Allow minor column drift only when cells match header count (or header count - 1 for blank cells like TOTAL provider).
    if (cells.length > headerCells.length + 1) return null;
    const normalized = [...cells];
    if (normalized.length === headerCells.length - 1 && normalized[0] === 'TOTAL') {
      normalized.splice(1, 0, '');
    }
    while (normalized.length < headerCells.length) normalized.push('');
    rows.push({
      cells: normalized.slice(0, headerCells.length),
      total: normalized[0].toUpperCase() === 'TOTAL'
    });
  }
  if (!rows.length) return null;
  const numericColumns = headerCells.map((_, idx) => {
    if (idx === 0) return false;
    const sample = rows.filter(r => !r.total && r.cells[idx] && r.cells[idx] !== '-');
    if (!sample.length) return false;
    const numericCount = sample.filter(r =>
      /^[\$~]?[0-9][0-9,.:]*[kKMB%s]?(\s*(ms|s|m|h|B|KB|KiB|MB|MiB|GB|GiB|TB|TiB|\/[0-9,]+))?\*?$/i.test(r.cells[idx])
    ).length;
    return numericCount >= Math.ceil(sample.length * 0.6);
  });
  return { heading, columns: headerCells, numericColumns, rows };
}

/** Builds the structured DashboardViewModel from optional backend `data` plus CLI `text`. */
export function buildDashboardModel(
  topic: string,
  text: string | null | undefined,
  data?: Record<string, unknown> | null
): DashboardViewModel {
  const model: DashboardViewModel = {
    topic,
    kpis: [],
    warnings: [],
    coverage: [],
    summaryCards: [],
    bars: [],
    tables: [],
    timelineEvents: [],
    notes: [],
    chart: (data?.['chart'] as ToolCallChart | null | undefined) ?? null,
    usage: (data?.['usage'] as ToolUsageReport | null | undefined) ?? null,
    hasVisualContent: false
  };

  if (typeof data?.['headline'] === 'string' && data['headline'].trim()) {
    model.headline = data['headline'].trim();
  }
  if (typeof data?.['scope'] === 'string' && data['scope'].trim()) {
    model.scope = data['scope'].trim();
  }

  // 1. Structured summary cards from backend
  if (Array.isArray(data?.['summaryCards'])) {
    for (const raw of data['summaryCards']) {
      if (!raw || typeof raw !== 'object') continue;
      const card = raw as Record<string, unknown>;
      if (typeof card['topic'] === 'string' && typeof card['headline'] === 'string') {
        model.summaryCards.push({
          topic: card['topic'],
          label: typeof card['label'] === 'string' ? card['label'] : card['topic'],
          headline: card['headline'],
          tone: inferTone(card['headline'])
        });
      }
    }
  }

  // 2. Structured processes report (from HarnessProcessesWebService)
  if (data?.['processesReport'] && typeof data['processesReport'] === 'object') {
    hydrateProcesses(model, data['processesReport'] as Record<string, unknown>);
  }

  // 3. Structured storage overview (from HarnessStorageWebService)
  if (data?.['storage'] && typeof data['storage'] === 'object') {
    hydrateStorage(model, data['storage'] as Record<string, unknown>);
  }

  // 4. Structured tasks & subagent runs
  if (topic === 'tasks' && (Array.isArray(data?.['items']) || Array.isArray(data?.['subagentRuns']) || data?.['counts'])) {
    hydrateTasks(model, data as Record<string, unknown>);
  }

  // 5. Parse CLI text (always runs to capture tokens/timeline/table/disk/summary/metrics even when `data` is absent)
  const rawBody = (text ?? '').replace(/\r/g, '').trim();
  if (rawBody) {
    parseCliText(model, rawBody);
  }

  model.hasVisualContent = Boolean(
    model.summaryCards.length
    || model.kpis.length
    || model.storageMeter
    || model.split
    || model.columns
    || model.bars.length
    || model.tables.length
    || model.tasks
    || model.processes
    || model.timelineEvents.length
    || model.chart
    || model.usage
  );

  return model;
}

function hydrateProcesses(model: DashboardViewModel, report: Record<string, unknown>): void {
  const s = (report['summary'] ?? {}) as Record<string, unknown>;
  const num = (k: string) => Number(s[k] ?? 0);
  const summary: DashboardKpi[] = [
    { label: 'Total', value: String(num('totalProcesses')), tone: 'info' },
    { label: 'Running', value: String(num('runningProcesses')), tone: num('runningProcesses') > 0 ? 'ok' : 'muted' },
    { label: 'Completed', value: String(num('completedProcesses')), tone: 'muted' },
    { label: 'Failed', value: String(num('failedProcesses')), tone: num('failedProcesses') > 0 ? 'error' : 'muted' },
    { label: 'Killed', value: String(num('killedProcesses')), tone: num('killedProcesses') > 0 ? 'warn' : 'muted' },
    { label: 'Active Agents', value: String(num('activeAgents')), tone: num('activeAgents') > 0 ? 'info' : 'muted' },
    { label: 'Instances', value: String(num('registeredInstances')), tone: 'muted' }
  ];
  const rows: DashboardProcessRow[] = Array.isArray(report['processes'])
    ? (report['processes'] as Record<string, unknown>[]).map(p => ({
        id: String(p['id'] ?? '-'),
        kind: String(p['kind'] ?? 'command'),
        state: String(p['state'] ?? 'UNKNOWN'),
        pid: typeof p['pid'] === 'number' && p['pid'] > 0 ? p['pid'] : undefined,
        alive: Boolean(p['alive']),
        duration: typeof p['durationMs'] === 'number' ? formatDurationMs(p['durationMs']) : undefined,
        description: String(p['description'] || p['command'] || '-'),
        sessionId: typeof p['sessionId'] === 'string' ? p['sessionId'] : undefined
      }))
    : [];
  const agents = Array.isArray(report['agents'])
    ? (report['agents'] as Record<string, unknown>[]).map(a => ({
        name: String(a['agentName'] || a['roleName'] || a['sessionId'] || '-'),
        type: String(a['agentType'] || 'agent'),
        pid: Number(a['pid'] ?? 0),
        alive: Boolean(a['alive']),
        task: String(a['task'] || '-')
      }))
    : [];
  const instances = Array.isArray(report['instances'])
    ? (report['instances'] as Record<string, unknown>[]).map(inst => ({
        name: String(inst['name'] || '-'),
        type: String(inst['type'] || '-'),
        port: Number(inst['port'] ?? 0),
        pid: Number(inst['pid'] ?? 0),
        alive: Boolean(inst['alive']),
        url: String(inst['url'] || '')
      }))
    : [];
  model.processes = { summary, rows, agents, instances };
  if (!model.headline) {
    model.headline = `${num('runningProcesses')} running · ${num('totalProcesses')} total processes · ${num('activeAgents')} active agents`;
  }
}

function hydrateStorage(model: DashboardViewModel, storage: Record<string, unknown>): void {
  const fs = storage['filesystem'] as Record<string, unknown> | undefined;
  if (fs && typeof fs['totalBytes'] === 'number' && fs['totalBytes'] > 0) {
    const total = Number(fs['totalBytes']);
    const usable = Number(fs['usableBytes'] ?? 0);
    const used = Math.max(0, total - usable);
    const usedPct = Math.min(100, Math.max(0, Math.round((used / total) * 1000) / 10));
    model.storageMeter = {
      label: 'Filesystem space',
      usedPercent: usedPct,
      freeText: String(fs['usableFormatted'] || formatBytes(usable)),
      totalText: String(fs['totalFormatted'] || formatBytes(total)),
      usedText: formatBytes(used),
      mount: typeof fs['storeName'] === 'string' ? fs['storeName'] : undefined
    };
  }
  const kompileHomeFormatted = typeof storage['kompileHomeFormatted'] === 'string' ? storage['kompileHomeFormatted'] : undefined;
  const managedCachesFormatted = typeof storage['managedCachesFormatted'] === 'string' ? storage['managedCachesFormatted'] : undefined;
  if (kompileHomeFormatted) {
    model.kpis.push({ label: '~/.kompile', value: kompileHomeFormatted, tone: 'info' });
  }
  if (managedCachesFormatted) {
    model.kpis.push({ label: 'Managed caches', value: managedCachesFormatted, tone: 'muted' });
  }
  if (Array.isArray(storage['topDirectories']) && storage['topDirectories'].length) {
    const dirs: DashboardBar[] = [];
    for (const raw of storage['topDirectories'] as Record<string, unknown>[]) {
      const sizeBytes = Number(raw['sizeBytes'] ?? 0);
      if (sizeBytes <= 0) continue;
      dirs.push({
        label: String(raw['name'] ?? raw['relativePath'] ?? '-'),
        value: sizeBytes,
        display: String(raw['sizeFormatted'] || formatBytes(sizeBytes)),
        detail: typeof raw['percentOfHome'] === 'number' ? `${Number(raw['percentOfHome']).toFixed(1)}% of home` : undefined
      });
    }
    if (dirs.length) model.bars.push(rankedBars('~/.kompile by directory', dirs));
  }
  if (Array.isArray(storage['managedCaches']) && storage['managedCaches'].length) {
    const caches: DashboardBar[] = [];
    for (const raw of storage['managedCaches'] as Record<string, unknown>[]) {
      const sizeBytes = Number(raw['sizeBytes'] ?? 0);
      if (sizeBytes <= 0) continue;
      caches.push({
        label: String(raw['label'] || raw['id'] || '-'),
        value: sizeBytes,
        display: String(raw['sizeFormatted'] || formatBytes(sizeBytes)),
        detail: typeof raw['scope'] === 'string' ? raw['scope'] : undefined
      });
    }
    if (caches.length) model.bars.push(rankedBars('Managed caches', caches));
  }
}

function hydrateTasks(model: DashboardViewModel, data: Record<string, unknown>): void {
  const counts = (data['counts'] ?? {}) as Record<string, unknown>;
  const items: DashboardTaskItem[] = Array.isArray(data['items'])
    ? (data['items'] as Record<string, unknown>[]).map(it => ({
        id: String(it['id'] ?? ''),
        subject: String(it['subject'] ?? ''),
        status: String(it['status'] ?? 'pending'),
        priority: String(it['priority'] ?? 'medium'),
        sessionId: typeof it['sessionId'] === 'string' ? it['sessionId'] : undefined,
        updatedAt: typeof it['updatedAt'] === 'string' ? it['updatedAt'] : undefined
      }))
    : [];
  const subagentRuns: DashboardSubagentRun[] = Array.isArray(data['subagentRuns'])
    ? (data['subagentRuns'] as Record<string, unknown>[]).map(r => ({
        taskId: String(r['taskId'] ?? r['id'] ?? '-'),
        agentName: String(r['agentName'] ?? r['label'] ?? '-'),
        model: typeof r['model'] === 'string' && r['model'] ? r['model'] : undefined,
        status: String(r['status'] ?? 'recorded'),
        ran: typeof r['ran'] === 'string' ? r['ran'] : undefined,
        modelTime: typeof r['activeMs'] === 'number' && r['activeMs'] > 0 ? formatDurationMs(r['activeMs']) : undefined,
        requests: typeof r['requests'] === 'number' ? r['requests'] : undefined,
        inputTokens: typeof r['inputTokens'] === 'number' ? r['inputTokens'] : undefined,
        outputTokens: typeof r['outputTokens'] === 'number' ? r['outputTokens'] : undefined,
        totalTokens: typeof r['totalTokens'] === 'number' ? r['totalTokens'] : undefined,
        costUsd: typeof r['costUsd'] === 'number' ? r['costUsd'] : null,
        parentSessionId: typeof r['parentSessionId'] === 'string' ? r['parentSessionId'] : undefined
      }))
    : [];
  const total = typeof counts['total'] === 'number' ? counts['total'] : items.length;
  const pending = typeof counts['pending'] === 'number' ? counts['pending'] : items.filter(i => i.status === 'pending').length;
  const inProgress = typeof counts['inProgress'] === 'number' ? counts['inProgress'] : items.filter(i => i.status === 'in_progress').length;
  const completed = typeof counts['completed'] === 'number' ? counts['completed'] : items.filter(i => i.status === 'completed').length;
  const cancelled = typeof counts['cancelled'] === 'number' ? counts['cancelled'] : items.filter(i => i.status === 'cancelled').length;
  model.tasks = { total, pending, inProgress, completed, cancelled, items, subagentRuns };
  if (!model.headline) {
    model.headline = `${total} tasks (${inProgress} in progress, ${pending} pending, ${completed} completed) · ${subagentRuns.length} subagent runs`;
  }
}

function parseCliText(model: DashboardViewModel, rawBody: string): void {
  const rawLines = rawBody.split('\n');
  const contentLines: string[] = [];

  for (const line of rawLines) {
    const trimmed = line.trim();
    if (!trimmed) {
      contentLines.push('');
      continue;
    }
    if (isCliDiscoveryNoise(line)) continue;
    if (trimmed.startsWith('Scope:')) {
      if (!model.scope) model.scope = trimmed.slice('Scope:'.length).trim();
      continue;
    }
    if (trimmed.startsWith('! ') || trimmed.startsWith('Warning:')) {
      model.warnings.push(trimmed.replace(/^!\s+/, '').replace(/^Warning:\s*/i, ''));
      continue;
    }
    if (isCoverageLine(line)) {
      model.coverage.push(trimmed);
      continue;
    }
    contentLines.push(line);
  }

  // Skip redundant CLI table parsing when structured processes or tasks already hydrated everything
  if (model.processes) return;

  // Topic: summary (parse overview lines if not already hydrated from data.summaryCards)
  if (model.topic === 'summary' && !model.summaryCards.length) {
    for (const line of contentLines) {
      const m = /^(Judge|Tools?|Tests?|Disk|Messages?|Crawls?|Graphs?)(?:,\s*[^:]+)?:\s*(.+)$/i.exec(line.trim());
      if (m) {
        const key = m[1].toLowerCase();
        const mapped = key.startsWith('tool') ? 'tools'
          : key.startsWith('test') ? 'tests'
          : key.startsWith('message') ? 'messages'
          : key.startsWith('crawl') ? 'crawl'
          : key.startsWith('graph') ? 'graph'
          : key;
        model.summaryCards.push({
          topic: mapped,
          label: m[1],
          headline: m[2].trim(),
          tone: inferTone(m[2])
        });
      }
    }
    if (model.summaryCards.length) {
      if (!model.headline) model.headline = `Overview across ${model.summaryCards.length} dashboard topics`;
      return;
    }
  }

  // Topic: tokens (parse TokenUsageTimelineReport.projectTotals + subagent table)
  if (model.topic === 'tokens') {
    parseTokensText(model, contentLines);
    return;
  }

  // Topic: timeline (detect token timeline vs session activity journal)
  if (model.topic === 'timeline') {
    if (contentLines.some(l => l.trim().startsWith('Timeline (total =') || l.trim().startsWith('Token usage ·'))) {
      parseTokenTimelineText(model, contentLines);
      return;
    }
    parseSessionTimelineText(model, contentLines);
    return;
  }

  // Topic: disk (parse free space + directory size bars if storageService wasn't present)
  if (model.topic === 'disk') {
    parseDiskText(model, contentLines);
    return;
  }

  // Topic: tasks (fallback text parser when structured data wasn't provided, e.g. historical chat bubble)
  if (model.topic === 'tasks') {
    if (!model.tasks) parseTasksText(model, contentLines);
    return;
  }

  // General structured parser for tools, judge, tests, messages, crawl, graph, processes fallback
  parseGeneralReportText(model, contentLines);
}

function parseTokensText(model: DashboardViewModel, lines: string[]): void {
  const modelBars: DashboardBar[] = [];
  for (let i = 0; i < lines.length; i++) {
    const t = lines[i].trim();
    if (!t) continue;
    if (t.startsWith('Project token usage ·')) {
      if (!model.headline) model.headline = t;
      continue;
    }
    // "Total 1,234,567 tokens (1.2M) · in 100K · out 20K · cache read 1.0M · cache write 114K · 42 requests across 3 chats..."
    const totalMatch = /^Total\s+([0-9,]+)\s+tokens\s+\(([^)]+)\)\s+·\s+in\s+(\S+)\s+·\s+out\s+(\S+)\s+·\s+cache read\s+(\S+)\s+·\s+cache write\s+(\S+)\s+·\s+([0-9,]+)\s+requests\s+across\s+(.+)$/.exec(t);
    if (totalMatch) {
      model.kpis.push(
        { label: 'Total Tokens', value: totalMatch[2], detail: `${totalMatch[1]} exact`, tone: 'info' },
        { label: 'Requests', value: totalMatch[7], detail: totalMatch[8], tone: 'muted' }
      );
      const partsRaw: [string, string][] = [
        ['input', totalMatch[3]],
        ['output', totalMatch[4]],
        ['cache read', totalMatch[5]],
        ['cache write', totalMatch[6]]
      ];
      const parsed = partsRaw
        .map(([label, display]) => ({ label, display, value: parseAmount(display) ?? 0 }))
        .filter(p => p.value > 0);
      const sum = parsed.reduce((acc, p) => acc + p.value, 0);
      if (parsed.length >= 2 && sum > 0) {
        model.split = {
          caption: 'Token mix',
          parts: parsed.map(p => ({ ...p, share: p.value / sum, slot: TOKEN_SLOTS[p.label] ?? 0 }))
        };
      }
      continue;
    }
    // "Cost $12.34 · input $1.00 · output $2.00 ..."
    const costMatch = /^Cost\s+(\$[0-9][0-9.,]*)\s*(?:·\s*(.+))?$/.exec(t);
    if (costMatch) {
      model.kpis.push({ label: 'Estimated Cost', value: costMatch[1], detail: costMatch[2], tone: 'ok' });
      continue;
    }
    if (t.startsWith('Cost unpriced:')) {
      model.kpis.push({ label: 'Estimated Cost', value: 'Unpriced', detail: t.slice('Cost unpriced:'.length).trim(), tone: 'muted' });
      continue;
    }
    // "By model: gemini-2.5-pro 1.0M $3.20 (80.0%) · claude-sonnet 250K $1.10 (20.0%)"
    if (t.startsWith('By model:')) {
      const segments = t.slice('By model:'.length).trim().split(/\s+·\s+/);
      for (const seg of segments) {
        const m = /^(.+?)\s+([0-9][0-9.,]*[kKMB]?)\s+(\S+)\s+\(([0-9.]+%)\)$/.exec(seg.trim());
        if (m) {
          const val = parseAmount(m[2]);
          if (val !== null) {
            modelBars.push({ label: m[1].trim(), value: val, display: m[2], detail: `${m[3]} · ${m[4]}` });
          }
        }
      }
      continue;
    }
    if (t.startsWith('Subagents ·')) {
      let j = i + 1;
      const tableLines: string[] = [];
      while (j < lines.length && lines[j].trim() !== '' && !lines[j].trim().startsWith('Tool breakdown')) {
        tableLines.push(lines[j]);
        j++;
      }
      const tbl = tryParseAlignedTable(tableLines, t);
      if (tbl) model.tables.push(tbl);
      i = j - 1;
      continue;
    }
    if (t.startsWith('Subagent session total') && t.includes('web-insights-query')) {
      continue; // Hide synthetic placeholder session counter on project-wide view.
    }
    if (t === 'Tool breakdown') {
      // If structured tool usage/chart is already attached, skip the empty fake-session CLI tail.
      if (model.usage || model.chart) break;
      continue;
    }
    if (t.startsWith('No token usage recorded')) {
      model.notes.push(t);
    }
  }
  if (modelBars.length) {
    model.bars.push(rankedBars('Tokens by model', modelBars));
  }
}

function parseTokenTimelineText(model: DashboardViewModel, lines: string[]): void {
  const timelineBars: DashboardBar[] = [];
  for (let i = 0; i < lines.length; i++) {
    const t = lines[i].trim();
    if (!t) continue;
    if (t.startsWith('Token usage ·')) {
      model.headline = t;
      continue;
    }
    const costMatch = /^Cost\s+(\$[0-9][0-9.,]*)\s*(?:·\s*(.+))?$/.exec(t);
    if (costMatch) {
      model.kpis.push({ label: 'Cost', value: costMatch[1], detail: costMatch[2], tone: 'ok' });
      continue;
    }
    if (t.startsWith('Cost unpriced:')) {
      model.kpis.push({ label: 'Cost', value: 'Unpriced', detail: t.slice('Cost unpriced:'.length).trim(), tone: 'muted' });
      continue;
    }
    // Timeline bucket row: "  2026-11-28 Sat   ████████████   12.4M  in 1.0M · out 500K · cache 10.9M · 42 req · $1.20"
    const bucketMatch = /^(\S+(?:\s+\S+)?)\s+(?:█+|·)\s+([0-9][0-9.,]*[kKMB]?)(?:\s{2,}(.+))?$/.exec(t);
    if (bucketMatch) {
      const value = parseAmount(bucketMatch[2]) ?? 0;
      timelineBars.push({
        label: bucketMatch[1].trim(),
        value,
        display: bucketMatch[2],
        detail: bucketMatch[3]?.trim()
      });
      continue;
    }
    if (t.startsWith('Per model') || t.startsWith('By model') || t.startsWith('Subagents ·')) {
      let j = i + 1;
      const tableLines: string[] = [];
      while (j < lines.length && lines[j].trim() !== '' && /^\s/.test(lines[j])) {
        if (/^\s*\*\s+/.test(lines[j])) {
          model.notes.push(lines[j].trim());
        } else {
          tableLines.push(lines[j]);
        }
        j++;
      }
      const tbl = tryParseAlignedTable(tableLines, t);
      if (tbl) {
        model.tables.push(tbl);
        // Extract total KPIs and per-model bars from the Per model / By model table
        const totalRow = tbl.rows.find(r => r.total);
        const totalIdx = tbl.columns.findIndex(c => c.toUpperCase() === 'TOTAL');
        const reqIdx = tbl.columns.findIndex(c => c.toUpperCase() === 'REQ');
        const costIdx = tbl.columns.findIndex(c => c.toUpperCase() === 'COST');
        const shareIdx = tbl.columns.findIndex(c => c.toUpperCase() === 'SHARE');
        if (totalRow && totalIdx >= 0 && !model.kpis.some(k => k.label === 'Total Tokens')) {
          model.kpis.unshift({ label: 'Total Tokens', value: totalRow.cells[totalIdx], tone: 'info' });
          if (reqIdx >= 0) model.kpis.push({ label: 'Requests', value: totalRow.cells[reqIdx], tone: 'muted' });
        }
        if ((t.startsWith('Per model') || t.startsWith('By model')) && totalIdx >= 0) {
          const modelBars: DashboardBar[] = [];
          for (const row of tbl.rows) {
            if (row.total) continue;
            const val = parseAmount(row.cells[totalIdx]);
            if (val !== null && val > 0) {
              const details = [
                reqIdx >= 0 && row.cells[reqIdx] ? `${row.cells[reqIdx]} req` : '',
                costIdx >= 0 && row.cells[costIdx] ? row.cells[costIdx] : '',
                shareIdx >= 0 && row.cells[shareIdx] ? row.cells[shareIdx] : ''
              ].filter(Boolean);
              modelBars.push({
                label: row.cells[0],
                value: val,
                display: row.cells[totalIdx],
                detail: details.join(' · ')
              });
            }
          }
          if (modelBars.length) {
            model.bars.push(rankedBars('Tokens by model', modelBars));
          }
        }
      }
      i = j - 1;
      continue;
    }
    if (t.startsWith('No token usage recorded')) {
      model.notes.push(t);
    }
  }
  const nonZero = timelineBars.filter(b => b.value > 0);
  if (timelineBars.length >= 2 && nonZero.length > 0) {
    const peak = timelineBars.reduce((best, b) => b.value > best.value ? b : best);
    model.columns = {
      caption: 'Token usage over time',
      bars: timelineBars,
      max: peak.value,
      peak
    };
  }
}

function parseSessionTimelineText(model: DashboardViewModel, lines: string[]): void {
  for (const line of lines) {
    const t = line.trim();
    if (!t) continue;
    if (t.startsWith('Timeline ·')) {
      model.headline = t;
      continue;
    }
    // "2026-12-01T10:12:00Z · lead · tool_call · ok · tool=read · durationMs=42 · id:evt-123"
    const idMatch = /\s+·\s+id:(\S+)$/.exec(t);
    if (idMatch) {
      const prefix = t.slice(0, idMatch.index);
      const parts = prefix.split(/\s+·\s+/);
      if (parts.length >= 4) {
        const outcome = parts[3];
        model.timelineEvents.push({
          timestamp: parts[0],
          actor: parts[1],
          eventType: parts[2],
          outcome,
          tone: inferTone(outcome),
          details: parts.slice(4),
          eventId: idMatch[1]
        });
        continue;
      }
    }
    model.notes.push(t);
  }
  if (model.timelineEvents.length) {
    model.kpis.push({ label: 'Events shown', value: String(model.timelineEvents.length), tone: 'info' });
  }
}

function parseDiskText(model: DashboardViewModel, lines: string[]): void {
  let currentHeading = '';
  let currentBars: DashboardBar[] = [];
  const flushBars = () => {
    if (currentBars.length && !model.bars.some(b => b.caption === (currentHeading || 'Directory sizes'))) {
      model.bars.push(rankedBars(currentHeading || 'Directory sizes', currentBars));
    }
    currentBars = [];
  };
  for (const line of lines) {
    const t = line.trim();
    if (!t) {
      flushBars();
      continue;
    }
    if (t.startsWith('Disk:') && !model.headline) {
      model.headline = t;
      continue;
    }
    // "free      120.5 GiB of 500.0 GiB (24.1% free)"
    const freeMatch = /^free\s+([0-9.,]+\s*[A-Za-z]+)\s+of\s+([0-9.,]+\s*[A-Za-z]+)\s+\(([0-9.]+)%\s+free\)$/i.exec(t);
    if (freeMatch && !model.storageMeter) {
      const freePct = Number(freeMatch[3]);
      model.storageMeter = {
        label: 'Filesystem space',
        usedPercent: Math.min(100, Math.max(0, Math.round((100 - freePct) * 10) / 10)),
        freeText: freeMatch[1],
        totalText: freeMatch[2]
      };
      continue;
    }
    if (t.endsWith(':')) {
      flushBars();
      currentHeading = t.slice(0, -1);
      continue;
    }
    // Directory row: "  cache     12.4 GiB  (45.2%)" or "  logs      420 MiB"
    const rowMatch = /^(\S.*?)\s{2,}([0-9][0-9.,]*\s*(?:B|KB|KiB|MB|MiB|GB|GiB|TB|TiB))(?:\s+(.*))?$/i.exec(t);
    if (rowMatch) {
      const bytes = parseByteSize(rowMatch[2]);
      if (bytes !== null && bytes > 0) {
        currentBars.push({
          label: rowMatch[1].trim(),
          value: bytes,
          display: rowMatch[2].trim(),
          detail: rowMatch[3]?.replace(/^\(|\)$/g, '').trim()
        });
        continue;
      }
    }
    if (!model.bars.length) model.notes.push(t);
  }
  flushBars();
}

function parseTasksText(model: DashboardViewModel, lines: string[]): void {
  const items: DashboardTaskItem[] = [];
  for (let i = 0; i < lines.length; i++) {
    const t = lines[i].trim();
    if (!t) continue;
    const todoLine = /^\[([^\]]+)\]\s+#?(\S+)\s+(.+)$/.exec(t);
    if (todoLine) {
      items.push({ id: todoLine[2], subject: todoLine[3], status: todoLine[1].toLowerCase().replace(/\s+/g, '_'), priority: 'medium' });
      continue;
    }
    if (t.startsWith('Subagent runs ·')) {
      let j = i + 1;
      const tableLines: string[] = [];
      while (j < lines.length && lines[j].trim() !== '') {
        tableLines.push(lines[j]);
        j++;
      }
      const tbl = tryParseAlignedTable(tableLines, t);
      if (tbl) model.tables.push(tbl);
      i = j - 1;
      continue;
    }
    model.notes.push(t);
  }
  if (items.length) {
    model.tasks = {
      total: items.length,
      pending: items.filter(i => i.status === 'pending').length,
      inProgress: items.filter(i => i.status === 'in_progress').length,
      completed: items.filter(i => i.status === 'completed').length,
      cancelled: items.filter(i => i.status === 'cancelled').length,
      items,
      subagentRuns: []
    };
  }
}

function parseGeneralReportText(model: DashboardViewModel, lines: string[]): void {
  let i = 0;
  // First non-empty line is usually the headline
  while (i < lines.length && !lines[i].trim()) i++;
  if (i < lines.length) {
    const first = lines[i].trim();
    if (!model.headline) model.headline = first;
    // Extract headline KPIs from semicolon-separated metric clauses: "Judge, last 7 days: 42 checks; 3 flagged; 1 stopped"
    const colon = first.indexOf(':');
    if (colon > 0 && colon < 45) {
      const after = first.slice(colon + 1).trim();
      const clauses = after.split(/\s*[;·]\s*/).filter(Boolean);
      if (clauses.length >= 2) {
        for (const clause of clauses.slice(0, 6)) {
          const kv = /^([0-9][0-9.,/%]*(?:\s*[kKMB]|ms|s|m)?)\s+(.+)$/.exec(clause)
            ?? /^(.+?)\s+([0-9][0-9.,/%]*(?:\s*[kKMB]|ms|s|m)?)$/.exec(clause);
          if (kv) {
            const firstIsNum = /^[0-9]/.test(kv[1]);
            model.kpis.push({
              label: (firstIsNum ? kv[2] : kv[1]).replace(/\s*\([^)]*\)$/, '').trim(),
              value: firstIsNum ? kv[1] : kv[2],
              tone: inferTone(clause)
            });
          }
        }
      }
    }
    i++;
  }

  let pendingHeading: string | undefined;
  while (i < lines.length) {
    const t = lines[i].trim();
    if (!t) { i++; continue; }
    if (t.endsWith(':') && t.length <= 72) {
      pendingHeading = t.slice(0, -1);
      i++;
      continue;
    }
    // Collect contiguous non-empty block and try to parse as aligned table
    let j = i;
    const block: string[] = [];
    while (j < lines.length && lines[j].trim() !== '' && !(j > i && lines[j].trim().endsWith(':') && lines[j].trim().length <= 72)) {
      block.push(lines[j]);
      j++;
    }
    const tbl = tryParseAlignedTable(block, pendingHeading);
    if (tbl) {
      model.tables.push(tbl);
      pendingHeading = undefined;
    } else {
      if (pendingHeading) {
        model.notes.push(`${pendingHeading}:`);
        pendingHeading = undefined;
      }
      block.forEach(b => model.notes.push(b.trim()));
    }
    i = j;
  }
}

function storedView(): 'visual' | 'raw' {
  try {
    return localStorage.getItem(VIEW_KEY) === 'raw' ? 'raw' : 'visual';
  } catch {
    return 'visual';
  }
}

@Component({
  selector: 'app-dashboard-report',
  standalone: true,
  imports: [CommonModule, RouterModule, ToolCallChartComponent, ToolUsageDetailsComponent],
  changeDetection: ChangeDetectionStrategy.OnPush,
  templateUrl: './dashboard-report.component.html',
  styleUrls: ['./dashboard-report.component.css']
})
export class DashboardReportComponent implements OnChanges {
  @Input() topic?: string | null;
  @Input() command?: string | null;
  @Input() text?: string | null;
  @Input() data?: unknown;
  @Input() selectedCall = '';

  @Output() topicSelected = new EventEmitter<string>();
  @Output() toolFilterSelected = new EventEmitter<{ kind: 'tool' | 'session' | 'call'; value: string }>();
  @Output() toolPageSelected = new EventEmitter<number>();
  @Output() contentPageRequested = new EventEmitter<{
    sessionId: string;
    invocationId: string;
    field: 'arguments' | 'output' | 'rawOutput' | 'structured';
    offset: number;
  }>();

  model: DashboardViewModel = buildDashboardModel('summary', '', null);
  view: 'visual' | 'raw' = storedView();

  ngOnChanges(): void {
    const obj = this.data && typeof this.data === 'object' ? (this.data as Record<string, unknown>) : null;
    const resolvedTopic = inferDashboardTopic(this.command, obj, this.topic);
    this.model = buildDashboardModel(resolvedTopic, this.text, obj);
  }

  get showVisual(): boolean {
    return this.view === 'visual' && this.model?.hasVisualContent;
  }

  setView(next: 'visual' | 'raw'): void {
    this.view = next;
    try {
      localStorage.setItem(VIEW_KEY, next);
    } catch {
      // Storage unavailable: holds for this view only.
    }
  }

  onSelectSummaryTopic(topic: string): void {
    this.topicSelected.emit(topic);
  }

  barWidth(value: number, max: number): number {
    return max > 0 ? Math.max(1.5, (value / max) * BAR_ROOM) : 0;
  }

  colHeight(value: number, max: number): number {
    return max > 0 ? (value / max) * 100 : 0;
  }

  barTitle(bar: DashboardBar): string {
    return bar.detail ? `${bar.label}: ${bar.display} · ${bar.detail}` : `${bar.label}: ${bar.display}`;
  }

  percent(share: number): string {
    return formatShare(share);
  }

  splitLabel(parts: DashboardSplitPart[]): string {
    return parts.map(p => `${p.label} ${p.display} (${formatShare(p.share)})`).join(', ');
  }

  statusTone(status: string): Tone {
    const lower = (status || '').toLowerCase();
    if (['completed', 'pass', 'passed', 'running', 'done', 'ok'].includes(lower)) return 'ok';
    if (['failed', 'fail', 'error', 'killed', 'lost', 'blocked', 'stopped'].includes(lower)) return 'error';
    if (['in_progress', 'pending', 'flagged', 'interrupted', 'paused'].includes(lower)) return 'warn';
    return 'muted';
  }

  taskCompletionPercent(): number {
    const t = this.model?.tasks;
    if (!t || t.total <= 0) return 0;
    return Math.round((t.completed / t.total) * 100);
  }

  cellTone(cell: string): Tone | null {
    const t = cell.trim().toLowerCase();
    if (t === 'pass' || t === 'passed' || t === 'completed' || t === 'running' || t === 'ok') return 'ok';
    if (t === 'fail' || t === 'failed' || t === 'error' || t === 'killed' || t === 'blocked') return 'error';
    if (t === 'interrupted' || t === 'pending' || t === 'in_progress' || t === 'flagged') return 'warn';
    return null;
  }

  compactTokens(value: number | undefined): string {
    if (value == null || !Number.isFinite(value)) return '—';
    return compactCount(value);
  }

  formatUsd(value: number | null | undefined): string {
    if (value == null || !Number.isFinite(value)) return '—';
    return `$${value.toFixed(2)}`;
  }
}

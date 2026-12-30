import { ChangeDetectionStrategy, Component, Input, OnChanges } from '@angular/core';
import { CommonModule } from '@angular/common';

/**
 * Browser rendering of the CLI's /cost report. The CLI (UsageCostCommand, UsageQuotaReport) owns
 * the report and sends it as text; this view only reads the layout the CLI prints:
 *   - a non-indented line followed by indented lines heads a section ("claude 67505738  (subscription)");
 *   - "Requests   3,893  (…)" style lines are headline figures;
 *   - the "By …" table is fixed width, its numeric columns right-aligned under an upper-case header;
 *   - other indented lines are aligned text (per-model breakdown, quota rates) and stay monospace.
 * Anything it cannot place is shown as the CLI printed it, so no figure is ever dropped or invented.
 *
 * {@link chartBlocks} then derives the chart view from those blocks: a token / cost split, ranked bars
 * for the per-model and by-row figures, columns for the by-message and by-day series. The text view
 * stays one toggle away as the chart's table twin.
 */
export interface CostLine { text: string; meter?: number; }
export interface CostStat { key: string; value: string; detail?: string; }
export interface CostTableRow { cells: string[]; depth: number; total: boolean; }
/** One bar: {@code display} is the CLI's own figure, {@code value} its magnitude. */
export interface CostBar { label: string; value: number; display: string; detail?: string; }
/** One part of a split; {@code slot} is the entity's fixed categorical color (0 = unnamed, gray). */
export interface CostPart { label: string; value: number; display: string; share: number; slot: number; }
export type CostBlock =
  | { kind: 'title'; text: string }
  | { kind: 'heading'; text: string; hint?: string; badge?: string; tone?: 'plan' | 'key' | 'muted' }
  | { kind: 'stats'; rows: CostStat[] }
  | { kind: 'table'; columns: string[]; rows: CostTableRow[] }
  | { kind: 'lines'; lines: CostLine[] }
  | { kind: 'note'; text: string }
  | { kind: 'warning'; text: string }
  | { kind: 'raw'; text: string }
  | { kind: 'split'; caption: string; parts: CostPart[] }
  | { kind: 'bars'; caption: string; bars: CostBar[]; max: number; folded: number }
  | { kind: 'columns'; caption: string; bars: CostBar[]; max: number; peak: CostBar };

/** True for a /cost or /judge cost command line ("/cost", "/cost 7d models", "/judge cost"). */
export function isCostCommand(command: string | null | undefined): boolean {
  return /^\/(cost|judge\s+cost)(\s|$)/i.test((command ?? '').trim());
}

const indented = (line: string | undefined) => !!line && /^\s/.test(line) && line.trim() !== '';
const STAT = /^([A-Z][a-z]+)\s{2,}(\S.*)$/;
const SUBAGENT_STAT = /^(Subagent requests|Judge requests)\s+(\S.*)$/;
const USED = /(\d+(?:\.\d+)?)% used/;

export function parseCostReport(text: string | null | undefined): CostBlock[] {
  const body = (text ?? '').replace(/\r/g, '').replace(/\s+$/, '');
  if (!body.trim()) return [];
  // JSON (--json) and usage/parse errors are already in their final form.
  if (/^\s*[[{]/.test(body) || /^Usage: \/cost/m.test(body)) {
    return [{ kind: 'raw', text: body }];
  }
  const lines = body.split('\n');
  const blocks: CostBlock[] = [];
  let i = 0;
  while (i < lines.length) {
    const line = lines[i];
    if (!line.trim()) { i++; continue; }
    if (/^\s/.test(line)) {
      let j = i + 1;
      if (isTableHeader(line)) {
        while (j < lines.length && indented(lines[j])) j++;
        blocks.push(parseTable(line, lines.slice(i + 1, j)) ?? linesBlock(lines.slice(i, j)));
      } else {
        while (j < lines.length && indented(lines[j]) && !isTableHeader(lines[j])) j++;
        blocks.push(linesBlock(lines.slice(i, j)));
      }
      i = j;
      continue;
    }
    const next = lines[i + 1];
    const stat = STAT.exec(line) ?? SUBAGENT_STAT.exec(line);
    const filter = /^Filter: (.+)$/.exec(line);
    if (line.startsWith('! ')) {
      blocks.push({ kind: 'warning', text: line.slice(2) });
    } else if (/^(Model usage|Quota usage)\b/.test(line)) {
      blocks.push({ kind: 'title', text: line });
    } else if ((stat || filter) && !indented(next)) {
      const row = filter ? { key: 'Filter', value: filter[1] } : splitDetail(stat![1], stat![2]);
      const last = blocks[blocks.length - 1];
      if (last?.kind === 'stats') last.rows.push(row); else blocks.push({ kind: 'stats', rows: [row] });
    } else if (indented(next)) {
      blocks.push(heading(line));
    } else {
      blocks.push({ kind: 'note', text: line });
    }
    i++;
  }
  return blocks;
}

function splitDetail(key: string, rest: string): CostStat {
  const m = /^(.*?\S)\s{2,}\((.*)\)$/.exec(rest);
  return m ? { key, value: m[1], detail: m[2] } : { key, value: rest };
}

function heading(line: string): CostBlock {
  const badged = /^(.*\S)\s{2,}\((.+)\)$/.exec(line);
  if (badged) {
    const badge = badged[2];
    if (badge.toLowerCase() === badged[1].toLowerCase()) return { kind: 'heading', text: badged[1] };
    const tone = /API key/i.test(badge) ? 'key' : /subscription|plan/i.test(badge) ? 'plan' : 'muted';
    return { kind: 'heading', text: badged[1], badge, tone };
  }
  const hinted = /^(.*?\S) \((.+)\):?$/.exec(line);
  return hinted ? { kind: 'heading', text: hinted[1], hint: hinted[2] } : { kind: 'heading', text: line.replace(/:$/, '') };
}

function linesBlock(raw: string[]): CostBlock {
  const indent = Math.min(...raw.map(line => /^ */.exec(line)![0].length));
  return {
    kind: 'lines',
    lines: raw.map(line => {
      const used = USED.exec(line);
      return used ? { text: line.slice(indent), meter: Number(used[1]) } : { text: line.slice(indent) };
    })
  };
}

/** The upper-case column header of the "By …" table: it always has REQ and TOTAL columns. */
function isTableHeader(line: string): boolean {
  if (!/^\s/.test(line)) return false;
  const words = line.trim().split(/\s+/);
  return words.includes('REQ') && words.includes('TOTAL') && words.every(word => !/[a-z]/.test(word));
}

interface Column { text: string; start: number; end: number; }

/**
 * The table by column position, or null when a row does not line up with its header (a value wider
 * than its column) — the caller then keeps the CLI's own aligned text.
 */
function parseTable(header: string, rows: string[]): CostBlock | null {
  const words: Column[] = [...header.matchAll(/\S+/g)].map(m => ({ text: m[0], start: m.index!, end: m.index! + m[0].length }));
  const req = words.findIndex(word => word.text === 'REQ');
  if (req < 1 || !rows.length) return null;
  const label = words.slice(0, req).map(word => word.text).join(' ');
  let columns = words.slice(req);
  // One header can span words ("CACHE R", "$ / QUOTA"): a single-space gap a value runs through,
  // and the trailing run, which is the last (left-overflowing) column.
  const spans = (gap: number) => rows.some(row => row[gap] !== undefined && row[gap] !== ' ');
  let tail = columns.length - 1;
  while (tail > 0 && columns[tail].start - columns[tail - 1].end === 1) tail--;
  columns = joinColumns(columns, (k) => k >= tail || (columns[k + 1].start - columns[k].end === 1 && spans(columns[k].end)));
  for (;;) {
    const cells = rows.map(row => slice(row, columns));
    if (cells.some(cell => cell === null)) return null;
    // A header word over no value at all belongs to the column right of it.
    const empty = columns.findIndex((_, k) => k > 0 && k < columns.length - 1 && cells.every(cell => !cell![k + 1]));
    if (empty < 0) {
      return {
        kind: 'table',
        columns: [label, ...columns.map(column => column.text)],
        rows: rows.map((row, r) => {
          const lead = /^ */.exec(row)![0].length;
          const cellsOf = cells[r]!;
          return { cells: cellsOf, depth: Math.max(0, Math.round((lead - 2) / 2)), total: cellsOf[0] === 'TOTAL' };
        })
      };
    }
    columns = joinColumns(columns, (k) => k === empty);
  }
}

function joinColumns(columns: Column[], joinWithNext: (k: number) => boolean): Column[] {
  const out: Column[] = [];
  let k = 0;
  while (k < columns.length) {
    let column = { ...columns[k] };
    while (k < columns.length - 1 && joinWithNext(k)) {
      k++;
      column = { text: column.text + ' ' + columns[k].text, start: column.start, end: columns[k].end };
    }
    out.push(column);
    k++;
  }
  return out;
}

/** [label, …values] for one row; null when a value crosses a column boundary. */
function slice(row: string, columns: Column[]): string[] | null {
  for (let k = 0; k < columns.length - 1; k++) {
    if (row[columns[k].end] !== undefined && row[columns[k].end] !== ' ') return null;
  }
  const head = /^(.*?)\s+(\S+)$/.exec(row.slice(0, columns[0].end));
  if (!head || !head[1].trim()) return null;
  const cells = [head[1].trim(), head[2]];
  for (let k = 1; k < columns.length; k++) {
    cells.push(row.slice(columns[k - 1].end, k === columns.length - 1 ? undefined : columns[k].end).trim());
  }
  return cells;
}

// ---- Chart view -------------------------------------------------------------------------------

const AMOUNT = /^\$?([0-9][0-9,]*(?:\.[0-9]+)?)([kKMB])?$/;
const SCALE: Record<string, number> = { k: 1e3, K: 1e3, M: 1e6, B: 1e9 };
/** Ranked bars drawn before the rest fold into one "Other" bar. */
export const MAX_BARS = 12;
/** Share of a bar row's plot a full-length bar takes; the rest keeps the value at its tip in view. */
const BAR_ROOM = 78;
const VIEW_KEY = 'kompile.costReport.view';
/** "    claude-opus-5-5     4552.0M tok   7-day 62.06%": a model's tokens under its account. */
const MODEL_LINE = /^\s*(\S.*?)\s{2,}([0-9][0-9.,]*[kKMB]?) tok(?:\s{2,}(\S.*))?$/;
/** "  uncached input      $47.95   13.9%": one priced component of the cost. */
const COST_PART = /^\s*(\S.*?)\s{2,}(\$[0-9][0-9.,]*)\s+[0-9.]+%$/;
/**
 * One fixed categorical slot per entity, so a token kind and the cost it drives keep one hue in every
 * report (color follows the entity, never its rank). Unnamed parts take slot 0, the neutral gray.
 */
const SLOTS: Record<string, number> = {
  'input': 1, 'uncached input': 1,
  'output': 2,
  'cache read': 3, 'carried context re-read': 3,
  'cache write': 4, 'new context written': 4
};

/** A CLI figure ("4552.0M", "15.4K", "$47.95", "3,893") as a number; null when it is not one. */
export function parseAmount(text: string | null | undefined): number | null {
  const m = AMOUNT.exec((text ?? '').trim());
  if (!m) return null;
  const value = Number(m[1].replace(/,/g, '')) * (m[2] ? SCALE[m[2]] : 1);
  return Number.isFinite(value) ? value : null;
}

/** "13.9%", "<0.1%" for a share in (0, 0.001). */
export function formatShare(share: number): string {
  return share > 0 && share < 0.001 ? '<0.1%' : `${(share * 100).toFixed(1)}%`;
}

/** The CLI's compact token style (1.5B, 507.0M, 15.4K), for the one figure the view adds: an "Other" sum. */
function compact(value: number): string {
  if (value >= 1e9) return `${(value / 1e9).toFixed(1)}B`;
  if (value >= 1e6) return `${(value / 1e6).toFixed(1)}M`;
  if (value >= 1e3) return `${(value / 1e3).toFixed(1)}K`;
  return String(Math.round(value));
}

/**
 * The chart view of a parsed report: each block that has a chart form gets it, everything else is
 * kept as-is. A chart is only drawn when it has two or more marks (one bar is a number, not a chart).
 */
export function chartBlocks(blocks: CostBlock[]): CostBlock[] {
  const out: CostBlock[] = [];
  blocks.forEach((block, i) => {
    const previous = blocks[i - 1];
    if (block.kind === 'stats') {
      out.push(block);
      const tokens = block.rows.find(row => row.key === 'Tokens');
      const mix = tokens?.detail && splitBlock('Token mix', tokens.detail.split(' · ')
        .map(part => /^(.+) (\S+)$/.exec(part.trim())).map(m => m ? [m[1], m[2]] : null));
      if (mix) out.push(mix);
      return;
    }
    if (block.kind === 'lines' && previous?.kind === 'heading' && previous.text === 'Cost by component') {
      const parts = splitBlock('', block.lines.map(line => {
        const m = COST_PART.exec(line.text);
        return m ? [m[1], m[2]] : null;
      }));
      out.push(parts ?? block);
      return;
    }
    if (block.kind === 'lines' && previous?.kind === 'heading' && previous.text.startsWith('Estimated share')) {
      out.push(...shareBlocks(block, previous.text));
      return;
    }
    if (block.kind === 'lines') {
      const models: CostBar[] = [];
      const rest: CostLine[] = [];
      for (const line of block.lines) {
        const m = MODEL_LINE.exec(line.text);
        const value = m ? parseAmount(m[2]) : null;
        if (m && value !== null) models.push({ label: m[1], value, display: m[2], detail: m[3] });
        else rest.push(line);
      }
      if (models.length < 2) { out.push(block); return; }
      if (rest.length) out.push({ kind: 'lines', lines: rest });
      out.push(rankedBars('Tokens by model', models));
      return;
    }
    if (block.kind === 'table') {
      const charted = tableCharts(block);
      if (charted.length) out.push(...charted);
      else out.push(block);
      return;
    }
    out.push(block);
  });
  return out;
}

/** A split of named parts ([label, figure] each), or null unless every entry parses and two are non-zero. */
function splitBlock(caption: string, entries: (string[] | null)[]): CostBlock | null {
  const parsed = entries.map(entry => entry && { label: entry[0], display: entry[1], value: parseAmount(entry[1]) });
  if (parsed.some(part => !part || part.value === null)) return null;
  const parts = parsed as { label: string; display: string; value: number }[];
  const total = parts.reduce((sum, part) => sum + part.value, 0);
  if (parts.filter(part => part.value > 0).length < 2 || total <= 0) return null;
  return {
    kind: 'split', caption,
    parts: parts.map(part => ({ ...part, share: part.value / total, slot: SLOTS[part.label] ?? 0 }))
  };
}

/** Largest first; past {@link MAX_BARS} the tail folds into one "Other" bar. */
function rankedBars(caption: string, bars: CostBar[], percent = false): CostBlock {
  const ranked = [...bars].sort((a, b) => b.value - a.value);
  let folded = 0;
  let shown = ranked;
  if (ranked.length > MAX_BARS) {
    const tail = ranked.slice(MAX_BARS - 1);
    folded = tail.length;
    const sum = tail.reduce((total, bar) => total + bar.value, 0);
    shown = [...ranked.slice(0, MAX_BARS - 1), {
      label: `Other (${folded})`, value: sum,
      display: percent ? `${sum.toFixed(2)}%` : compact(sum),
      detail: `${folded} smaller rows`
    }];
  }
  return { kind: 'bars', caption, bars: shown, max: Math.max(...shown.map(bar => bar.value)), folded };
}

/** Single-pool percentage from a QUOTA or "$ / QUOTA" cell ("5.45%", "$2.10 + 5.45%"); null when absent or multi-pool. */
function singleQuotaPercent(cell: string | undefined): number | null {
  if (!cell) return null;
  const matches = [...cell.matchAll(/([0-9]+(?:\.[0-9]+)?)%/g)];
  if (matches.length !== 1) return null;
  const value = Number(matches[0][1]);
  return Number.isFinite(value) && value > 0 ? value : null;
}

/**
 * Charts derived from a "By …" table:
 *   - when 2+ rows (including nested subagent/judge rows) carry a single-window quota %, emits a
 *     ranked "Quota share by …" bar chart so quota % per session, model, and subagent is front and center;
 *   - preserves nested subagent/judge breakdown summaries inside their parent bar's detail instead of
 *     dropping depth > 0 rows;
 *   - emits the token chart ("Tokens by …" or "Tokens per message/day").
 */
function tableCharts(table: Extract<CostBlock, { kind: 'table' }>): CostBlock[] {
  const total = table.columns.indexOf('TOTAL');
  const last = table.columns.length - 1;
  const hasQuotaCol = last > total && /QUOTA/i.test(table.columns[last]);
  const top: { row: CostTableRow; children: CostTableRow[] }[] = [];
  for (const row of table.rows) {
    if (row.total) continue;
    if (row.depth === 0) {
      top.push({ row, children: [] });
    } else if (top.length > 0) {
      top[top.length - 1].children.push(row);
    }
  }
  if (total < 1 || top.length < 2) return [];

  const group = table.columns[0].split(' ')[0];
  const groupLower = group.toLowerCase();
  const tokenBars: CostBar[] = [];
  const quotaBars: CostBar[] = [];

  for (const { row, children } of top) {
    const value = parseAmount(row.cells[total]);
    if (value === null) return [];
    const share = last !== total && row.cells[last] && row.cells[last] !== '-' ? ` · ${row.cells[last]}` : '';
    const childDetails = children.map(child => {
      const childCost = last !== total && child.cells[last] && child.cells[last] !== '-' ? child.cells[last] : child.cells[total];
      return `${child.cells[0]}: ${childCost}`;
    });
    const detail = `${row.cells[1]} req${share}${childDetails.length ? ' · ' + childDetails.join(' · ') : ''}`;
    tokenBars.push({ label: row.cells[0], value, display: row.cells[total], detail });

    if (hasQuotaCol) {
      const q = singleQuotaPercent(row.cells[last]);
      if (q !== null) {
        quotaBars.push({
          label: row.cells[0], value: q, display: `${q.toFixed(2)}%`,
          detail: `${row.cells[total]} tok · ${row.cells[1]} req`
        });
      }
      for (const child of children) {
        const cq = singleQuotaPercent(child.cells[last]);
        if (cq !== null) {
          const cleanChild = child.cells[0].replace(/^[└+·\s]+/, '');
          quotaBars.push({
            label: `${row.cells[0]} · ${cleanChild}`, value: cq, display: `${cq.toFixed(2)}%`,
            detail: `${child.cells[total]} tok · ${child.cells[1]} req`
          });
        }
      }
    }
  }

  const out: CostBlock[] = [];
  if (group !== 'TURN' && group !== 'DAY' && quotaBars.length >= 2) {
    out.push(rankedBars(`Quota share by ${groupLower}`, quotaBars, true));
  }
  if (group === 'TURN' || group === 'DAY') {
    const peak = tokenBars.reduce((best, bar) => bar.value > best.value ? bar : best);
    out.push({
      kind: 'columns', caption: group === 'TURN' ? 'Tokens per message' : 'Tokens per day',
      bars: tokenBars, max: peak.value, peak
    });
  } else {
    out.push(rankedBars(`Tokens by ${groupLower}`, tokenBars));
  }
  return out;
}

/**
 * "Estimated share of … by <dim>:":
 *   - separates trailing footnotes (* / †) as notes so they never abort chart/table parsing;
 *   - single window: ranked quota % bars for top-level rows, preserving nested "+ N subagent runs" /
 *     "main chat" / "· model" shares in each parent bar's detail (never dropping subagents);
 *   - multiple windows (or single top-level row with nested rows): structured table with aligned
 *     percentage columns and indented subagent/split rows.
 */
function shareBlocks(block: Extract<CostBlock, { kind: 'lines' }>, headingText: string): CostBlock[] {
  const rawLines = block.lines.map(line => line.text);
  const [header, ...rest] = rawLines;
  if (!header || header.includes('%')) return [block];
  const headers = header.trim().split(/\s{2,}/).filter(Boolean);
  if (headers.length === 0) return [block];

  const dataLines: string[] = [];
  const footnotes: string[] = [];
  for (const line of rest) {
    const trimmed = line.trim();
    if (!trimmed) continue;
    if (trimmed.startsWith('*') || trimmed.startsWith('†')) {
      footnotes.push(trimmed);
    } else {
      dataLines.push(line);
    }
  }
  if (dataLines.length === 0) return [block];

  const dimMatch = /\bby\s+(.+)$/i.exec(headingText);
  const firstCol = dimMatch ? dimMatch[1].trim().toUpperCase() : 'ITEM';

  const parsedRows: { label: string; depth: number; percents: string[]; values: number[] }[] = [];
  for (const row of dataLines) {
    const lead = /^ */.exec(row)![0].length;
    const trimmed = row.trim();
    const pctMatches = [...trimmed.matchAll(/([0-9]+(?:\.[0-9]+)?)%/g)];
    if (pctMatches.length !== headers.length) return [block];
    const firstPctIdx = pctMatches[0].index!;
    const label = trimmed.slice(0, firstPctIdx).trim();
    if (!label) return [block];
    parsedRows.push({
      label,
      depth: lead >= 2 ? 1 : 0,
      percents: pctMatches.map(m => `${m[1]}%`),
      values: pctMatches.map(m => Number(m[1]))
    });
  }

  const notes: CostBlock[] = footnotes.map(text => ({ kind: 'note', text }));

  if (headers.length === 1) {
    const bars: CostBar[] = [];
    for (const row of parsedRows) {
      if (row.depth === 0) {
        bars.push({ label: row.label, value: row.values[0], display: row.percents[0] });
      } else if (bars.length > 0) {
        const parent = bars[bars.length - 1];
        const piece = `${row.label}: ${row.percents[0]}`;
        parent.detail = parent.detail ? `${parent.detail} · ${piece}` : piece;
      }
    }
    if (bars.length >= 2) {
      return [rankedBars(`Share of the ${headers[0]} window`, bars, true), ...notes];
    }
  }

  const table: CostBlock = {
    kind: 'table',
    columns: [firstCol, ...headers],
    rows: parsedRows.map(r => ({ cells: [r.label, ...r.percents], depth: r.depth, total: false }))
  };
  return [table, ...notes];
}

function storedView(): 'charts' | 'text' {
  try {
    return localStorage.getItem(VIEW_KEY) === 'text' ? 'text' : 'charts';
  } catch {
    return 'charts';
  }
}

@Component({
  selector: 'app-cost-report',
  standalone: true,
  imports: [CommonModule],
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    <div class="cost-report" data-testid="cost-report">
      <div *ngIf="hasCharts" class="cr-toolbar" role="group" aria-label="Report view">
        <button type="button" data-testid="cost-view-charts" [class.on]="view === 'charts'"
          [attr.aria-pressed]="view === 'charts'" (click)="setView('charts')">Charts</button>
        <button type="button" data-testid="cost-view-text" [class.on]="view === 'text'"
          [attr.aria-pressed]="view === 'text'" (click)="setView('text')">Text</button>
      </div>
      <ng-container *ngFor="let block of shown">
        <div *ngIf="block.kind === 'title'" class="cr-title">{{ block.text }}</div>
        <div *ngIf="block.kind === 'heading'" class="cr-heading" data-testid="cost-heading">
          <span>{{ block.text }}</span>
          <span *ngIf="block.hint" class="cr-hint">{{ block.hint }}</span>
          <span *ngIf="block.badge" class="cr-badge" [attr.data-tone]="block.tone">{{ block.badge }}</span>
        </div>
        <dl *ngIf="block.kind === 'stats'" class="cr-stats" data-testid="cost-stats">
          <ng-container *ngFor="let row of block.rows">
            <dt>{{ row.key }}</dt>
            <dd><span class="cr-value">{{ row.value }}</span><span *ngIf="row.detail" class="cr-detail">{{ row.detail }}</span></dd>
          </ng-container>
        </dl>
        <div *ngIf="block.kind === 'table'" class="cr-table-wrap">
          <table class="cr-table" data-testid="cost-table">
            <thead><tr><th *ngFor="let column of block.columns; let c = index" [class.num]="c > 0" scope="col">{{ column }}</th></tr></thead>
            <tbody>
              <tr *ngFor="let row of block.rows" [class.total]="row.total" [class.nested]="row.depth > 0">
                <td *ngFor="let cell of row.cells; let c = index" [class.num]="c > 0"
                  [style.padding-left.em]="c === 0 && row.depth ? 0.5 + row.depth : null">{{ cell }}</td>
              </tr>
            </tbody>
          </table>
        </div>
        <div *ngIf="block.kind === 'lines'" class="cr-lines">
          <div *ngFor="let line of block.lines" class="cr-line">{{ line.text }}<span *ngIf="line.meter !== undefined"
              class="cr-meter" role="meter" aria-valuemin="0" aria-valuemax="100" [attr.aria-valuenow]="line.meter"
              [attr.aria-label]="line.meter + '% used'" [class.high]="line.meter >= 80"><span
              [style.width.%]="line.meter > 100 ? 100 : line.meter"></span></span></div>
        </div>
        <figure *ngIf="block.kind === 'split'" class="cr-fig" data-testid="cost-split">
          <figcaption *ngIf="block.caption">{{ block.caption }}</figcaption>
          <div class="cr-split" role="img" [attr.aria-label]="splitLabel(block.parts)">
            <ng-container *ngFor="let part of block.parts">
              <span *ngIf="part.value > 0" class="cr-seg" [attr.data-slot]="part.slot" [style.flex-grow]="part.value"
                [attr.title]="part.label + ': ' + part.display + ' (' + percent(part.share) + ')'"></span>
            </ng-container>
          </div>
          <ul class="cr-legend">
            <li *ngFor="let part of block.parts"><i class="cr-swatch" [attr.data-slot]="part.slot"></i><span
              class="cr-legend-name">{{ part.label }}</span><span class="cr-legend-value">{{ part.display }}</span><span
              class="cr-legend-share">{{ percent(part.share) }}</span></li>
          </ul>
        </figure>
        <figure *ngIf="block.kind === 'bars'" class="cr-fig" data-testid="cost-bars">
          <figcaption>{{ block.caption }}</figcaption>
          <div class="cr-bars">
            <div *ngFor="let bar of block.bars" class="cr-bar-row" tabindex="0" [attr.title]="barTitle(bar)"
              [attr.aria-label]="barTitle(bar)">
              <span class="cr-bar-label">{{ bar.label }}</span>
              <span class="cr-bar-plot"><span class="cr-bar" [style.width.%]="barWidth(bar.value, block.max)"></span><span
                class="cr-bar-value">{{ bar.display }}</span></span>
              <span class="cr-bar-detail">{{ bar.detail }}</span>
            </div>
          </div>
          <p *ngIf="block.folded" class="cr-note">Other folds {{ block.folded }} smaller rows; the Text view lists each one.</p>
        </figure>
        <figure *ngIf="block.kind === 'columns'" class="cr-fig" data-testid="cost-columns">
          <figcaption>{{ block.caption }}<span class="cr-hint"> · peak {{ block.peak.display }} at {{ block.peak.label }}</span></figcaption>
          <div class="cr-cols">
            <span *ngFor="let bar of block.bars" class="cr-col-slot" tabindex="0" [attr.title]="barTitle(bar)"
              [attr.aria-label]="barTitle(bar)"><span class="cr-col" [style.height.%]="colHeight(bar.value, block.max)"></span></span>
          </div>
          <div class="cr-col-axis"><span>{{ block.bars[0].label }}</span><span>{{ block.bars[block.bars.length - 1].label }}</span></div>
        </figure>
        <p *ngIf="block.kind === 'note'" class="cr-note">{{ block.text }}</p>
        <p *ngIf="block.kind === 'warning'" class="cr-warning" role="alert">{{ block.text }}</p>
        <pre *ngIf="block.kind === 'raw'" class="cr-raw">{{ block.text }}</pre>
      </ng-container>
    </div>`,
  styles: [`
    /* Chart colors: the dataviz reference slots 1-4, validated on this app's surfaces (#ffffff light,
       #1a1e26 dark): adjacent CVD dE 9.1 / 8.4. Light aqua and yellow sit under 3:1, so every split
       carries a legend with names and figures, and the Text view is the table twin. */
    :host { display: block; max-width: 100%; min-width: 0;
      --cr-s0: #898781; --cr-s1: #2a78d6; --cr-s2: #eb6834; --cr-s3: #1baf7a; --cr-s4: #eda100;
      --cr-track: #cde2fb; --cr-warn: #fab219; }
    :host-context(body.dark-theme) {
      --cr-s1: #3987e5; --cr-s2: #d95926; --cr-s3: #199e70; --cr-s4: #c98500; --cr-track: #184f95; }
    .cost-report { font-size: 13px; line-height: 1.45; color: var(--text-primary, inherit); }
    .cr-title { font-weight: 600; margin: 0 0 6px; overflow-wrap: anywhere; }
    .cr-heading { display: flex; flex-wrap: wrap; align-items: baseline; gap: 6px; font-weight: 600; margin: 12px 0 4px; }
    .cost-report > :first-child { margin-top: 0; }
    .cr-hint { font-weight: 400; font-size: 12px; color: var(--text-secondary, #888); }
    .cr-badge { font-weight: 500; font-size: 11px; padding: 1px 8px; border-radius: 10px;
      border: 1px solid var(--border-color, #ccc); color: var(--text-secondary, #888); }
    .cr-badge[data-tone='plan'] { color: var(--status-info-text, #1d4ed8); border-color: var(--status-info-border, #93c5fd);
      background: var(--status-info-bg, transparent); }
    .cr-badge[data-tone='key'] { color: var(--status-success-text, #15803d); border-color: var(--status-success-border, #86efac);
      background: var(--status-success-bg, transparent); }
    .cr-stats { display: grid; grid-template-columns: max-content minmax(0, 1fr); gap: 2px 14px; margin: 6px 0; }
    .cr-stats dt { color: var(--text-secondary, #888); }
    .cr-stats dd { margin: 0; overflow-wrap: anywhere; }
    .cr-value { font-weight: 600; font-variant-numeric: tabular-nums; }
    .cr-detail { margin-left: 8px; color: var(--text-secondary, #888); font-size: 12px; }
    .cr-table-wrap { overflow-x: auto; max-width: 100%; margin: 4px 0; }
    .cr-table { border-collapse: collapse; font-size: 12px; font-variant-numeric: tabular-nums; white-space: nowrap; }
    .cr-table th { text-align: left; font-weight: 600; font-size: 11px; letter-spacing: .02em;
      color: var(--text-secondary, #888); border-bottom: 1px solid var(--border-color, #ccc); padding: 3px 8px; }
    .cr-table td { padding: 2px 8px; }
    .cr-table tbody tr:hover td { background: var(--bg-hover, rgba(127, 127, 127, .08)); }
    .cr-table td:first-child { font-family: 'Monaco', 'Menlo', 'Ubuntu Mono', monospace; font-size: 11.5px; }
    .cr-table .num { text-align: right; }
    .cr-table tr.nested td { color: var(--text-secondary, #888); }
    .cr-table tr.total td { font-weight: 600; border-top: 1px solid var(--border-color, #ccc); border-bottom: none; }
    .cr-lines { overflow-x: auto; max-width: 100%; margin: 2px 0;
      font-family: 'Monaco', 'Menlo', 'Ubuntu Mono', monospace; font-size: 11.5px; }
    .cr-line { white-space: pre-wrap; overflow-wrap: anywhere; }
    .cr-meter { display: inline-block; vertical-align: middle; width: 72px; height: 6px; margin-left: 10px;
      border-radius: 3px; background: var(--cr-track); overflow: hidden; }
    .cr-meter > span { display: block; height: 100%; background: var(--cr-s1); }
    .cr-meter.high > span { background: var(--cr-warn); }
    .cr-toolbar { display: flex; justify-content: flex-end; gap: 0; margin: 0 0 6px; }
    .cr-toolbar button { font: inherit; font-size: 12px; padding: 2px 10px; cursor: pointer;
      color: var(--text-secondary, #888); background: transparent; border: 1px solid var(--border-color, #ccc); }
    .cr-toolbar button:first-child { border-radius: 6px 0 0 6px; }
    .cr-toolbar button:last-child { border-radius: 0 6px 6px 0; border-left: none; }
    .cr-toolbar button.on { color: var(--text-primary, inherit); background: var(--bg-hover, rgba(127, 127, 127, .12)); font-weight: 600; }
    .cr-fig { margin: 6px 0 10px; }
    .cr-fig figcaption { font-size: 12px; font-weight: 600; color: var(--text-secondary, #888); margin: 0 0 4px; }
    .cr-split { display: flex; gap: 2px; height: 8px; max-width: 520px; }
    .cr-seg { flex: 0 0 0; min-width: 0; border-radius: 4px; background: var(--cr-s0); }
    .cr-seg[data-slot='1'], .cr-swatch[data-slot='1'] { background: var(--cr-s1); }
    .cr-seg[data-slot='2'], .cr-swatch[data-slot='2'] { background: var(--cr-s2); }
    .cr-seg[data-slot='3'], .cr-swatch[data-slot='3'] { background: var(--cr-s3); }
    .cr-seg[data-slot='4'], .cr-swatch[data-slot='4'] { background: var(--cr-s4); }
    .cr-legend { display: flex; flex-wrap: wrap; gap: 2px 16px; list-style: none; margin: 6px 0 0; padding: 0; font-size: 12px; }
    .cr-legend li { display: inline-flex; align-items: center; gap: 6px; }
    .cr-swatch { width: 10px; height: 10px; border-radius: 2px; background: var(--cr-s0); flex: none; }
    .cr-legend-name { color: var(--text-secondary, #888); }
    .cr-legend-value { font-weight: 600; }
    .cr-legend-share { color: var(--text-secondary, #888); }
    .cr-bars { display: flex; flex-direction: column; gap: 2px; font-size: 12px; }
    /* Fixed tracks, so every row's bar starts on one baseline. */
    .cr-bar-row { display: grid; grid-template-columns: minmax(6em, 15em) minmax(120px, 1fr) minmax(0, 22em);
      gap: 10px; align-items: center; padding: 1px 4px; border-radius: 4px; }
    .cr-bar-row:hover, .cr-bar-row:focus-visible { background: var(--bg-hover, rgba(127, 127, 127, .08)); }
    .cr-bar-row:focus-visible, .cr-col-slot:focus-visible { outline: 2px solid var(--color-primary, #2a78d6); outline-offset: 1px; }
    .cr-bar-label { font-family: 'Monaco', 'Menlo', 'Ubuntu Mono', monospace; font-size: 11.5px; overflow-wrap: anywhere; }
    .cr-bar-plot { display: flex; align-items: center; gap: 6px; min-width: 0; }
    .cr-bar { height: 12px; border-radius: 0 4px 4px 0; background: var(--cr-s1); flex: none; }
    .cr-bar-value { font-variant-numeric: tabular-nums; font-weight: 600; white-space: nowrap; }
    .cr-bar-detail { color: var(--text-secondary, #888); max-width: 28em; overflow-wrap: anywhere; }
    .cr-cols { display: flex; align-items: flex-end; gap: 2px; height: 120px; overflow-x: auto;
      border-bottom: 1px solid var(--border-color, #ccc); }
    .cr-col-slot { flex: 1 1 0; min-width: 3px; max-width: 24px; height: 100%; display: flex; align-items: flex-end; cursor: default; }
    .cr-col { width: 100%; border-radius: 4px 4px 0 0; background: var(--cr-s1); }
    .cr-col-slot:hover .cr-col, .cr-col-slot:focus-visible .cr-col { filter: brightness(1.15); }
    .cr-col-axis { display: flex; justify-content: space-between; gap: 12px; font-size: 11px;
      color: var(--text-secondary, #888); margin-top: 2px; overflow-wrap: anywhere; }
    .cr-note { margin: 4px 0; font-size: 12px; color: var(--text-secondary, #888); overflow-wrap: anywhere; }
    .cr-warning { margin: 4px 0; color: var(--status-warning-text, #b45309); }
    .cr-raw { margin: 0; white-space: pre; overflow-x: auto; font-family: 'Monaco', 'Menlo', 'Ubuntu Mono', monospace; font-size: 11.5px; }
  `]
})
export class CostReportComponent implements OnChanges {
  @Input() text = '';
  /** The report as the CLI laid it out (the Text view). */
  blocks: CostBlock[] = [];
  /** The same report with each chartable block in its chart form. */
  charts: CostBlock[] = [];
  hasCharts = false;
  /** Remembered across reports: a reader who prefers the text keeps it. */
  view: 'charts' | 'text' = storedView();
  readonly percent = formatShare;

  get shown(): CostBlock[] {
    return this.view === 'charts' && this.hasCharts ? this.charts : this.blocks;
  }

  ngOnChanges(): void {
    this.blocks = parseCostReport(this.text);
    this.charts = chartBlocks(this.blocks);
    this.hasCharts = this.charts.some(block => block.kind === 'split' || block.kind === 'bars' || block.kind === 'columns');
  }

  setView(view: 'charts' | 'text'): void {
    this.view = view;
    try {
      localStorage.setItem(VIEW_KEY, view);
    } catch {
      // Storage unavailable: the choice holds for this report only.
    }
  }

  barTitle(bar: CostBar): string {
    return bar.detail ? `${bar.label}: ${bar.display} · ${bar.detail}` : `${bar.label}: ${bar.display}`;
  }

  barWidth(value: number, max: number): number {
    return max > 0 ? (value / max) * BAR_ROOM : 0;
  }

  colHeight(value: number, max: number): number {
    return max > 0 ? (value / max) * 100 : 0;
  }

  splitLabel(parts: CostPart[]): string {
    return parts.map(part => `${part.label} ${part.display} (${formatShare(part.share)})`).join(', ');
  }
}

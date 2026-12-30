import { TestBed } from '@angular/core/testing';
import {
  chartBlocks, CostBlock, CostReportComponent, formatShare, isCostCommand, MAX_BARS, parseAmount, parseCostReport
} from './cost-report.component';

/**
 * One row of the "By …" table exactly as UsageCostCommand.text formats it:
 * "  %-Ws %6s" + (dollars ? " %8s" : "%s") + " %9s %9s %9s %9s %10s %11s".
 */
function tableLine(width: number, dollars: boolean, label: string, values: string[]): string {
  const [req, unpriced, input, output, cacheRead, cacheWrite, total, cost] = values;
  return '  ' + label.padEnd(width) + ' ' + req.padStart(6) + (dollars ? ' ' + unpriced.padStart(8) : unpriced)
    + ' ' + [input, output, cacheRead, cacheWrite].map(value => value.padStart(9)).join(' ')
    + ' ' + total.padStart(10) + ' ' + cost.padStart(11);
}

const byModel = (rows: string[][]) => [
  'By model',
  tableLine(24, true, 'MODEL', ['REQ', 'UNPRICED', 'INPUT', 'OUTPUT', 'CACHE R', 'CACHE W', 'TOTAL', '$ / QUOTA']),
  ...rows.map(([label, ...values]) => tableLine(24, true, label, values))
];

const DEFAULT_REPORT = [
  'claude 67505738  (subscription)',
  '  7-day       73% used · resets 2026-11-27 14:00',
  '             62.26% this window so far (since 2026-11-20 14:00)',
  '    claude-opus-5-5                     4552.0M tok   7-day 62.06%',
  '    default                               14.0M tok   quota not measured yet',
  '',
  'anthropic key 0516c577  (API key · charged per token)',
  '    claude-sonnet-5-5                    432.9M tok   $140.44',
  '',
  'Unattributed  (unattributed)',
  '  why: 2,386 its chat has no conversation ledger',
  '    haiku                                124.0M tok',
  '',
  'Model usage and cost · all projects · 2026-11-17 13:56 → 2026-11-24 13:56 (Asia/Tokyo)',
  'Filter: model ~ opus',
  'Requests   66,194  (1,462 priced · 104 unpriced · 62,004 on a plan)',
  'Tokens     11,147,174,978  (input 111.9M · output 28.8M · cache read 10863.6M · cache write 142.9M)',
  'Quota      62.26% of claude 67505738\'s 7-day window',
  'Cost       $344.75  (mean $0.24 per priced request)',
  'Cost by component (priced requests)',
  '  uncached input                   $47.95   13.9%',
  '  output                           $25.69    7.5%',
  'Prices     2026-11-22, anthropic-2026-11-21',
  '',
  'Startup overhead (each session\'s first request in the window: system prompt and tool schemas)',
  '  443 sessions · 17.7M tokens · 2.77% quota',
  'Subagent requests 5,075 · 236.3M tokens · 0.19%',
  '',
  ...byModel([
    ['claude-opus-5-5', '39837', '0', '494.5K', '15.9M', '5570.9M', '93.9M', '5681.1M', '$204.30 + 62.06%'],
    ['glm-5.3', '614', '0', '3.6M', '357.5K', '107.7M', '0', '111.7M', 'plan'],
    ['claude-sonnet-4-5', '1', '0', '3', '4', '0', '15.4K', '15.4K', 'no account'],
    ['TOTAL', '66194', '104', '111.9M', '28.8M', '10863.6M', '142.9M', '11147.2M', '$344.75 + 62.26%']
  ]),
  'Dollars come from the price table in use; `kompile usage prices` lists the rules.',
  '! 2 session journals could not be read'
].join('\n') + '\n';

const of = <K extends CostBlock['kind']>(blocks: CostBlock[], kind: K) =>
  blocks.filter((block): block is Extract<CostBlock, { kind: K }> => block.kind === kind);

describe('CLI /cost report rendering', () => {
  it('recognises /cost and /judge cost command lines only', () => {
    expect(isCostCommand('/cost')).toBeTrue();
    expect(isCostCommand(' /cost 7d models')).toBeTrue();
    expect(isCostCommand('/judge cost')).toBeTrue();
    expect(isCostCommand('/judge cost 7d agents')).toBeTrue();
    expect(isCostCommand('/costs')).toBeFalse();
    expect(isCostCommand('/usage')).toBeFalse();
    expect(isCostCommand(undefined)).toBeFalse();
  });

  it('parses Judge requests headline stat alongside Subagent requests', () => {
    const blocks = parseCostReport([
      'Model usage and cost · /proj · 2026-12-01 00:00 → 2026-12-01 10:00 (UTC)',
      'Requests   10  (10 priced · 0 unpriced)',
      'Subagent requests 3 · 20.0K tokens · $0.12',
      'Judge requests    4 · 12.5K tokens · $0.05'
    ].join('\n'));
    const stats = of(blocks, 'stats').flatMap(b => b.rows);
    expect(stats).toContain({ key: 'Judge requests', value: '4 · 12.5K tokens · $0.05' });
  });

  it('turns the by-model table into columns, joining multi-word headers and keeping an overflowing last cell', () => {
    const [table] = of(parseCostReport(DEFAULT_REPORT), 'table');
    expect(table.columns).toEqual(['MODEL', 'REQ', 'UNPRICED', 'INPUT', 'OUTPUT', 'CACHE R', 'CACHE W', 'TOTAL', '$ / QUOTA']);
    expect(table.rows.map(row => row.cells)).toEqual([
      ['claude-opus-5-5', '39837', '0', '494.5K', '15.9M', '5570.9M', '93.9M', '5681.1M', '$204.30 + 62.06%'],
      ['glm-5.3', '614', '0', '3.6M', '357.5K', '107.7M', '0', '111.7M', 'plan'],
      ['claude-sonnet-4-5', '1', '0', '3', '4', '0', '15.4K', '15.4K', 'no account'],
      ['TOTAL', '66194', '104', '111.9M', '28.8M', '10863.6M', '142.9M', '11147.2M', '$344.75 + 62.26%']
    ]);
    expect(table.rows.map(row => row.total)).toEqual([false, false, false, true]);
  });

  it('reads a plan-only session table, nesting subagent rows and keeping one-character columns whole', () => {
    // No dollars: no UNPRICED column, and every cache write is "0", so CACHE and W share no value.
    const width = 36;
    const text = [
      'By session (subagents roll up under their chat)',
      tableLine(width, false, 'SESSION', ['REQ', '', 'INPUT', 'OUTPUT', 'CACHE R', 'CACHE W', 'TOTAL', 'QUOTA']),
      tableLine(width, false, '3fbda0d5-0cb0-4308-851f-024ceae070d0', ['2719', '', '38.6K', '1.2M', '363.8M', '0', '369.7M', '5.45%']),
      tableLine(width, false, '  + subagents (2 runs)', ['12', '', '216', '51.7K', '15.1M', '0', '15.3M', '0.24%']),
      tableLine(width, false, 'TOTAL', ['2731', '', '38.8K', '1.3M', '378.9M', '0', '385.0M', '5.69%'])
    ].join('\n');
    const blocks = parseCostReport(text);
    expect(of(blocks, 'heading')[0]).toEqual(jasmine.objectContaining({ text: 'By session', hint: 'subagents roll up under their chat' }));
    const [table] = of(blocks, 'table');
    expect(table.columns).toEqual(['SESSION', 'REQ', 'INPUT', 'OUTPUT', 'CACHE R', 'CACHE W', 'TOTAL', 'QUOTA']);
    expect(table.rows[1].cells).toEqual(['+ subagents (2 runs)', '12', '216', '51.7K', '15.1M', '0', '15.3M', '0.24%']);
    expect(table.rows.map(row => row.depth)).toEqual([0, 1, 0]);
  });

  it('keeps the CLI text when a value is wider than its column, rather than splitting it wrongly', () => {
    const header = tableLine(24, false, 'MODEL', ['REQ', '', 'INPUT', 'OUTPUT', 'CACHE R', 'CACHE W', 'TOTAL', 'QUOTA']);
    const wide = tableLine(24, false, 'm', ['1', '', '123456789012', '1', '1', '1', '1', '1%']);
    const blocks = parseCostReport('By model\n' + header + '\n' + wide);
    expect(of(blocks, 'table').length).toBe(0);
    expect(of(blocks, 'lines')[0].lines.map(line => line.text)).toEqual([header.slice(2), wide.slice(2)]);
  });

  it('heads each account with its billing badge and meters the vendor windows', () => {
    const blocks = parseCostReport(DEFAULT_REPORT);
    const headings = of(blocks, 'heading');
    expect(headings.slice(0, 3)).toEqual([
      { kind: 'heading', text: 'claude 67505738', badge: 'subscription', tone: 'plan' },
      { kind: 'heading', text: 'anthropic key 0516c577', badge: 'API key · charged per token', tone: 'key' },
      { kind: 'heading', text: 'Unattributed' }
    ]);
    const account = of(blocks, 'lines')[0];
    expect(account.lines[0]).toEqual({ text: '7-day       73% used · resets 2026-11-27 14:00', meter: 73 });
    expect(account.lines[2].text).toBe('  claude-opus-5-5                     4552.0M tok   7-day 62.06%');
    expect(account.lines[2].meter).toBeUndefined();
  });

  it('shows the headline figures, title, notes and warnings', () => {
    const blocks = parseCostReport(DEFAULT_REPORT);
    expect(of(blocks, 'title')[0].text).toContain('Model usage and cost · all projects');
    const stats = of(blocks, 'stats');
    const figures = stats[0];
    expect(figures.rows.map(row => row.key)).toEqual(['Filter', 'Requests', 'Tokens', 'Quota', 'Cost']);
    expect(figures.rows[1]).toEqual({ key: 'Requests', value: '66,194', detail: '1,462 priced · 104 unpriced · 62,004 on a plan' });
    expect(figures.rows[0]).toEqual({ key: 'Filter', value: 'model ~ opus' });
    expect(stats.slice(1).map(block => block.rows)).toEqual([
      [{ key: 'Prices', value: '2026-11-22, anthropic-2026-11-21' }],
      [{ key: 'Subagent requests', value: '5,075 · 236.3M tokens · 0.19%' }]
    ]);
    expect(of(blocks, 'heading').map(block => block.text)).toContain('Cost by component');
    expect(of(blocks, 'heading').find(block => block.text === 'Startup overhead')?.hint)
      .toBe('each session\'s first request in the window: system prompt and tool schemas');
    expect(of(blocks, 'note').map(block => block.text)).toEqual(['Dollars come from the price table in use; `kompile usage prices` lists the rules.']);
    expect(of(blocks, 'warning').map(block => block.text)).toEqual(['2 session journals could not be read']);
  });

  it('lays out the quota report by account with its rate lines aligned', () => {
    const blocks = parseCostReport([
      'Quota usage, 2026-11-23T13:56:05 to 2026-11-24T13:56:06 (/work/project)',
      'Rates fitted from 479 vendor readings, 2026-11-23T06:44:55 to 2026-11-24T13:54:03.',
      '',
      'claude 67505738',
      '  7-day window: 476 intervals (36 steps), R² 1.00 of the running total',
      '    claude-opus-5-5                  1% ≈ 73.3M tokens (±1%)',
      '',
      'Estimated share of claude 67505738 by session:',
      '                                                          7-day',
      '  3fbda0d5-0cb0-4308-851f-024ceae070d0                    5.45%'
    ].join('\n'));
    expect(blocks.map(block => block.kind)).toEqual(['title', 'note', 'heading', 'lines', 'heading', 'lines']);
    expect((blocks[4] as { text: string }).text).toBe('Estimated share of claude 67505738 by session');
    expect((blocks[5] as { lines: { text: string }[] }).lines[1].text).toBe('3fbda0d5-0cb0-4308-851f-024ceae070d0                    5.45%');
  });

  it('passes JSON, usage and errors through as printed', () => {
    expect(parseCostReport('{\n  "project" : "/p"\n}')).toEqual([{ kind: 'raw', text: '{\n  "project" : "/p"\n}' }]);
    const invalid = 'Unknown option: \'--nope\'\nUsage: /cost [24h|7d|today|yesterday] [session]\n';
    expect(parseCostReport(invalid)).toEqual([{ kind: 'raw', text: invalid.trimEnd() }]);
    expect(parseCostReport('')).toEqual([]);
  });

  describe('in the DOM', () => {
    const VIEW_KEY = 'kompile.costReport.view';
    beforeEach(() => localStorage.removeItem(VIEW_KEY));
    afterEach(() => localStorage.removeItem(VIEW_KEY));

    function render(text: string) {
      TestBed.configureTestingModule({ imports: [CostReportComponent] });
      const fixture = TestBed.createComponent(CostReportComponent);
      fixture.componentRef.setInput('text', text);
      fixture.detectChanges();
      return { fixture, root: fixture.nativeElement as HTMLElement };
    }

    it('opens on the charts and switches to the table twin, remembering the choice', () => {
      const { fixture, root } = render(DEFAULT_REPORT);
      expect(root.querySelector('[data-testid="cost-view-charts"]')?.getAttribute('aria-pressed')).toBe('true');
      expect(root.querySelector('[data-testid="cost-table"]')).toBeNull();
      const bars = Array.from(root.querySelectorAll('[data-testid="cost-bars"]'));
      expect(bars.map(figure => figure.querySelector('figcaption')?.textContent?.trim())).toEqual(['Tokens by model', 'Tokens by model']);
      const tableBars = Array.from(bars[1].querySelectorAll('.cr-bar-row'));
      expect(tableBars[0].getAttribute('aria-label')).toBe('claude-opus-5-5: 5681.1M · 39837 req · $204.30 + 62.06%');
      expect((tableBars[0].querySelector('.cr-bar') as HTMLElement).style.width).toBe('78%');
      const split = root.querySelector('[data-testid="cost-split"]')!;
      expect(split.querySelector('figcaption')?.textContent).toBe('Token mix');
      expect(Array.from(split.querySelectorAll('.cr-legend-name')).map(name => name.textContent))
        .toEqual(['input', 'output', 'cache read', 'cache write']);
      expect(split.querySelector('[role="img"]')?.getAttribute('aria-label')).toContain('cache read 10863.6M (97.5%)');
      expect(root.querySelector('[role="meter"]')?.getAttribute('aria-valuenow')).toBe('73');

      (root.querySelector('[data-testid="cost-view-text"]') as HTMLButtonElement).click();
      fixture.detectChanges();
      expect(root.querySelector('[data-testid="cost-bars"]')).toBeNull();
      const headers = Array.from(root.querySelectorAll('[data-testid="cost-table"] th')).map(th => th.textContent?.trim());
      expect(headers).toContain('$ / QUOTA');
      expect(root.querySelector('[data-testid="cost-table"] tr.total')?.textContent).toContain('$344.75 + 62.26%');
      expect(root.querySelector('.cr-badge[data-tone="key"]')?.textContent).toContain('API key');
      expect(root.querySelector('.cr-warning')?.textContent).toContain('could not be read');
      expect(localStorage.getItem(VIEW_KEY)).toBe('text');
      // The next report opens the way the reader left it.
      TestBed.resetTestingModule();
      expect(render(DEFAULT_REPORT).root.querySelector('[data-testid="cost-table"]')).not.toBeNull();
    });

    it('draws by-message usage as columns in time order and offers no toggle when nothing charts', () => {
      const columns = render(TURNS).root.querySelector('[data-testid="cost-columns"]')!;
      expect(columns.querySelectorAll('.cr-col-slot').length).toBe(3);
      expect(columns.querySelector('figcaption')?.textContent).toContain('peak 9.0M at #2 fix the build');
      TestBed.resetTestingModule();
      const plain = render('Model usage · /p\nNo model requests journaled in this window.').root;
      expect(plain.querySelector('[data-testid="cost-view-charts"]')).toBeNull();
    });
  });
});

const TURNS = [
  'By message, oldest first (subagent requests count toward the message current when they ran)',
  tableLine(30, false, 'TURN', ['REQ', '', 'INPUT', 'OUTPUT', 'CACHE R', 'CACHE W', 'TOTAL', 'QUOTA']),
  tableLine(30, false, '#1 read the logs', ['4', '', '1.0K', '2.0K', '1.0M', '0', '1.0M', '0.10%']),
  tableLine(30, false, '#2 fix the build', ['30', '', '3.0K', '40.0K', '9.0M', '0', '9.0M', '0.90%']),
  tableLine(30, false, '  + subagents (1 run)', ['9', '', '1.0K', '2.0K', '2.0M', '0', '2.0M', '0.20%']),
  tableLine(30, false, '#3 rerun tests', ['2', '', '500', '1.0K', '300.0K', '0', '301.5K', '0.03%']),
  tableLine(30, false, 'TOTAL', ['45', '', '5.5K', '45.0K', '12.3M', '0', '12.3M', '1.23%'])
].join('\n');

describe('CLI /cost report chart view', () => {
  const charts = (text: string) => chartBlocks(parseCostReport(text));

  it('reads the CLI figures as numbers', () => {
    expect(parseAmount('4552.0M')).toBe(4552.0e6);
    expect(parseAmount('15.4K')).toBe(15400);
    expect(parseAmount('520k')).toBe(520000);
    expect(parseAmount('$1,234.50')).toBe(1234.5);
    expect(parseAmount('3,893')).toBe(3893);
    expect(parseAmount('plan')).toBeNull();
    expect(parseAmount('$204.30 + 62.06%')).toBeNull();
    expect(formatShare(0.975)).toBe('97.5%');
    expect(formatShare(0.00004)).toBe('<0.1%');
  });

  it('splits the tokens and the cost with one fixed color per entity', () => {
    const [tokens, cost] = of(charts(DEFAULT_REPORT), 'split');
    expect(tokens.caption).toBe('Token mix');
    expect(tokens.parts.map(part => [part.label, part.display, part.slot])).toEqual([
      ['input', '111.9M', 1], ['output', '28.8M', 2], ['cache read', '10863.6M', 3], ['cache write', '142.9M', 4]]);
    expect(tokens.parts.reduce((sum, part) => sum + part.share, 0)).toBeCloseTo(1, 9);
    // Uncached input is the cost of input tokens, so it keeps input's color.
    expect(cost.parts.map(part => [part.label, part.display, part.slot])).toEqual([
      ['uncached input', '$47.95', 1], ['output', '$25.69', 2]]);
    expect(cost.parts[0].share).toBeCloseTo(47.95 / (47.95 + 25.69), 9);
  });

  it('ranks an account\'s models and the by-model table, keeping the window lines and one-model accounts as text', () => {
    const blocks = charts(DEFAULT_REPORT);
    const [models, table] = of(blocks, 'bars');
    expect(models.bars.map(bar => [bar.label, bar.display, bar.detail])).toEqual([
      ['claude-opus-5-5', '4552.0M', '7-day 62.06%'], ['default', '14.0M', 'quota not measured yet']]);
    // The subscription's window lines keep their meter above the bars.
    expect(of(blocks, 'lines')[0].lines.map(line => line.meter)).toEqual([73, undefined]);
    // anthropic and Unattributed each list one model: one bar is a number, so the text stays.
    expect(of(blocks, 'lines').some(block => block.lines.some(line => line.text.includes('claude-sonnet-5-5')))).toBeTrue();
    expect(table.caption).toBe('Tokens by model');
    expect(table.bars.map(bar => [bar.label, bar.display, bar.detail])).toEqual([
      ['claude-opus-5-5', '5681.1M', '39837 req · $204.30 + 62.06%'],
      ['glm-5.3', '111.7M', '614 req · plan'],
      ['claude-sonnet-4-5', '15.4K', '1 req · no account']]);
    expect(table.max).toBe(5681.1e6);
    expect(of(blocks, 'table')).toEqual([]);
  });

  it('keeps messages in time order as columns, leaving subagent roll-ups inside their message', () => {
    const [columns] = of(charts(TURNS), 'columns');
    expect(columns.caption).toBe('Tokens per message');
    expect(columns.bars.map(bar => bar.label)).toEqual(['#1 read the logs', '#2 fix the build', '#3 rerun tests']);
    expect(columns.peak.label).toBe('#2 fix the build');
  });

  it('folds rows past the cap into one Other bar', () => {
    const rows = Array.from({ length: 15 }, (_, k) =>
      ['session-' + k, String(k + 1), '', '1', '1', '1', '0', `${k + 1}.0M`, '-']);
    const text = ['By session',
      tableLine(24, false, 'SESSION', ['REQ', '', 'INPUT', 'OUTPUT', 'CACHE R', 'CACHE W', 'TOTAL', 'QUOTA']),
      ...rows.map(([label, ...values]) => tableLine(24, false, label, values))].join('\n');
    const [bars] = of(charts(text), 'bars');
    expect(bars.bars.length).toBe(MAX_BARS);
    expect(bars.bars[0].label).toBe('session-14');
    expect(bars.folded).toBe(4);
    // The four smallest: 1M + 2M + 3M + 4M.
    expect(bars.bars[MAX_BARS - 1]).toEqual(jasmine.objectContaining({ label: 'Other (4)', value: 10e6, display: '10.0M' }));
    expect(bars.bars[1].detail).toBe('14 req');

    const billionRows = Array.from({ length: 15 }, (_, k) =>
      ['session-' + k, String(k + 1), '', '1', '1', '1', '0', `${(k + 1) * 400}.0M`, '-']);
    const billionText = ['By session',
      tableLine(24, false, 'SESSION', ['REQ', '', 'INPUT', 'OUTPUT', 'CACHE R', 'CACHE W', 'TOTAL', 'QUOTA']),
      ...billionRows.map(([label, ...values]) => tableLine(24, false, label, values))].join('\n');
    const [billionBars] = of(charts(billionText), 'bars');
    // The four smallest: 400M + 800M + 1200M + 1600M = 4.0B.
    expect(billionBars.bars[MAX_BARS - 1]).toEqual(jasmine.objectContaining({ label: 'Other (4)', value: 4e9, display: '4.0B' }));
  });

  it('draws the quota report\'s single-window shares, but not several windows side by side', () => {
    const share = (header: string, rows: string[]) => charts(['Estimated share of claude 67505738 by session:', header, ...rows].join('\n'));
    const [bars] = of(share('                                          7-day', [
      '  3fbda0d5-0cb0-4308-851f-024ceae070d0      5.45%',
      '    + 2 subagent runs                       0.50%',
      '  f34e8abc-de7e-45f7-8bbe-689409d6403e      1.78%']), 'bars');
    expect(bars.caption).toBe('Share of the 7-day window');
    expect(bars.bars.map(bar => [bar.label, bar.display])).toEqual([
      ['3fbda0d5-0cb0-4308-851f-024ceae070d0', '5.45%'], ['f34e8abc-de7e-45f7-8bbe-689409d6403e', '1.78%']]);
    expect(of(share('                                          7-day      earlier*', [
      '  3fbda0d5-0cb0-4308-851f-024ceae070d0      5.45%      1.00%',
      '  f34e8abc-de7e-45f7-8bbe-689409d6403e      1.78%      0.20%']), 'bars')).toEqual([]);
  });

  it('preserves subagent shares in single-window bars, renders multi-window shares as a structured table, and adds a quota chart for By-tables', () => {
    const single = charts([
      'Estimated share of claude 67505738 by session:',
      '                                          7-day',
      '  3fbda0d5-0cb0-4308-851f-024ceae070d0      5.45%',
      '    + 2 subagent runs                       0.50%',
      '  f34e8abc-de7e-45f7-8bbe-689409d6403e      1.78%',
      '  * before the window began: estimate'
    ].join('\n'));
    const [shareBar] = of(single, 'bars');
    expect(shareBar.bars[0].detail).toBe('+ 2 subagent runs: 0.50%');
    expect(of(single, 'note').map(n => n.text)).toContain('* before the window began: estimate');

    const multi = charts([
      'Estimated share of gemini 55a0a5af by session:',
      '                                      Gemini 5h      earlier*   Gemini 7d',
      '  sess-1                                  4.50%         1.00%       0.90%',
      '    + 3 subagent runs                     0.40%         0.10%       0.08%',
      '  * before the window began: estimate'
    ].join('\n'));
    const [multiTable] = of(multi, 'table');
    expect(multiTable.columns).toEqual(['SESSION', 'Gemini 5h', 'earlier*', 'Gemini 7d']);
    expect(multiTable.rows.map(r => [r.cells[0], r.depth, r.cells[1]])).toEqual([
      ['sess-1', 0, '4.50%'], ['+ 3 subagent runs', 1, '0.40%']
    ]);
    expect(of(multi, 'note').map(n => n.text)).toContain('* before the window began: estimate');

    const bySession = charts([
      'By session (subagents roll up under their chat)',
      tableLine(36, false, 'SESSION', ['REQ', '', 'INPUT', 'OUTPUT', 'CACHE R', 'CACHE W', 'TOTAL', 'QUOTA']),
      tableLine(36, false, 'chat-a', ['20', '', '1.0K', '2.0K', '10.0M', '0', '10.0M', '5.45%']),
      tableLine(36, false, '  └ subagents (2 runs)', ['4', '', '100', '200', '1.0M', '0', '1.0M', '0.50%']),
      tableLine(36, false, 'chat-b', ['10', '', '500', '1.0K', '4.0M', '0', '4.0M', '1.78%']),
      tableLine(36, false, 'TOTAL', ['34', '', '1.6K', '3.2K', '15.0M', '0', '15.0M', '7.73%'])
    ].join('\n'));
    const barBlocks = of(bySession, 'bars');
    expect(barBlocks.map(b => b.caption)).toEqual(['Quota share by session', 'Tokens by session']);
    expect(barBlocks[0].bars.map(b => [b.label, b.display])).toEqual([
      ['chat-a', '5.45%'], ['chat-b', '1.78%'], ['chat-a · subagents (2 runs)', '0.50%']
    ]);
    expect(barBlocks[1].bars[0].detail).toContain('└ subagents (2 runs): 0.50%');
  });

  it('leaves a one-row table and a one-part split as text', () => {
    const text = ['Tokens     3  (input 3 · output 0 · cache read 0 · cache write 0)', '', 'By model',
      tableLine(24, false, 'MODEL', ['REQ', '', 'INPUT', 'OUTPUT', 'CACHE R', 'CACHE W', 'TOTAL', 'QUOTA']),
      tableLine(24, false, 'm', ['1', '', '3', '0', '0', '0', '3', '-']),
      tableLine(24, false, 'TOTAL', ['1', '', '3', '0', '0', '0', '3', '-'])].join('\n');
    const blocks = charts(text);
    expect(of(blocks, 'split')).toEqual([]);
    expect(of(blocks, 'bars')).toEqual([]);
    expect(of(blocks, 'table').length).toBe(1);
  });
});

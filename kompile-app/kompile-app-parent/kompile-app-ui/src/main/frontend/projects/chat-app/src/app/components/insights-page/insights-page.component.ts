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
import { ChangeDetectionStrategy, ChangeDetectorRef, Component, OnDestroy, OnInit, Optional } from '@angular/core';
import { CommonModule } from '@angular/common';
import { HttpErrorResponse } from '@angular/common/http';
import { FormsModule } from '@angular/forms';
import { ActivatedRoute, ParamMap, Router } from '@angular/router';
import { MatButtonModule } from '@angular/material/button';
import { MatCheckboxModule } from '@angular/material/checkbox';
import { MatDialog, MatDialogModule } from '@angular/material/dialog';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatIconModule } from '@angular/material/icon';
import { MatInputModule } from '@angular/material/input';
import { MatProgressBarModule } from '@angular/material/progress-bar';
import { MatSelectModule } from '@angular/material/select';
import { MatTabsModule } from '@angular/material/tabs';
import { Subscription } from 'rxjs';
import { ToolCallChartComponent } from '@shared/components/tool-call-chart/tool-call-chart.component';
import { ToolCallSeriesChart } from '@shared/models/api-models';
import { ToolUsageDetailsComponent } from '../tool-usage-details/tool-usage-details.component';
import { CostReportComponent, parseAmount, parseCostReport } from '../cost-report/cost-report.component';
import { DashboardReportComponent } from '../dashboard-report/dashboard-report.component';
import { EvalReportSummary, HarnessEvalsService } from '../evals-page/evals-page.service';
import {
  WorkspaceFolderDialogComponent,
  WorkspaceFolderDialogData,
  WorkspaceFolderDialogResult
} from '../workspace-folder-dialog/workspace-folder-dialog.component';
import {
  HarnessReportCommandResult, InsightsSettings, InsightsSettingsView, InsightsTopicReport, LocalAgentChatService
} from '@shared/services/local-agent-chat.service';

/** One tab: an insights topic, what its report covers, and a question it answers. */
export interface InsightsTopic {
  id: string;
  label: string;
  about: string;
  example: string;
}

/** The topics the CLI's insights tool answers, in the order the tool lists them. */
export const INSIGHTS_TOPICS: readonly InsightsTopic[] = [
  { id: 'overview', label: 'Overview', about: 'Every topic\'s headline, side by side.', example: 'last 30 days' },
  { id: 'judge', label: 'Judge',
    about: 'Judge verdicts: flags, stops, blocked turns, overrides and the most-flagged tools.',
    example: 'flags for bash' },
  { id: 'tools', label: 'Tools',
    about: 'Locally measured tool tokens and call provenance, or counts, errors and p50/p95 latency.',
    example: 'tokens last 7 days' },
  { id: 'tests', label: 'Tests',
    about: 'Test milestones: pass rate and latest result per module, failing test classes and known regressions.',
    example: 'the core tests' },
  { id: 'crawl', label: 'Crawls',
    about: 'Crawl jobs with their progress, counts and errors, and the project\'s knowledge bases.',
    example: 'for docs' },
  { id: 'graph', label: 'Graphs',
    about: 'The project\'s knowledge graphs and the server\'s fact sheets, their predicates and entity types, '
      + 'and the relations around a node.',
    example: 'around Alice' },
  { id: 'cost', label: 'Cost & Usage',
    about: 'Run CLI /cost and /usage queries with interactive charts, quota meters, and drill-down tables across models, agents, sessions, vendors, and accounts.',
    example: '7d --by model' },
  { id: 'dashboard', label: 'Dashboard',
    about: 'Run any CLI /dashboard topic (summary, tokens, tasks, processes, tools, judge, tests, disk, messages, crawl, graph, timeline) directly from the web.',
    example: 'tokens' }
];

export const COST_SPANS: readonly { value: string; label: string }[] = [
  { value: '24h', label: 'Last 24 hours (24h)' },
  { value: 'today', label: 'Today' },
  { value: 'yesterday', label: 'Yesterday' },
  { value: '7d', label: 'Last 7 days (7d)' },
  { value: '30d', label: 'Last 30 days (30d)' },
  { value: '90d', label: 'Last 90 days (90d)' }
];

export const COST_GROUP_BY: readonly { value: string; label: string }[] = [
  { value: '', label: 'Default (by session)' },
  { value: 'model', label: 'By model' },
  { value: 'subagent', label: 'By subagent' },
  { value: 'agent', label: 'By agent' },
  { value: 'day', label: 'By day' },
  { value: 'turn', label: 'By turn' },
  { value: 'vendor', label: 'By vendor' },
  { value: 'account', label: 'By account' },
  { value: 'source', label: 'By source' },
  { value: 'tool', label: 'By tool' },
  { value: 'turn,tool', label: 'By turn + tool' },
  { value: 'model,agent', label: 'By model + agent' },
  { value: 'day,model', label: 'By day + model' }
];

export const CLI_DASHBOARD_TOPICS: readonly { id: string; label: string; about: string; supportsWindow?: boolean }[] = [
  { id: 'summary', label: 'Summary', about: 'Project-wide overview across judge, tools, tests, disk, messages, crawls, and graphs.', supportsWindow: true },
  { id: 'tokens', label: 'Tokens', about: 'Project token usage, estimated cost, model shares, subagent runs, and tool-token breakdown.', supportsWindow: true },
  { id: 'tasks', label: 'Tasks', about: 'Persisted todo tasks and subagent runs across recent sessions or a selected session.' },
  { id: 'processes', label: 'Processes', about: 'Managed background processes, coordinated agents, and registered instances.' },
  { id: 'tools', label: 'Tools', about: 'Tool call counts, errors, latency, and token provenance.', supportsWindow: true },
  { id: 'judge', label: 'Judge', about: 'Enforcer verdicts, flags, stops, blocked turns, overrides, and most-flagged tools.', supportsWindow: true },
  { id: 'tests', label: 'Tests', about: 'Test milestones, module pass rates, failing classes, and known regressions.', supportsWindow: true },
  { id: 'disk', label: 'Disk', about: 'Filesystem free space, ~/.kompile directory breakdown, and managed caches.' },
  { id: 'messages', label: 'Messages', about: 'Edit-coordinator pending mailboxes and acked message latencies.', supportsWindow: true },
  { id: 'crawl', label: 'Crawl', about: 'Crawl jobs, progress, errors, and project knowledge bases.', supportsWindow: true },
  { id: 'graph', label: 'Graph', about: 'Knowledge graphs, fact sheets, predicates, entity types, and neighborhoods.' },
  { id: 'timeline', label: 'Timeline', about: 'Project bucketed token usage timeline or per-session activity journal.', supportsWindow: true }
];

export const DASHBOARD_WINDOWS: readonly { value: string; label: string }[] = [
  { value: '', label: 'Topic default' },
  { value: 'last 24 hours', label: 'Last 24 hours' },
  { value: 'last 7 days', label: 'Last 7 days' },
  { value: 'last 30 days', label: 'Last 30 days' },
  { value: 'all time', label: 'All time' }
];

/** The windows the page offers; a question can name any other ("last 3 days", "this month"). */
export const INSIGHTS_WINDOWS: readonly { value: string; label: string }[] = [
  { value: '', label: 'Topic default' },
  { value: 'today', label: 'Today' },
  { value: 'last 24 hours', label: 'Last 24 hours' },
  { value: 'last 7 days', label: 'Last 7 days' },
  { value: 'last 30 days', label: 'Last 30 days' },
  { value: 'all time', label: 'All time' }
];

/** How often the shown report is read again while auto-refresh is on and the page is visible. */
export const AUTO_REFRESH_MS = 10_000;

/** What a tab shows: its question, and the report last read for it. */
interface TopicState {
  question: string;
  report?: InsightsTopicReport;
  /** The report's text under its headline, as the terminal prints it. */
  text?: string;
  /** The read the report answers: topic, question and directory. */
  reportKey?: string;
  /** The read in flight, or the last one when it answered; a failed read leaves none. */
  readKey?: string;
  error?: string;
  loading: boolean;
  readAt?: Date;
  inFlight?: Subscription;
}

/** One insights.json limit as the form edits it. */
interface SettingField {
  key: Exclude<keyof InsightsSettings, 'sessionPanel'>;
  label: string;
  hint: string;
  /** Edited in MiB, saved in bytes. */
  mebibytes?: boolean;
  /** int fields stop at 2^31 - 1; byte counts are longs. */
  max: number;
}

const MIB = 1024 * 1024;
const MAX_INT = 2_147_483_647;

/** The limits the form edits, in the order insights.json lists them. */
export const INSIGHTS_SETTING_FIELDS: readonly SettingField[] = [
  { key: 'defaultWindowDays', label: 'Default window (days)', hint: 'The window when a question names none',
    max: MAX_INT },
  { key: 'maxRows', label: 'Table rows', hint: 'Rows in a ranked table', max: MAX_INT },
  { key: 'maxExamples', label: 'Examples', hint: 'Recent examples under a table, such as the newest judge flags',
    max: MAX_INT },
  { key: 'maxSessions', label: 'Judge sessions', hint: 'Judge session logs read per report, newest first',
    max: MAX_INT },
  { key: 'maxBytesPerFile', label: 'Judge log tail (MiB)', hint: 'Read from the end of each judge session log',
    mebibytes: true, max: Number.MAX_SAFE_INTEGER },
  { key: 'maxToolIndexBytes', label: 'Tool-call index tail (MiB)',
    hint: 'Read from the end of the tool-call index; 256 MiB holds about a month of calls',
    mebibytes: true, max: Number.MAX_SAFE_INTEGER },
  { key: 'sparklineBuckets', label: 'Chart points', hint: 'Points in a sparkline and in a chart series',
    max: MAX_INT }
];

type SettingsForm = Record<SettingField['key'], string> & { sessionPanel: boolean };

/**
 * The chat app's insights page: one tab per topic of the CLI's insights tool — judge verdicts,
 * tool calls, test milestones, crawls and knowledge graphs — each read across the project's chat
 * sessions, with a question that narrows it and a window. A report is drawn as the tool's chart
 * above the text the terminal prints. Reads happen when a tab is opened or asked, on Refresh, and
 * every 10 seconds by default while auto-refresh is on and the page is visible; the topic, question, window
 * and directory stay in the URL, so a report can be bookmarked or opened from a chat.
 */
@Component({
  selector: 'app-insights-page',
  standalone: true,
  imports: [
    CommonModule, FormsModule, MatButtonModule, MatCheckboxModule, MatDialogModule, MatFormFieldModule, MatIconModule, MatInputModule,
    MatProgressBarModule, MatSelectModule, MatTabsModule, ToolCallChartComponent, ToolUsageDetailsComponent,
    CostReportComponent, DashboardReportComponent
  ],
  changeDetection: ChangeDetectionStrategy.OnPush,
  templateUrl: './insights-page.component.html',
  styleUrls: ['./insights-page.component.css']
})
export class InsightsPageComponent implements OnInit, OnDestroy {
  readonly topics = INSIGHTS_TOPICS;
  readonly windows = INSIGHTS_WINDOWS;
  readonly settingFields = INSIGHTS_SETTING_FIELDS;
  readonly costSpans = COST_SPANS;
  readonly costGroupByOptions = COST_GROUP_BY;
  readonly dashboardTopics = CLI_DASHBOARD_TOPICS;
  readonly dashboardWindows = DASHBOARD_WINDOWS;

  // Cost & Usage query state
  costSpan = '7d';
  costQuota = false;
  costBy = '';
  costScope: '' | 'main' | 'subagents' | 'judge' = '';
  costAllProjects = true;
  private costAllProjectsTouched = false;
  costAgent = '';
  costModel = '';
  costVendor = '';
  costAccount = '';
  costSession = '';
  costExtraArgs = '';
  costLoading = false;
  costError = '';
  costResult: HarnessReportCommandResult | null = null;
  costReadAt?: Date;
  costTrendLoading = false;
  costTrendError = '';
  costTrendCharts: ToolCallSeriesChart[] = [];
  costTrendCommand = '';
  usageLoading = false;
  usageError = '';
  usageResult: HarnessReportCommandResult | null = null;
  private costRead?: Subscription;
  private costTrendRead?: Subscription;
  private usageRead?: Subscription;
  private costReadKey?: string;
  private costTrendReadKey?: string;
  private usageReadKey?: string;

  // CLI Dashboard query state
  dashboardTopic = 'summary';
  dashboardSpan = '';
  dashboardToolsMode: '' | 'tokens' = '';
  dashboardTimelineMode: 'tokens' | 'session' = 'tokens';
  dashboardToolFilter = '';
  dashboardCallFilter = '';
  dashboardToolOffset = 0;
  dashboardArgs = '';
  dashboardSession = '';
  dashboardLoading = false;
  dashboardError = '';
  dashboardResult: HarnessReportCommandResult | null = null;
  dashboardReadAt?: Date;
  private dashboardRead?: Subscription;
  private dashboardReadKey?: string;

  activeId = INSIGHTS_TOPICS[0].id;
  window = '';
  workingDirectory = '';
  autoRefresh = true;
  private readonly detailReads = new Subscription();
  detailError = '';

  readContentPage(request: { sessionId: string; invocationId: string;
    field: 'arguments' | 'output' | 'rawOutput' | 'structured'; offset: number }): void {
    const report = this.state.report;
    this.detailError = '';
    this.detailReads.add(this.chatService.getToolInvocationPage(request.sessionId, request.invocationId, request.field, request.offset)
      .subscribe({
        next: page => {
          if (this.destroyed || this.state.report !== report) return;
          const call = report?.usage?.calls.find(row => row.sessionId === request.sessionId && row.invocationId === request.invocationId)
            ?? report?.usage?.catalog?.calls.find(row => row.sessionId === request.sessionId && row.id === request.invocationId);
          if (call?.detail) {
            call.detail[request.field] = page;
            report!.usage = { ...report!.usage! };
            this.render();
          }
        },
        error: error => { if (!this.destroyed && this.state.report === report) { this.detailError = failure(error, 'Invocation content could not be read'); this.render(); } }
      }));
  }
  readonly states: Record<string, TopicState> = Object.fromEntries(
    INSIGHTS_TOPICS.map(topic => [topic.id, { question: topic.id === 'tools' ? 'tokens' : '', loading: false } as TopicState]));

  toolFilter = '';
  sessionFilter = '';
  callFilter = '';
  toolOffset = 0;

  get tokenMode(): boolean {
    return this.activeId === 'tools' && /\btokens\b/i.test(this.state.question);
  }

  /** The URL question is the source of truth, including when arriving from the session drawer. */
  private readToolFilters(): void {
    const question = this.states['tools'].question;
    const selector = (name: string) => new RegExp(`(?:^|\\s)${name}:([^\\s,]+)`).exec(question)?.[1] ?? '';
    this.toolFilter = selector('tool');
    this.sessionFilter = selector('session');
    this.callFilter = selector('call');
    const offset = Number(selector('offset'));
    this.toolOffset = Number.isSafeInteger(offset) && offset >= 0 ? offset : 0;
  }

  setToolMode(tokens: boolean): void {
    let context = this.states['tools'].question.replace(/\btokens\b|counts and latency/gi, '').trim();
    if (!tokens) context = context.replace(/(?:^|\s)(?:tool|call|offset):[^\s,]+/g, '').trim();
    this.states['tools'].question = [tokens ? 'tokens' : 'counts and latency', context].filter(Boolean).join(' ');
    this.readToolFilters();
    this.ask();
  }

  filterTools(kind: 'tool' | 'session' | 'call', value: string): void {
    if (kind === 'tool') this.toolFilter = value;
    if (kind === 'session') this.sessionFilter = value;
    this.callFilter = kind === 'call' ? value : '';
    this.applyToolFilters();
  }

  applyToolFilters(offset = 0): void {
    const base = this.states['tools'].question.replace(/counts and latency/gi, 'tokens')
      .replace(/(?:^|\s)(?:tool|session|call|offset):[^\s,]+/g, '').trim() || 'tokens';
    const filters = [this.sessionFilter.trim() && `session:${this.sessionFilter.trim()}`,
      this.toolFilter.trim() && `tool:${this.toolFilter.trim()}`,
      this.callFilter.trim() && `call:${this.callFilter.trim()}`,
      offset > 0 && `offset:${offset}`].filter(Boolean);
    this.states['tools'].question = [base, ...filters].join(' ');
    this.ask();
  }

  backToolFilter(): void {
    if (this.callFilter) this.callFilter = '';
    else if (this.sessionFilter) this.sessionFilter = '';
    else this.toolFilter = '';
    this.applyToolFilters();
  }

  resetToolFilters(): void {
    this.toolFilter = this.sessionFilter = this.callFilter = '';
    this.applyToolFilters();
  }

  settingsView?: InsightsSettingsView;
  settingsForm?: SettingsForm;
  /** The form as loaded or last saved, so only fields the user changed are written. */
  private settingsLoaded?: SettingsForm;
  settingsLoading = false;
  settingsSaving = false;
  settingsError?: string;
  settingsStatus?: string;

  private readonly subscriptions = new Subscription();
  private settingsRead?: Subscription;
  private timer?: ReturnType<typeof setTimeout>;
  private destroyed = false;
  private readonly onVisibilityChange = () => {
    if (document.visibilityState === 'hidden') this.clearTimer();
    else if (this.autoRefresh) this.refresh();
  };

  latestLongContextReport: EvalReportSummary | null = null;

  constructor(
    private readonly chatService: LocalAgentChatService,
    private readonly route: ActivatedRoute,
    private readonly router: Router,
    private readonly cdr: ChangeDetectorRef,
    @Optional() private readonly dialog?: MatDialog,
    @Optional() private readonly evalsService?: HarnessEvalsService
  ) {}

  openLongContextEval(suite = 'long-context-economics', reportId?: string): void {
    const queryParams: Record<string, string> = { suite };
    if (reportId) {
      queryParams['report'] = reportId;
    }
    void this.router.navigate(['/evals'], { queryParams });
  }

  browseProjectDirectory(): void {
    if (!this.dialog) return;
    const ref = this.dialog.open<WorkspaceFolderDialogComponent, WorkspaceFolderDialogData, WorkspaceFolderDialogResult>(
      WorkspaceFolderDialogComponent,
      {
        width: '640px',
        maxWidth: '94vw',
        data: {
          mode: 'pick-path',
          initialPath: this.workingDirectory.trim() || undefined,
          title: 'Select Project Directory',
          subtitle: 'Choose a project directory for this insights query.',
          confirmLabel: 'Select Directory'
        }
      }
    );
    this.subscriptions.add(ref.afterClosed().subscribe(result => {
      if (result?.path) {
        this.workingDirectory = result.path;
        if (this.activeId === 'cost' && !this.costAllProjectsTouched) {
          this.costAllProjects = false;
        }
        this.render();
      }
    }));
  }

  get activeTopic(): InsightsTopic {
    return INSIGHTS_TOPICS.find(topic => topic.id === this.activeId) ?? INSIGHTS_TOPICS[0];
  }

  get state(): TopicState {
    return this.states[this.activeId];
  }

  ngOnInit(): void {
    this.subscriptions.add(this.route.queryParamMap.subscribe(params => {
      this.applyParams(params);
      this.show(false);
    }));
    if (this.evalsService) {
      this.subscriptions.add(
        this.evalsService.listReports('long-context', undefined, 5).subscribe({
          next: res => {
            this.latestLongContextReport = (res.reports && res.reports.length > 0) ? res.reports[0] : null;
            this.render();
          },
          error: () => {
            this.latestLongContextReport = null;
          }
        })
      );
    }
    document.addEventListener('visibilitychange', this.onVisibilityChange);
  }

  ngOnDestroy(): void {
    this.destroyed = true;
    this.subscriptions.unsubscribe();
    this.detailReads.unsubscribe();
    Object.values(this.states).forEach(state => state.inFlight?.unsubscribe());
    this.costRead?.unsubscribe();
    this.costTrendRead?.unsubscribe();
    this.usageRead?.unsubscribe();
    this.dashboardRead?.unsubscribe();
    this.settingsRead?.unsubscribe();
    this.clearTimer();
    document.removeEventListener('visibilitychange', this.onVisibilityChange);
  }

  /**
   * Opens a topic's tab, reading its report unless the one it shows answers the same read. The
   * read starts before the URL changes, so the query-parameter echo finds it already under way.
   */
  select(id: string): void {
    if (!this.states[id] || id === this.activeId) return;
    this.activeId = id;
    this.show(false);
    this.writeParams();
  }

  /** Reads the open tab's report for its question, even when it already shows that read. */
  ask(): void {
    if (this.activeId === 'tools') this.readToolFilters();
    this.show(true);
    this.writeParams();
  }

  onWindowChange(): void {
    this.ask();
  }

  refresh(): void {
    this.show(true);
  }

  onAutoRefreshChange(): void {
    if (this.autoRefresh) this.refresh();
    else this.clearTimer();
  }

  /** The settings disclosure loads insights.json the first time it opens. */
  onSettingsToggle(event: Event): void {
    if ((event.target as HTMLDetailsElement).open && !this.settingsView && !this.settingsLoading) {
      this.loadSettings();
    }
  }

  loadSettings(): void {
    this.settingsRead?.unsubscribe();
    this.settingsLoading = true;
    this.settingsError = undefined;
    this.settingsStatus = undefined;
    this.cdr.markForCheck();
    this.settingsRead = this.chatService.getInsightsSettings().subscribe({
      next: view => {
        this.applySettings(view);
        this.settingsLoading = false;
        this.render();
      },
      error: (error: unknown) => {
        this.settingsError = failure(error, 'Insights settings could not be read');
        this.settingsLoading = false;
        this.render();
      }
    });
  }

  /** Fills the form with the defaults; nothing is written until Save. */
  useDefaults(): void {
    if (!this.settingsView) return;
    this.settingsForm = toForm(this.settingsView.defaults);
    this.settingsStatus = 'Defaults filled in; Save writes the ones that differ.';
    this.settingsError = undefined;
  }

  /** Writes the fields the user changed to insights.json, then reads every tab again. */
  saveSettings(): void {
    if (!this.settingsForm || !this.settingsLoaded || this.settingsSaving) return;
    const changes: Partial<InsightsSettings> = {};
    for (const field of INSIGHTS_SETTING_FIELDS) {
      const shown = this.settingsForm[field.key].trim();
      if (shown === this.settingsLoaded[field.key]) continue;
      const value = parseSetting(field, shown);
      if (typeof value === 'string') {
        this.settingsError = value;
        this.settingsStatus = undefined;
        return;
      }
      changes[field.key] = value;
    }
    if (this.settingsForm.sessionPanel !== this.settingsLoaded.sessionPanel) {
      changes.sessionPanel = this.settingsForm.sessionPanel;
    }
    if (Object.keys(changes).length === 0) {
      this.settingsError = undefined;
      this.settingsStatus = 'Nothing changed.';
      return;
    }
    this.settingsSaving = true;
    this.settingsError = undefined;
    this.settingsStatus = undefined;
    this.cdr.markForCheck();
    this.subscriptions.add(this.chatService.saveInsightsSettings(changes).subscribe({
      next: view => {
        this.applySettings(view);
        this.settingsSaving = false;
        this.settingsStatus = `Saved to ${view.file}.`;
        // Every report keeps to these limits, so the ones already shown are stale.
        Object.values(this.states).forEach(state => state.readKey = undefined);
        this.show(true);
        this.render();
      },
      error: (error: unknown) => {
        this.settingsError = failure(error, 'Insights settings could not be saved');
        this.settingsSaving = false;
        this.render();
      }
    }));
  }

  private applySettings(view: InsightsSettingsView): void {
    this.settingsView = view;
    this.settingsForm = toForm(view.settings);
    this.settingsLoaded = { ...this.settingsForm };
  }

  private hasDashboardTopicParam = false;

  private applyParams(params: ParamMap): void {
    const topic = params.get('topic');
    if (topic && this.states[topic]) this.activeId = topic;
    const dashTopic = params.get('dashboardTopic');
    this.hasDashboardTopicParam = dashTopic !== null;
    if (dashTopic && CLI_DASHBOARD_TOPICS.some(t => t.id === dashTopic)) this.dashboardTopic = dashTopic;
    const question = params.get('question');
    if (question !== null) this.state.question = question;
    const window = params.get('window');
    if (window !== null && INSIGHTS_WINDOWS.some(option => option.value === window)) this.window = window;
    const directory = params.get('workingDirectory');
    if (directory !== null) {
      this.workingDirectory = directory;
      if (!this.costAllProjectsTouched) {
        this.costAllProjects = !directory.trim();
      }
    }
    if (this.activeId === 'tools') this.readToolFilters();
  }

  /** Keeps the URL on what the page shows; replacing the entry keeps Back for leaving the page. */
  private writeParams(): void {
    const queryParams: Record<string, string | null> = {
      topic: this.activeId,
      question: this.state.question.trim() || null,
      window: this.window || null,
      workingDirectory: this.workingDirectory.trim() || null
    };
    if (this.activeId === 'dashboard') {
      queryParams['dashboardTopic'] = this.dashboardTopic;
    } else if (this.hasDashboardTopicParam) {
      queryParams['dashboardTopic'] = null;
    }
    this.router.navigate([], {
      relativeTo: this.route,
      queryParams,
      queryParamsHandling: 'merge',
      replaceUrl: true
    });
  }

  /** Assembles the CLI /cost arguments from the query builder controls. */
  get costCommandArgs(): string {
    const parts: string[] = [];
    if (this.costSpan) parts.push(this.costSpan);
    if (this.costQuota) parts.push('quota');
    if (this.costScope) parts.push(this.costScope);
    if (this.costBy) parts.push('--by', this.costBy);
    if (this.costSession.trim()) parts.push('--session', this.costSession.trim());
    if (this.costAgent.trim()) parts.push(`agent=${this.costAgent.trim()}`);
    if (this.costModel.trim()) parts.push(`model=${this.costModel.trim()}`);
    if (this.costVendor.trim()) parts.push(`vendor=${this.costVendor.trim()}`);
    if (this.costAccount.trim()) parts.push(`account=${this.costAccount.trim()}`);
    if (this.costAllProjects) parts.push('--all-projects');
    if (this.costExtraArgs.trim()) parts.push(this.costExtraArgs.trim());
    return parts.join(' ');
  }

  /** Assembles the companion daily /cost arguments used to plot tokens, requests, and cost/quota over time. */
  get costTrendCommandArgs(): string {
    const parts: string[] = [];
    const span = !this.costSpan || ['24h', 'today', 'yesterday'].includes(this.costSpan) ? '7d' : this.costSpan;
    parts.push(span);
    if (this.costScope) parts.push(this.costScope);
    parts.push('--by', 'day');
    if (this.costSession.trim()) parts.push('--session', this.costSession.trim());
    if (this.costAgent.trim()) parts.push(`agent=${this.costAgent.trim()}`);
    if (this.costModel.trim()) parts.push(`model=${this.costModel.trim()}`);
    if (this.costVendor.trim()) parts.push(`vendor=${this.costVendor.trim()}`);
    if (this.costAccount.trim()) parts.push(`account=${this.costAccount.trim()}`);
    if (this.costAllProjects) parts.push('--all-projects');
    if (this.costExtraArgs.trim()) parts.push(this.costExtraArgs.trim());
    return parts.join(' ');
  }

  onCostAllProjectsChange(): void {
    this.costAllProjectsTouched = true;
    this.runCostQuery();
  }

  applyCostPreset(preset: 'overview' | 'by-day' | 'quota-sessions' | 'quota-models' | 'quota-subagents'): void {
    if (preset === 'overview') {
      this.costSpan = '7d';
      this.costQuota = false;
      this.costBy = '';
      this.costScope = '';
    } else if (preset === 'by-day') {
      this.costSpan = '7d';
      this.costQuota = false;
      this.costBy = 'day';
      this.costScope = '';
    } else if (preset === 'quota-sessions') {
      this.costSpan = '7d';
      this.costQuota = true;
      this.costBy = '';
      this.costScope = '';
    } else if (preset === 'quota-models') {
      this.costSpan = '7d';
      this.costQuota = true;
      this.costBy = 'model';
      this.costScope = '';
    } else if (preset === 'quota-subagents') {
      this.costSpan = '7d';
      this.costQuota = true;
      this.costBy = 'subagent';
      this.costScope = '';
    }
    this.runCostQuery();
  }

  get costCommandPreview(): string {
    const args = this.costCommandArgs;
    return args ? `/cost ${args}` : '/cost';
  }

  get activeDashboardTopic() {
    return CLI_DASHBOARD_TOPICS.find(t => t.id === this.dashboardTopic) ?? CLI_DASHBOARD_TOPICS[0];
  }

  get dashboardCommandArgs(): string {
    const parts: string[] = [];
    if (this.dashboardTopic === 'timeline' && this.dashboardTimelineMode === 'tokens' && !this.dashboardSession.trim()) {
      parts.push('tokens');
    }
    if (this.dashboardTopic === 'tools' && this.dashboardToolsMode === 'tokens') {
      parts.push('tokens');
    }
    if (this.activeDashboardTopic.supportsWindow && this.dashboardSpan) {
      parts.push(this.dashboardSpan);
    }
    if (this.dashboardTopic === 'tools' || this.dashboardTopic === 'tokens') {
      if (this.dashboardToolFilter.trim()) parts.push(`tool:${this.dashboardToolFilter.trim()}`);
      if (this.dashboardCallFilter.trim()) parts.push(`call:${this.dashboardCallFilter.trim()}`);
      if (this.dashboardToolOffset > 0) parts.push(`offset:${this.dashboardToolOffset}`);
    }
    if (this.dashboardArgs.trim()) parts.push(this.dashboardArgs.trim());
    return parts.join(' ');
  }

  get dashboardCommandPreview(): string {
    const args = this.dashboardCommandArgs;
    return args ? `/dashboard ${this.dashboardTopic} ${args}` : `/dashboard ${this.dashboardTopic}`;
  }

  runCostQuery(forceTrend = false): void {
    this.costRead?.unsubscribe();
    this.costLoading = true;
    this.costError = '';
    this.cdr.markForCheck();
    const args = this.costCommandArgs;
    const trendArgs = this.costTrendCommandArgs;
    const session = this.costSession.trim() || undefined;
    const dir = this.workingDirectory.trim() || undefined;
    this.costReadKey = JSON.stringify([args, session ?? '', dir ?? '']);
    const sameAsTrend = this.costBy === 'day' && args === trendArgs;
    if (!sameAsTrend) {
      this.runCostTrendQuery(trendArgs, session, dir, forceTrend);
    } else {
      this.costTrendRead?.unsubscribe();
      this.costTrendLoading = false;
      this.costTrendError = '';
      this.costTrendCommand = `/cost ${trendArgs}`;
      this.costTrendReadKey = JSON.stringify([trendArgs, session ?? '', dir ?? '']);
    }
    this.costRead = this.chatService.getCostReport(args || undefined, session, dir).subscribe({
      next: res => {
        this.costResult = res;
        this.costReadAt = new Date();
        if (!res.ok) this.costError = res.text || 'Cost query failed';
        if (sameAsTrend) {
          this.costTrendCharts = res.ok ? buildCostTrendCharts(res.text) : [];
        }
        this.costLoading = false;
        this.render();
      },
      error: (err: unknown) => {
        this.costError = failure(err, 'Cost query could not be run');
        this.costReadKey = undefined;
        this.costLoading = false;
        this.render();
      }
    });
  }

  private runCostTrendQuery(trendArgs: string, session: string | undefined, dir: string | undefined, force: boolean): void {
    const key = JSON.stringify([trendArgs, session ?? '', dir ?? '']);
    if (!force && this.costTrendReadKey === key) {
      return;
    }
    this.costTrendRead?.unsubscribe();
    this.costTrendReadKey = key;
    this.costTrendCommand = `/cost ${trendArgs}`;
    this.costTrendLoading = true;
    this.costTrendError = '';
    this.costTrendRead = this.chatService.getCostReport(trendArgs, session, dir).subscribe({
      next: res => {
        this.costTrendCharts = res.ok ? buildCostTrendCharts(res.text) : [];
        this.costTrendError = res.ok ? '' : (res.text || 'Daily trend query failed');
        this.costTrendLoading = false;
        this.render();
      },
      error: (err: unknown) => {
        this.costTrendError = failure(err, 'Daily trend could not be loaded');
        this.costTrendReadKey = undefined;
        this.costTrendLoading = false;
        this.render();
      }
    });
  }

  runUsageAlarmsQuery(): void {
    this.costRead?.unsubscribe();
    this.costLoading = true;
    this.costError = '';
    this.cdr.markForCheck();
    const dir = this.workingDirectory.trim() || undefined;
    this.costReadKey = undefined;
    this.costRead = this.chatService.getCostReport('alarms', undefined, dir).subscribe({
      next: res => {
        this.costResult = res;
        this.costReadAt = new Date();
        if (!res.ok) this.costError = res.text || 'Usage alarms query failed';
        this.costLoading = false;
        this.render();
      },
      error: (err: unknown) => {
        this.costError = failure(err, 'Usage alarms query could not be run');
        this.costLoading = false;
        this.render();
      }
    });
  }

  runUsageQuery(): void {
    this.usageRead?.unsubscribe();
    this.usageLoading = true;
    this.usageError = '';
    this.cdr.markForCheck();
    const dir = this.workingDirectory.trim() || undefined;
    this.usageReadKey = dir ?? '';
    this.usageRead = this.chatService.getUsageReport(dir).subscribe({
      next: res => {
        this.usageResult = res;
        if (!res.ok) this.usageError = res.text || 'Vendor usage check failed';
        this.usageLoading = false;
        this.render();
      },
      error: (err: unknown) => {
        this.usageError = failure(err, 'Vendor usage could not be read');
        this.usageReadKey = undefined;
        this.usageLoading = false;
        this.render();
      }
    });
  }

  selectDashboardTopic(topicId: string): void {
    if (!CLI_DASHBOARD_TOPICS.some(t => t.id === topicId)) return;
    this.dashboardTopic = topicId;
    this.dashboardToolFilter = '';
    this.dashboardCallFilter = '';
    this.dashboardToolOffset = 0;
    this.writeParams();
    this.runDashboardQuery();
  }

  onDashboardToolFilter(event: { kind: 'tool' | 'session' | 'call'; value: string }): void {
    if (event.kind === 'tool') this.dashboardToolFilter = event.value;
    if (event.kind === 'session') this.dashboardSession = event.value;
    this.dashboardCallFilter = event.kind === 'call' ? event.value : '';
    this.dashboardToolOffset = 0;
    if (this.dashboardTopic === 'tools') this.dashboardToolsMode = 'tokens';
    this.runDashboardQuery();
  }

  onDashboardToolPage(offset: number): void {
    this.dashboardToolOffset = Math.max(0, offset);
    this.runDashboardQuery();
  }

  readDashboardContentPage(request: {
    sessionId: string;
    invocationId: string;
    field: 'arguments' | 'output' | 'rawOutput' | 'structured';
    offset: number;
  }): void {
    const result = this.dashboardResult;
    const usage = result?.data?.usage;
    if (!usage) return;
    this.detailReads.add(
      this.chatService.getToolInvocationPage(request.sessionId, request.invocationId, request.field, request.offset).subscribe({
        next: page => {
          if (this.destroyed || this.dashboardResult !== result) return;
          const call = usage.calls?.find((row: any) => row.sessionId === request.sessionId && row.invocationId === request.invocationId)
            ?? usage.catalog?.calls?.find((row: any) => row.sessionId === request.sessionId && row.id === request.invocationId);
          if (call?.detail) {
            call.detail[request.field] = page;
            result!.data = { ...result!.data, usage: { ...usage } };
            this.render();
          }
        },
        error: () => { /* keep existing content */ }
      })
    );
  }

  runDashboardQuery(): void {
    this.dashboardRead?.unsubscribe();
    this.dashboardLoading = true;
    this.dashboardError = '';
    this.cdr.markForCheck();
    const args = this.dashboardCommandArgs || undefined;
    const session = this.dashboardSession.trim() || undefined;
    const dir = this.workingDirectory.trim() || undefined;
    this.dashboardReadKey = JSON.stringify([this.dashboardTopic, args ?? '', session ?? '', dir ?? '']);
    this.dashboardRead = this.chatService.getDashboardReport(this.dashboardTopic, args, session, dir).subscribe({
      next: res => {
        this.dashboardResult = res;
        this.dashboardReadAt = new Date();
        if (!res.ok) this.dashboardError = res.text || 'Dashboard query failed';
        this.dashboardLoading = false;
        this.render();
      },
      error: (err: unknown) => {
        this.dashboardError = failure(err, 'Dashboard query could not be run');
        this.dashboardReadKey = undefined;
        this.dashboardLoading = false;
        this.render();
      }
    });
  }

  /**
   * Reads the open tab. Unless forced, a tab whose report answers this read, or is being read
   * for it, keeps it; a read for another question first clears the old answer away.
   */
  private show(force: boolean): void {
    if (this.destroyed) return;
    const topic = this.activeId;
    if (topic === 'cost') {
      this.clearTimer();
      const costKey = JSON.stringify([this.costCommandArgs, this.costSession.trim(), this.workingDirectory.trim()]);
      const usageKey = this.workingDirectory.trim();
      if (force || this.costReadKey !== costKey) this.runCostQuery(force);
      if (force || this.usageReadKey !== usageKey) this.runUsageQuery();
      return;
    }
    if (topic === 'dashboard') {
      this.clearTimer();
      const dashKey = JSON.stringify([
        this.dashboardTopic, this.dashboardCommandArgs, this.dashboardSession.trim(), this.workingDirectory.trim()
      ]);
      if (force || this.dashboardReadKey !== dashKey) this.runDashboardQuery();
      return;
    }
    const state = this.states[topic];
    // An explicit dropdown window wins over time phrases from a bookmarked question.
    const requested = topic === 'tools' && this.window ? state.question.replace(
      /(?:^|\s)(?:(?:(?:last|past|previous)\s+)?\d{1,4}\s*(?:hours?|hrs?|h|days?|d|weeks?|wks?|w)|(?:last|past|previous)\s+(?:hour|day|week|month)|today|yesterday|this\s+(?:week|month)|all[ -]time|ever|overall)(?=\s|,|$)/gi, '').trim() : state.question.trim();
    const selectors = /(?:^|\s)(?:tool|session|call|offset):/.test(requested);
    const question = [requested, this.window].filter(Boolean)
      .join(this.tokenMode || (topic === 'tools' && selectors) ? ' ' : ', ');
    const directory = this.workingDirectory.trim();
    const key = JSON.stringify([topic, question, directory]);
    if (!force && state.readKey === key) {
      this.schedule();
      return;
    }
    this.clearTimer();
    state.inFlight?.unsubscribe();
    if (state.reportKey !== key) {
      state.report = undefined;
      state.text = undefined;
      state.reportKey = undefined;
      state.readAt = undefined;
    }
    state.readKey = key;
    state.loading = true;
    state.error = undefined;
    this.cdr.markForCheck();
    const read = this.chatService.getInsightsReport(topic, question || undefined, directory || undefined)
      .subscribe({
        next: report => {
          // Keep the user's reading position while live counters and titles refresh.
          for (const call of report.usage?.calls ?? []) {
            const prior = state.report?.usage?.calls.find(row => row.invocationId === call.invocationId && row.sessionId === call.sessionId);
            for (const field of ['arguments', 'output', 'rawOutput', 'structured'] as const) {
              const page = prior?.detail?.[field];
              if (call.detail && page?.offset) call.detail[field] = page;
            }
          }
          for (const call of report.usage?.catalog?.calls ?? []) {
            const prior = state.report?.usage?.catalog?.calls.find(row => row.id === call.id && row.sessionId === call.sessionId);
            for (const field of ['arguments', 'output', 'rawOutput', 'structured'] as const) {
              const page = prior?.detail?.[field];
              if (call.detail && page?.offset) call.detail[field] = page;
            }
          }
          state.report = report;
          state.text = reportText(report);
          state.reportKey = key;
          state.readAt = new Date();
        },
        error: (error: unknown) => {
          state.error = failure(error, 'This report could not be read');
          // A failed read is not an answer: opening the tab again reads again.
          state.readKey = undefined;
          this.settle(topic, state);
        },
        complete: () => this.settle(topic, state)
      });
    state.inFlight = read.closed ? undefined : read;
  }

  private settle(topic: string, state: TopicState): void {
    state.inFlight = undefined;
    state.loading = false;
    if (topic === this.activeId) this.schedule();
    this.render();
  }

  private schedule(): void {
    this.clearTimer();
    if (!this.autoRefresh || this.destroyed || this.state.inFlight || document.visibilityState === 'hidden') return;
    this.timer = setTimeout(() => {
      this.timer = undefined;
      this.refresh();
    }, AUTO_REFRESH_MS);
  }

  private clearTimer(): void {
    if (this.timer !== undefined) {
      clearTimeout(this.timer);
      this.timer = undefined;
    }
  }

  private render(): void {
    if (!this.destroyed) this.cdr.markForCheck();
  }
}

/**
 * The report's text without its first line when that line is the headline the page shows above
 * it, and without the blank lines that follow; the table's own indentation stays.
 */
function reportText(report: InsightsTopicReport): string {
  const text = (report.text ?? '').replace(/\s+$/, '');
  const headline = report.headline?.trim();
  if (!headline || !text.startsWith(headline)) return text;
  const rest = text.slice(headline.length);
  return rest === '' || /^[ \t]*\n/.test(rest) ? rest.replace(/^[ \t]*\n(?:[ \t]*\n)*/, '') : text;
}

function toForm(settings: InsightsSettings): SettingsForm {
  const form = { sessionPanel: settings.sessionPanel } as SettingsForm;
  for (const field of INSIGHTS_SETTING_FIELDS) {
    const value = settings[field.key];
    // Six significant digits: a whole MiB reads as one, and a small byte count does not read as 0.
    form[field.key] = field.mebibytes ? String(Number((value / MIB).toPrecision(6))) : String(value);
  }
  return form;
}

/** The value insights.json takes for the field, or why the shown one cannot be saved. */
function parseSetting(field: SettingField, shown: string): number | string {
  const number = shown === '' ? NaN : Number(shown);
  const value = field.mebibytes ? Math.round(number * MIB) : number;
  if (!Number.isFinite(number) || !Number.isInteger(value) || value <= 0 || value > field.max) {
    return field.mebibytes
      ? `${field.label} must be a positive number of MiB`
      : `${field.label} must be a positive whole number`;
  }
  return value;
}

/** Why a read failed, in the page's words. */
function failure(error: unknown, prefix: string): string {
  if (!(error instanceof HttpErrorResponse)) return prefix;
  if (error.status === 0) return `${prefix}: the chat server is unreachable`;
  const message = error.error?.message;
  if (typeof message === 'string' && message) return `${prefix}: ${message}`;
  if (error.status === 503) return `${prefix}: the Kompile CLI harness is unavailable`;
  return `${prefix} (HTTP ${error.status})`;
}

/**
 * Derives interactive D3 series charts (tokens over time, input/output tokens, daily cost or quota %,
 * and requests over time) from a CLI `/cost ... --by day` report. Absent/unmeasured cells stay null
 * rather than being fabricated as zero.
 */
export function buildCostTrendCharts(text: string | null | undefined): ToolCallSeriesChart[] {
  const blocks = parseCostReport(text);
  const table = blocks.find(
    (b): b is Extract<typeof blocks[number], { kind: 'table' }> =>
      b.kind === 'table' && b.columns[0]?.split(' ')[0]?.toUpperCase() === 'DAY'
  );
  if (!table) return [];
  const dayRows = table.rows.filter(r => !r.total && r.depth === 0);
  if (dayRows.length < 2) return [];

  const colIdx = (name: string) => table.columns.findIndex(c => c.toUpperCase() === name);
  const reqIdx = colIdx('REQ');
  const inputIdx = colIdx('INPUT');
  const outputIdx = colIdx('OUTPUT');
  const totalIdx = colIdx('TOTAL');
  const lastIdx = table.columns.length - 1;
  const lastHeader = table.columns[lastIdx]?.toUpperCase() ?? '';

  const labels = dayRows.map(r => r.cells[0]);
  const charts: ToolCallSeriesChart[] = [];

  if (totalIdx >= 0) {
    const totals = dayRows.map(r => parseAmount(r.cells[totalIdx]));
    if (totals.some(v => v !== null && v > 0)) {
      charts.push({
        v: 1,
        kind: 'bar',
        title: 'Tokens over time',
        unit: 'tokens',
        labels,
        series: [{ name: 'Total tokens', values: totals }]
      });
    }
  }

  if (inputIdx >= 0 && outputIdx >= 0) {
    const inputs = dayRows.map(r => parseAmount(r.cells[inputIdx]));
    const outputs = dayRows.map(r => parseAmount(r.cells[outputIdx]));
    if (inputs.some(v => v !== null && v > 0) || outputs.some(v => v !== null && v > 0)) {
      charts.push({
        v: 1,
        kind: 'line',
        title: 'Input & output tokens over time',
        unit: 'tokens',
        labels,
        series: [
          { name: 'Input', values: inputs },
          { name: 'Output', values: outputs }
        ]
      });
    }
  }

  if (lastIdx > totalIdx && lastIdx >= 0) {
    const usdValues = dayRows.map(r => {
      const m = /\$([0-9][0-9,]*(?:\.[0-9]+)?)/.exec(r.cells[lastIdx] ?? '');
      if (!m) return null;
      const n = Number(m[1].replace(/,/g, ''));
      return Number.isFinite(n) ? n : null;
    });
    if (usdValues.some(v => v !== null && v > 0)) {
      charts.push({
        v: 1,
        kind: 'line',
        title: 'Cost over time',
        unit: 'USD',
        labels,
        series: [{ name: 'Cost ($)', values: usdValues }]
      });
    } else if (/QUOTA/i.test(lastHeader)) {
      const quotaValues = dayRows.map(r => {
        const matches = [...(r.cells[lastIdx] ?? '').matchAll(/([0-9]+(?:\.[0-9]+)?)%/g)];
        if (matches.length !== 1) return null;
        const n = Number(matches[0][1]);
        return Number.isFinite(n) ? n : null;
      });
      if (quotaValues.some(v => v !== null && v > 0)) {
        charts.push({
          v: 1,
          kind: 'line',
          title: 'Quota share over time',
          unit: '% of window',
          labels,
          series: [{ name: 'Quota %', values: quotaValues }]
        });
      }
    }
  }

  if (reqIdx >= 0) {
    const reqs = dayRows.map(r => parseAmount(r.cells[reqIdx]));
    if (reqs.some(v => v !== null && v > 0)) {
      charts.push({
        v: 1,
        kind: 'line',
        title: 'Requests over time',
        unit: 'requests',
        labels,
        series: [{ name: 'Requests', values: reqs }]
      });
    }
  }

  return charts;
}

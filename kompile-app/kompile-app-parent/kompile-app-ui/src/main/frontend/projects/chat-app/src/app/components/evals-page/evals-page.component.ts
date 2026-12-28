/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
import { CommonModule } from '@angular/common';
import { Component, OnDestroy, OnInit, Optional } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { ActivatedRoute } from '@angular/router';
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
import { Subscription } from 'rxjs';
import { finalize } from 'rxjs/operators';
import {
  EvalCatalogResponse,
  EvalCategoriesResponse,
  EvalCategorySummary,
  EvalFamilyInfo,
  EvalJobEntry,
  EvalLeaderboardResponse,
  EvalLeaderboardRow,
  EvalQuickPreset,
  EvalReportDetailResponse,
  EvalReportSummary,
  EvalRunRequest,
  EvalSelectableModel,
  EvalSuiteSpec,
  EvalTcoPreset,
  EvalTrackerResponse,
  HarnessEvalsService,
  LongContextArmEconomics,
  LongContextEconomicsReport,
  LongContextParetoPoint,
  PeerResourceNode,
  PeerResourcesResponse,
  ScheduleDecisionResponse,
  TrackedEvalRecord
} from './evals-page.service';

@Component({
  selector: 'app-evals-page',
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
  templateUrl: './evals-page.component.html',
  styleUrls: ['./evals-page.component.css']
})
export class EvalsPageComponent implements OnInit, OnDestroy {
  activeTabIndex = 0;
  loadingCatalog = false;
  loadingJobs = false;
  loadingReports = false;
  launching = false;
  error = '';

  // Catalog state
  evalsAvailable = true;
  evalsDir: string | null = null;
  evalsHint = '';
  workingDirectory = '';
  totalSuites = 0;
  families: EvalFamilyInfo[] = [];
  allSuites: EvalSuiteSpec[] = [];
  presets: EvalQuickPreset[] = [];
  ragbenchDomains: string[] = [];
  providers: string[] = [];

  // Unified Remote + Local Model Picker & TCO Presets
  localModels: EvalSelectableModel[] = [];
  remoteModels: EvalSelectableModel[] = [];
  tcoPresets: EvalTcoPreset[] = [];
  selectedModelKey = '';

  // Long-Context Quality, Goodput & Cost/Token options
  lcContextBuckets = '4K,16K,32K';
  lcConcurrencyCsv = '1,2,4';
  lcTasksCsv = 'ruler-niah,ruler-vt,mrcr,longbench-v2,kl-probe';
  lcSloTtftMs = 2500;
  lcSloTpotMs = 50;
  lcQualityFloorPct = 98;
  lcTcoPreset = 'workstation-1x-gpu';
  lcInputPricePer1M = 1.0;
  lcOutputPricePer1M = 3.0;
  lcSellPricePer1M = 3.0;
  lcMaxCostUsd: number | null = 2.0;
  lcPlanOnly = false;
  lcArmApiBaseCsv = '';

  // Interactive Report Charts & Live What-If TCO State
  paretoMode: 'quality' | 'interactivity' = 'quality';
  whatIfGpuCapex = 320000;
  whatIfKvCapex = 96000;
  whatIfAmortMonths = 36;
  whatIfGpuPowerKw = 12.0;
  whatIfKvPowerKw = 2.4;
  whatIfPue = 1.3;
  whatIfElectricityKwh = 0.12;
  whatIfGpuRackU = 8;
  whatIfKvRackU = 8;
  whatIfColoUMonth = 120;
  whatIfUtilization = 0.7;
  whatIfSellPricePer1M = 3.0;
  whatIfDegradedSellPricePer1M = 0.8;

  private pendingSuiteFromRoute = '';
  private routeSub?: Subscription;

  // Run form state
  selectedFamily = 'all';
  suiteSearch = '';
  selectedSuiteId = 'graph';
  selectedArms: string[] = [];
  customArmsCsv = '';
  limit: number | null = 12;
  topK: number | null = null;
  concurrency: number | null = null;
  provider = 'anthropic';
  runner = '';
  auth = 'oauth';
  credential = 'default';
  model = 'opus';
  effort = 'low';
  apiBase = '';
  mode = 'symbolic';
  ragbenchDomain = 'delucionqa';
  crawlCorpus = false;
  crawlModel = '';
  projectDir = '';
  reuseProject = '';
  jobName = '';
  judgeModel = '';
  observerModel = '';
  inProcess = true;
  resume = false;
  showAdvanced = false;
  dryRunCommand = '';

  // Jobs state
  jobsStatusFilter = 'all';
  jobs: EvalJobEntry[] = [];
  runningJobsCount = 0;
  completedJobsCount = 0;
  failedJobsCount = 0;
  selectedJob: EvalJobEntry | null = null;
  logTailLines = 150;
  loadingJobDetail = false;
  autoRefresh = true;
  private pollTimer: ReturnType<typeof setInterval> | null = null;

  // Reports state
  reportsFamilyFilter = 'all';
  reportsSearch = '';
  reports: EvalReportSummary[] = [];
  selectedReport: EvalReportDetailResponse | null = null;
  loadingReportDetail = false;
  showReportMarkdown = false;

  // Peer-Accessible Tracker & Categories Browser state
  trackerPeerScope = 'all';
  trackerCategoryFilter = 'all';
  trackerSearch = '';
  trackerSortBy = 'recent';
  loadingTracker = false;
  categoriesLoaded = false;
  categorySummaries: EvalCategorySummary[] = [];
  trackerRecords: TrackedEvalRecord[] = [];
  trackerTotal = 0;
  trackerPeersQueried: string[] = [];
  trackerPeerErrors: string[] = [];
  leaderboardRows: EvalLeaderboardRow[] = [];
  showRecordForm = false;
  recordingEval = false;
  recordCategory = 'coding';
  recordModel = '';
  recordProvider = 'kompile-serving';
  recordSuite = 'custom';
  recordScore = 0.85;
  recordLatencyMs: number | null = null;
  recordTokPerSec: number | null = null;
  recordLocalModel = true;

  // Peer Task Scheduler & Live Resource Availability state
  loadingPeerResources = false;
  peerResourcesLoaded = false;
  peerResources: PeerResourceNode[] = [];
  peerResourceErrors: string[] = [];
  scheduleTaskType = 'coding';
  scheduleLocalOnly = false;
  schedulePreferredModel = '';
  scheduleRequiredProvider = '';
  scheduleMinQuality: number | null = null;
  scheduleMinVramMb: number | null = null;
  scheduleMinRamMb: number | null = null;
  scheduleMaxCpuLoad: number | null = null;
  schedulingTask = false;
  scheduleDecision: ScheduleDecisionResponse | null = null;

  constructor(
    private readonly evalsService: HarnessEvalsService,
    @Optional() private readonly snackBar?: MatSnackBar,
    @Optional() private readonly route?: ActivatedRoute
  ) {}

  ngOnInit(): void {
    if (this.route?.queryParamMap) {
      this.routeSub = this.route.queryParamMap.subscribe(params => {
        const suite = params.get('suite');
        const family = params.get('family');
        const report = params.get('report');
        const model = params.get('model');
        const provider = params.get('provider');
        if (family) {
          this.selectedFamily = family;
        }
        if (suite) {
          this.pendingSuiteFromRoute = suite;
          this.selectSuite(suite);
        }
        if (provider) {
          this.provider = provider;
        }
        if (model) {
          this.model = model;
        }
        if (report) {
          this.openReport(report);
        }
      });
    }
    this.refreshAll();
    this.loadSelectableModels();
    this.startPolling();
  }

  ngOnDestroy(): void {
    this.routeSub?.unsubscribe();
    this.stopPolling();
  }

  get isLongContextSuite(): boolean {
    const fam = this.selectedSuite?.family;
    return fam === 'long-context'
      || this.selectedSuiteId.startsWith('long-context')
      || this.selectedSuiteId === 'kv-quant-drift';
  }

  get filteredSuites(): EvalSuiteSpec[] {
    const fam = this.selectedFamily;
    const q = this.suiteSearch.trim().toLowerCase();
    return this.allSuites.filter(s => {
      if (fam && fam !== 'all' && s.family !== fam) return false;
      if (!q) return true;
      return s.id.toLowerCase().includes(q)
        || s.label.toLowerCase().includes(q)
        || s.description.toLowerCase().includes(q)
        || s.aliases.some(a => a.toLowerCase().includes(q));
    });
  }

  get selectedSuite(): EvalSuiteSpec | undefined {
    return this.allSuites.find(s => s.id === this.selectedSuiteId);
  }

  refreshAll(): void {
    this.loadCatalog();
    this.loadJobs();
    this.loadReports();
    if (this.activeTabIndex === 3 || this.categoriesLoaded) {
      this.refreshTrackerAndCategories();
    }
    if (this.activeTabIndex === 4 || this.peerResourcesLoaded) {
      this.loadPeerResources();
    }
  }

  onTabChange(index: number): void {
    this.activeTabIndex = index;
    if (index === 3 && !this.categoriesLoaded) {
      this.refreshTrackerAndCategories();
    } else if (index === 4 && !this.peerResourcesLoaded) {
      this.loadPeerResources();
      if (!this.categoriesLoaded) {
        this.loadCategories();
      }
    }
  }

  refreshTrackerAndCategories(): void {
    this.loadCategories();
    this.loadTracker();
    this.loadLeaderboard();
  }

  loadCategories(): void {
    this.evalsService.categories(this.trackerPeerScope)
      .subscribe({
        next: (res: EvalCategoriesResponse) => {
          this.categoriesLoaded = true;
          this.categorySummaries = res.categories || [];
          this.trackerPeersQueried = res.peersQueried || [];
          this.trackerPeerErrors = res.peerErrors || [];
        },
        error: () => {
          this.categoriesLoaded = true;
        }
      });
  }

  loadTracker(): void {
    this.loadingTracker = true;
    this.evalsService.tracker({
      peer: this.trackerPeerScope,
      category: this.trackerCategoryFilter,
      query: this.trackerSearch.trim() || undefined,
      sortBy: this.trackerSortBy,
      limit: 100
    })
      .pipe(finalize(() => { this.loadingTracker = false; }))
      .subscribe({
        next: (res: EvalTrackerResponse) => {
          this.trackerRecords = res.records || [];
          this.trackerTotal = res.total ?? this.trackerRecords.length;
          if (res.peersQueried?.length) this.trackerPeersQueried = res.peersQueried;
          if (res.peerErrors) this.trackerPeerErrors = res.peerErrors;
        },
        error: err => {
          this.error = err?.error?.message || err?.message || 'Failed to load peer eval tracker';
        }
      });
  }

  loadLeaderboard(): void {
    this.evalsService.leaderboard(this.trackerCategoryFilter, this.trackerPeerScope, 30)
      .subscribe({
        next: (res: EvalLeaderboardResponse) => {
          this.leaderboardRows = res.rankings || [];
        },
        error: () => {
          this.leaderboardRows = [];
        }
      });
  }

  selectTrackerCategory(categoryId: string): void {
    this.trackerCategoryFilter = this.trackerCategoryFilter === categoryId ? 'all' : categoryId;
    this.loadTracker();
    this.loadLeaderboard();
  }

  onTrackerScopeChange(): void {
    this.refreshTrackerAndCategories();
  }

  submitRecordEval(): void {
    if (!this.recordModel.trim()) {
      this.error = 'Model ID is required to record an evaluation.';
      return;
    }
    this.recordingEval = true;
    this.error = '';
    this.evalsService.recordEval({
      category: this.recordCategory,
      model: this.recordModel.trim(),
      provider: this.recordProvider.trim() || undefined,
      suite: this.recordSuite.trim() || 'custom',
      score: Number(this.recordScore),
      latencyP50Ms: this.recordLatencyMs ?? undefined,
      tokensPerSec: this.recordTokPerSec ?? undefined,
      localModel: this.recordLocalModel
    })
      .pipe(finalize(() => { this.recordingEval = false; }))
      .subscribe({
        next: () => {
          this.showRecordForm = false;
          this.recordModel = '';
          this.snackBar?.open('Evaluation recorded in peer-accessible tracker', 'Dismiss', { duration: 3000 });
          this.refreshTrackerAndCategories();
        },
        error: err => {
          this.error = err?.error?.message || err?.message || 'Failed to record evaluation';
        }
      });
  }

  openTrackedReport(rec: TrackedEvalRecord): void {
    if (!rec.reportId) return;
    this.activeTabIndex = 2;
    this.loadingReportDetail = true;
    this.showReportMarkdown = false;
    const req$ = rec.peer && rec.peer !== 'local'
      ? this.evalsService.getPeerReport(rec.peer, rec.reportId)
      : this.evalsService.getReport(rec.reportId);
    req$.pipe(finalize(() => { this.loadingReportDetail = false; }))
      .subscribe({
        next: detail => {
          this.selectedReport = detail;
          if (detail.economics) {
            this.syncWhatIfFromReport(detail.economics);
          }
        },
        error: err => {
          this.error = err?.error?.message || err?.message || `Failed to load report from ${rec.peer || 'local'}`;
        }
      });
  }

  loadPeerResources(): void {
    this.loadingPeerResources = true;
    this.evalsService.peerResources('all')
      .pipe(finalize(() => { this.loadingPeerResources = false; }))
      .subscribe({
        next: (res: PeerResourcesResponse) => {
          this.peerResourcesLoaded = true;
          this.peerResources = res.peers || [];
          this.peerResourceErrors = res.peerErrors || [];
        },
        error: err => {
          this.peerResourcesLoaded = true;
          this.error = err?.error?.message || err?.message || 'Failed to probe peer resources';
        }
      });
  }

  runPeerSchedule(): void {
    this.schedulingTask = true;
    this.error = '';
    this.evalsService.scheduleTask({
      taskType: this.scheduleTaskType,
      localOnly: this.scheduleLocalOnly,
      preferredModel: this.schedulePreferredModel.trim() || null,
      requiredProvider: this.scheduleRequiredProvider.trim() || null,
      minQualityScore: this.scheduleMinQuality,
      minFreeVramMb: this.scheduleMinVramMb,
      minFreeRamMb: this.scheduleMinRamMb,
      maxCpuLoad: this.scheduleMaxCpuLoad,
      limit: 10
    })
      .pipe(finalize(() => { this.schedulingTask = false; }))
      .subscribe({
        next: (res: ScheduleDecisionResponse) => {
          this.scheduleDecision = res;
          if (res.peerResources?.length) {
            this.peerResources = res.peerResources;
            this.peerResourcesLoaded = true;
          }
        },
        error: err => {
          this.error = err?.error?.message || err?.message || 'Failed to schedule task across peers';
        }
      });
  }

  scheduleForCategory(categoryId: string): void {
    this.scheduleTaskType = categoryId;
    this.activeTabIndex = 4;
    this.runPeerSchedule();
  }

  peerStatusClass(status: string): string {
    switch ((status || '').toLowerCase()) {
      case 'idle': return 'status-completed';
      case 'available': return 'status-running';
      case 'busy': return 'status-busy';
      case 'saturated':
      case 'offline': return 'status-failed';
      default: return 'status-cancelled';
    }
  }

  loadCatalog(): void {
    this.loadingCatalog = true;
    this.error = '';
    this.evalsService.catalog()
      .pipe(finalize(() => { this.loadingCatalog = false; }))
      .subscribe({
        next: (res: EvalCatalogResponse) => {
          this.evalsAvailable = Boolean(res.evalsAvailable);
          this.evalsDir = res.evalsDir ?? null;
          this.evalsHint = res.hint || '';
          this.workingDirectory = res.workingDirectory || '';
          this.totalSuites = res.totalSuites || (res.suites?.length ?? 0);
          this.families = res.families || [];
          this.allSuites = res.suites || [];
          this.presets = res.presets || [];
          this.ragbenchDomains = res.ragbenchDomains || [];
          this.providers = res.providers || [];
          if (this.pendingSuiteFromRoute) {
            const match = this.allSuites.find(
              s => s.id === this.pendingSuiteFromRoute || s.aliases.includes(this.pendingSuiteFromRoute)
            );
            if (match) {
              this.selectedSuiteId = match.id;
              this.selectedFamily = match.family;
              this.syncSuiteDefaults(match);
            }
            this.pendingSuiteFromRoute = '';
          } else if (!this.selectedSuite && this.allSuites.length > 0) {
            this.selectSuite(this.allSuites[0].id);
          } else if (this.selectedSuite) {
            this.syncSuiteDefaults(this.selectedSuite);
          }
        },
        error: err => {
          this.error = this.describeError(err, 'Failed to load built-in eval catalog');
        }
      });
  }

  loadSelectableModels(): void {
    this.evalsService.models().subscribe({
      next: res => {
        this.localModels = res.localModels || [];
        this.remoteModels = res.remoteModels || [];
        this.tcoPresets = res.tcoPresets || [];
      },
      error: () => {
        // Optional discovery endpoint; manual provider/model fields remain usable
      }
    });
  }

  onPickModel(key: string): void {
    this.selectedModelKey = key;
    if (!key) return;
    const all = [...this.localModels, ...this.remoteModels];
    const found = all.find(m => this.modelOptionKey(m) === key);
    if (!found) return;
    this.model = found.id;
    this.provider = found.provider || '';
    if (found.kind === 'local') {
      this.runner = found.runner || (found.apiBase ? 'kompile-serving' : '');
      this.apiBase = found.apiBase || '';
      this.auth = '';
      if (this.lcTcoPreset === 'remote-api') {
        this.lcTcoPreset = 'workstation-1x-gpu';
      }
      if (this.isLongContextSuite) {
        this.selectedArms = found.apiBase ? ['kompile-serving'] : ['kompile-chat'];
      }
    } else {
      this.runner = '';
      this.apiBase = '';
      this.auth = found.auth || 'oauth';
      if (found.inputPricePer1M !== undefined) this.lcInputPricePer1M = found.inputPricePer1M;
      if (found.outputPricePer1M !== undefined) this.lcOutputPricePer1M = found.outputPricePer1M;
      this.lcTcoPreset = 'remote-api';
      if (this.isLongContextSuite) {
        this.selectedArms = ['kompile-chat'];
      }
    }
    this.dryRunCommand = '';
  }

  modelOptionKey(m: EvalSelectableModel): string {
    return `${m.kind}:${m.provider}:${m.id}`;
  }

  selectSuite(suiteId: string): void {
    this.selectedSuiteId = suiteId;
    this.dryRunCommand = '';
    const spec = this.selectedSuite;
    if (spec) {
      this.syncSuiteDefaults(spec);
    }
  }

  private syncSuiteDefaults(spec: EvalSuiteSpec): void {
    this.selectedArms = [...(spec.defaultArms || [])];
    this.customArmsCsv = '';
    this.limit = spec.defaultLimit || 12;
    this.inProcess = spec.supportsInProcess && spec.id === 'graph';
    this.mode = spec.supportsMode && spec.availableModes.length > 0 ? spec.availableModes[0] : '';
    this.crawlCorpus = spec.supportsCrawlCorpus;
    if (spec.supportsRagbenchDomain && !this.ragbenchDomain && this.ragbenchDomains.length > 0) {
      this.ragbenchDomain = this.ragbenchDomains[0];
    }
  }

  applyPreset(preset: EvalQuickPreset): void {
    this.selectedFamily = 'all';
    this.suiteSearch = '';
    this.selectedSuiteId = preset.suite;
    this.selectedArms = [...(preset.arms || [])];
    this.customArmsCsv = '';
    this.limit = preset.limit ?? null;
    this.mode = preset.mode || '';
    this.inProcess = Boolean(preset.inProcess);
    this.crawlCorpus = Boolean(preset.crawlCorpus);
    if (preset.ragbenchDomain) {
      this.ragbenchDomain = preset.ragbenchDomain;
    }
    this.dryRunCommand = '';
    this.notify(`Preset applied: ${preset.label}`);
  }

  toggleArm(arm: string): void {
    if (this.selectedArms.includes(arm)) {
      this.selectedArms = this.selectedArms.filter(a => a !== arm);
    } else {
      this.selectedArms = [...this.selectedArms, arm];
    }
  }

  isArmSelected(arm: string): boolean {
    return this.selectedArms.includes(arm);
  }

  buildRunRequest(dryRun: boolean): EvalRunRequest {
    const spec = this.selectedSuite;
    const arms = this.customArmsCsv.trim()
      ? this.customArmsCsv.split(',').map(s => s.trim()).filter(Boolean)
      : [...this.selectedArms];
    const isZeroCostSymbolic = spec?.id === 'graph' && this.mode === 'symbolic' && this.inProcess;
    const req: EvalRunRequest = {
      suite: this.selectedSuiteId,
      arms: arms.length > 0 ? arms : undefined,
      limit: this.limit && this.limit > 0 ? this.limit : undefined,
      topK: this.topK && this.topK > 0 ? this.topK : undefined,
      concurrency: this.concurrency && this.concurrency > 0 ? this.concurrency : undefined,
      mode: spec?.supportsMode && this.mode ? this.mode : undefined,
      ragbenchDomain: spec?.supportsRagbenchDomain && this.ragbenchDomain ? this.ragbenchDomain : undefined,
      inProcess: spec?.supportsInProcess && this.inProcess ? true : undefined,
      crawlCorpus: spec?.supportsCrawlCorpus ? this.crawlCorpus : undefined,
      crawlModel: this.crawlModel.trim() || undefined,
      projectDir: this.projectDir.trim() || undefined,
      reuseProject: this.reuseProject.trim() || undefined,
      jobName: this.jobName.trim() || undefined,
      judgeModel: spec?.supportsJudgeModel && this.judgeModel.trim() ? this.judgeModel.trim() : undefined,
      observerModel: spec?.supportsJudgeModel && this.observerModel.trim() ? this.observerModel.trim() : undefined,
      resume: this.resume ? true : undefined,
      dryRun: dryRun ? true : undefined
    };
    if (!isZeroCostSymbolic) {
      if (this.runner.trim()) {
        req.runner = this.runner.trim();
      } else if (this.provider.trim()) {
        req.provider = this.provider.trim();
      }
      if (this.auth.trim()) req.auth = this.auth.trim();
      if (this.credential.trim()) req.credential = this.credential.trim();
      if (this.model.trim()) req.model = this.model.trim();
      if (this.effort.trim()) req.effort = this.effort.trim();
      if (this.apiBase.trim()) req.apiBase = this.apiBase.trim();
    }
    if (this.isLongContextSuite) {
      const extra: string[] = [];
      if (this.lcContextBuckets.trim()) extra.push('--context-buckets', this.lcContextBuckets.trim());
      if (this.lcConcurrencyCsv.trim()) extra.push('--concurrency', this.lcConcurrencyCsv.trim());
      if (this.lcTasksCsv.trim()) extra.push('--tasks', this.lcTasksCsv.trim());
      if (this.lcSloTtftMs > 0) extra.push('--slo-ttft-ms', String(this.lcSloTtftMs));
      if (this.lcSloTpotMs > 0) extra.push('--slo-tpot-ms', String(this.lcSloTpotMs));
      if (this.lcQualityFloorPct > 0) extra.push('--quality-floor', String(this.lcQualityFloorPct));
      if (this.lcTcoPreset.trim()) extra.push('--tco-preset', this.lcTcoPreset.trim());
      if (this.lcTcoPreset === 'remote-api') {
        extra.push('--input-price-per-1m', String(this.lcInputPricePer1M));
        extra.push('--output-price-per-1m', String(this.lcOutputPricePer1M));
      }
      if (this.lcSellPricePer1M > 0) extra.push('--sell-price-per-1m', String(this.lcSellPricePer1M));
      if (this.lcMaxCostUsd !== null && this.lcMaxCostUsd > 0) extra.push('--max-cost-usd', String(this.lcMaxCostUsd));
      if (this.lcPlanOnly) extra.push('--plan-only', 'true');
      if (this.lcArmApiBaseCsv.trim()) extra.push('--arm-api-base', this.lcArmApiBaseCsv.trim());
      if (extra.length > 0) {
        req.extraArgs = extra;
      }
    }
    return req;
  }

  previewCommand(): void {
    this.launch(true);
  }

  runEval(): void {
    this.launch(false);
  }

  private launch(dryRun: boolean): void {
    if (!this.selectedSuiteId) return;
    this.launching = true;
    this.error = '';
    this.evalsService.startRun(this.buildRunRequest(dryRun))
      .pipe(finalize(() => { this.launching = false; }))
      .subscribe({
        next: res => {
          if (dryRun) {
            this.dryRunCommand = res.commandLine || (res.command || []).join(' ');
            this.notify('Preview command generated');
          } else if (res.job) {
            this.dryRunCommand = res.commandLine || '';
            this.notify(`Started eval job ${res.job.jobId} (${res.job.suite})`);
            this.selectedJob = res.job;
            this.activeTabIndex = 1;
            this.loadJobs();
            this.inspectJob(res.job.jobId);
          }
        },
        error: err => {
          this.error = this.describeError(err, dryRun ? 'Failed to preview command' : 'Failed to launch eval');
        }
      });
  }

  loadJobs(): void {
    this.loadingJobs = true;
    this.evalsService.listJobs(this.jobsStatusFilter)
      .pipe(finalize(() => { this.loadingJobs = false; }))
      .subscribe({
        next: res => {
          this.jobs = res.jobs || [];
          this.runningJobsCount = res.running || 0;
          this.completedJobsCount = res.completed || 0;
          this.failedJobsCount = res.failed || 0;
          if (this.selectedJob) {
            const updated = this.jobs.find(j => j.jobId === this.selectedJob?.jobId);
            if (updated && updated.status !== this.selectedJob.status) {
              this.inspectJob(updated.jobId);
              if (updated.status === 'completed') {
                this.loadReports();
              }
            }
          }
        },
        error: err => {
          this.error = this.describeError(err, 'Failed to load eval jobs');
        }
      });
  }

  inspectJob(jobId: string): void {
    this.loadingJobDetail = true;
    this.evalsService.getJob(jobId, this.logTailLines)
      .pipe(finalize(() => { this.loadingJobDetail = false; }))
      .subscribe({
        next: res => {
          this.selectedJob = res.job;
        },
        error: err => {
          this.error = this.describeError(err, `Failed to read status for ${jobId}`);
        }
      });
  }

  cancelJob(job: EvalJobEntry): void {
    this.evalsService.cancelJob(job.jobId).subscribe({
      next: res => {
        this.notify(`Cancelled ${job.jobId}`);
        if (this.selectedJob?.jobId === job.jobId) {
          this.selectedJob = res.job;
        }
        this.loadJobs();
      },
      error: err => {
        this.error = this.describeError(err, `Failed to cancel ${job.jobId}`);
      }
    });
  }

  loadReports(): void {
    this.loadingReports = true;
    this.evalsService.listReports(this.reportsFamilyFilter, this.reportsSearch.trim() || undefined, 150)
      .pipe(finalize(() => { this.loadingReports = false; }))
      .subscribe({
        next: res => {
          this.reports = res.reports || [];
        },
        error: err => {
          this.error = this.describeError(err, 'Failed to load eval reports');
        }
      });
  }

  openReport(reportId: string): void {
    this.activeTabIndex = 2;
    this.loadingReportDetail = true;
    this.showReportMarkdown = false;
    this.evalsService.getReport(reportId)
      .pipe(finalize(() => { this.loadingReportDetail = false; }))
      .subscribe({
        next: res => {
          this.selectedReport = res;
          if (res.economics?.tcoConfig) {
            this.syncWhatIfFromReport(res.economics);
          }
        },
        error: err => {
          this.error = this.describeError(err, `Failed to load report ${reportId}`);
        }
      });
  }

  formatPercent(score?: number | null): string {
    if (score === null || score === undefined || Number.isNaN(score)) return '—';
    return `${(score * 100).toFixed(1)}%`;
  }

  formatDuration(ms?: number | null): string {
    if (!ms || ms < 0) return '—';
    if (ms < 1000) return `${Math.round(ms)}ms`;
    const sec = Math.floor(ms / 1000);
    if (sec < 60) return `${sec}s`;
    const min = Math.floor(sec / 60);
    const remSec = sec % 60;
    if (min < 60) return `${min}m ${remSec}s`;
    const hr = Math.floor(min / 60);
    return `${hr}h ${min % 60}m`;
  }

  metricEntries(metrics?: Record<string, number>): Array<{ key: string; value: string }> {
    if (!metrics) return [];
    return Object.entries(metrics).map(([key, val]) => {
      const formatted = key.endsWith('_ms')
        ? `${Math.round(val)}ms`
        : val >= 0 && val <= 1
          ? `${(val * 100).toFixed(1)}%`
          : val.toFixed(2);
      return { key, value: formatted };
    });
  }

  private readonly chartPalette = ['#2563eb', '#16a34a', '#d97706', '#dc2626', '#7c3aed', '#0891b2'];

  armColor(index: number): string {
    return this.chartPalette[index % this.chartPalette.length];
  }

  formatContextK(tokens?: number | null): string {
    if (!tokens || tokens <= 0) return '—';
    if (tokens >= 1_048_576 && tokens % 1_048_576 === 0) return `${tokens / 1_048_576}M`;
    if (tokens >= 1024 && tokens % 1024 === 0) return `${tokens / 1024}K`;
    return `${tokens}`;
  }

  formatUsd(val?: number | null): string {
    if (val === null || val === undefined || !Number.isFinite(val)) return '∞';
    return `$${val.toFixed(4)}`;
  }

  syncWhatIfFromReport(econ: LongContextEconomicsReport): void {
    const c = econ.tcoConfig;
    if (!c) return;
    this.whatIfGpuCapex = c.gpuServerCapexUsd ?? 320000;
    this.whatIfKvCapex = c.kvOffloadCapexUsd ?? 0;
    this.whatIfAmortMonths = c.amortizationMonths ?? 36;
    this.whatIfGpuPowerKw = c.gpuPowerKw ?? 12.0;
    this.whatIfKvPowerKw = c.kvOffloadPowerKw ?? 0;
    this.whatIfPue = c.pue ?? 1.3;
    this.whatIfElectricityKwh = c.electricityUsdPerKwh ?? 0.12;
    this.whatIfGpuRackU = c.gpuRackU ?? 8;
    this.whatIfKvRackU = c.kvOffloadRackU ?? 0;
    this.whatIfColoUMonth = c.coloUsdPerUMonth ?? 120;
    this.whatIfUtilization = c.utilization ?? 0.7;
    this.whatIfSellPricePer1M = c.premiumSellPricePer1M ?? 3.0;
    this.whatIfDegradedSellPricePer1M = c.degradedSellPricePer1M ?? 0.8;
  }

  applyWhatIfPreset(presetId: string): void {
    const p = this.tcoPresets.find(x => x.id === presetId);
    if (!p) return;
    this.whatIfGpuCapex = p.gpuServerCapexUsd;
    this.whatIfKvCapex = p.kvOffloadCapexUsd;
    this.whatIfAmortMonths = p.amortizationMonths;
    this.whatIfGpuPowerKw = p.gpuPowerKw;
    this.whatIfKvPowerKw = p.kvOffloadPowerKw;
    this.whatIfPue = p.pue;
    this.whatIfElectricityKwh = p.electricityUsdPerKwh;
    this.whatIfGpuRackU = p.gpuRackU;
    this.whatIfKvRackU = p.kvOffloadRackU;
    this.whatIfColoUMonth = p.coloUsdPerUMonth;
    this.whatIfUtilization = p.utilization;
    this.whatIfSellPricePer1M = p.premiumSellPricePer1M;
  }

  get whatIfHourlyBreakdown(): { capex: number; power: number; colo: number; kvDrag: number; total: number } {
    const hours = Math.max(1, this.whatIfAmortMonths) * 730;
    const capex = (Math.max(0, this.whatIfGpuCapex) + Math.max(0, this.whatIfKvCapex)) / hours;
    const kvCapex = Math.max(0, this.whatIfKvCapex) / hours;
    const power = (Math.max(0, this.whatIfGpuPowerKw) + Math.max(0, this.whatIfKvPowerKw))
      * Math.max(1, this.whatIfPue) * Math.max(0, this.whatIfElectricityKwh);
    const kvPower = Math.max(0, this.whatIfKvPowerKw)
      * Math.max(1, this.whatIfPue) * Math.max(0, this.whatIfElectricityKwh);
    const colo = ((Math.max(0, this.whatIfGpuRackU) + Math.max(0, this.whatIfKvRackU))
      * Math.max(0, this.whatIfColoUMonth)) / 730;
    const kvColo = (Math.max(0, this.whatIfKvRackU) * Math.max(0, this.whatIfColoUMonth)) / 730;
    return { capex, power, colo, kvDrag: kvCapex + kvPower + kvColo, total: capex + power + colo };
  }

  whatIfArmRows(econ: LongContextEconomicsReport): Array<{
    arm: string;
    meetsFloor: boolean;
    peakGoodputTokSec: number;
    costPer1M: number;
    sellPrice: number;
    marginUsd: number;
    marginPct: number;
    roiVsBase: number;
  }> {
    const hourly = this.whatIfHourlyBreakdown.total;
    const util = Math.max(0.05, Math.min(1, this.whatIfUtilization));
    const isRemote = Boolean(econ.tcoConfig?.remoteApiMode);
    let baseCost = Number.POSITIVE_INFINITY;
    return (econ.armEconomics || []).map((a: LongContextArmEconomics, idx: number) => {
      const effTokHr = Math.max(0, a.peakValidGoodputTokPerSec) * 3600 * util;
      const costPer1M = isRemote
        ? a.bestCostPer1MValidSlaTokensUsd
        : (effTokHr > 0 ? (hourly / effTokHr) * 1_000_000 : Number.POSITIVE_INFINITY);
      if (idx === 0) baseCost = costPer1M;
      const sell = a.meetsQualityFloorAtMaxContext ? this.whatIfSellPricePer1M : this.whatIfDegradedSellPricePer1M;
      const marginUsd = Number.isFinite(costPer1M) ? sell - costPer1M : Number.NEGATIVE_INFINITY;
      const marginPct = sell > 0 && Number.isFinite(marginUsd) ? (marginUsd / sell) * 100 : -1_000_000;
      const roiVsBase = Number.isFinite(baseCost) && Number.isFinite(costPer1M) && costPer1M > 0 ? baseCost / costPer1M : 1;
      return {
        arm: a.arm,
        meetsFloor: a.meetsQualityFloorAtMaxContext,
        peakGoodputTokSec: a.peakValidGoodputTokPerSec,
        costPer1M,
        sellPrice: sell,
        marginUsd,
        marginPct,
        roiVsBase
      };
    });
  }

  qualityCurveSeries(econ: LongContextEconomicsReport): Array<{
    arm: string;
    color: string;
    points: string;
    dots: Array<{ cx: number; cy: number; label: string }>;
  }> {
    const buckets = econ.contextBuckets?.length ? econ.contextBuckets : [4096];
    const armNames = Array.from(new Set((econ.qualityByContext || []).map(r => r.arm)));
    const xFor = (idx: number) => buckets.length <= 1 ? 260 : 50 + (idx / (buckets.length - 1)) * 420;
    const yFor = (score: number) => 170 - Math.max(0, Math.min(1, score)) * 140;
    return armNames.map((arm, ai) => {
      const dots: Array<{ cx: number; cy: number; label: string }> = [];
      buckets.forEach((b, bi) => {
        const row = econ.qualityByContext.find(r => r.arm === arm && r.contextTokens === b);
        if (row) {
          dots.push({
            cx: xFor(bi),
            cy: yFor(row.compositeQuality),
            label: `${arm} @ ${this.formatContextK(b)}: ${(row.compositeQuality * 100).toFixed(1)}%`
          });
        }
      });
      return {
        arm,
        color: this.armColor(ai),
        points: dots.map(d => `${d.cx},${d.cy}`).join(' '),
        dots
      };
    });
  }

  qualityFloorLineY(econ: LongContextEconomicsReport): number {
    const ratio = econ.qualityFloorRatio || 0.98;
    const baseMax = (econ.qualityByContext || [])
      .filter(r => r.arm === econ.baselineArm)
      .reduce((acc, r) => Math.max(acc, r.compositeQuality), 1.0);
    return 170 - Math.max(0, Math.min(1, ratio * baseMax)) * 140;
  }

  paretoChartPoints(econ: LongContextEconomicsReport): {
    frontierPolyline: string;
    dots: Array<{ cx: number; cy: number; color: string; optimal: boolean; floorPass: boolean; tooltip: string }>;
    maxCost: number;
    maxY: number;
  } {
    const raw: LongContextParetoPoint[] = this.paretoMode === 'quality'
      ? (econ.paretoQualityCost || [])
      : (econ.paretoInteractivityCost || []);
    const finite = raw.filter(p => Number.isFinite(p.costPer1MValidSlaTokensUsd) && p.costPer1MValidSlaTokensUsd >= 0);
    const maxCost = Math.max(0.0001, ...finite.map(p => p.costPer1MValidSlaTokensUsd));
    const maxY = this.paretoMode === 'quality'
      ? 1.0
      : Math.max(1.0, ...finite.map(p => p.interactivityTokPerSec));
    const armNames = Array.from(new Set(finite.map(p => p.arm)));
    const dots = finite.map(p => {
      const cx = 50 + (p.costPer1MValidSlaTokensUsd / maxCost) * 420;
      const yVal = this.paretoMode === 'quality' ? p.qualityScore : p.interactivityTokPerSec;
      const cy = 170 - Math.max(0, Math.min(1, yVal / maxY)) * 140;
      const color = this.armColor(Math.max(0, armNames.indexOf(p.arm)));
      const yText = this.paretoMode === 'quality'
        ? `${(p.qualityScore * 100).toFixed(1)}% quality`
        : `${p.interactivityTokPerSec.toFixed(1)} tok/s/user`;
      return {
        cx,
        cy,
        color,
        optimal: p.paretoOptimal,
        floorPass: p.meetsQualityFloor,
        tooltip: `${p.id}: $${p.costPer1MValidSlaTokensUsd.toFixed(4)}/1M, ${yText}${p.paretoOptimal ? ' (Pareto optimal)' : ''}`
      };
    });
    const frontierPolyline = dots.filter(d => d.optimal).map(d => `${d.cx},${d.cy}`).join(' ');
    return { frontierPolyline, dots, maxCost, maxY };
  }

  private startPolling(): void {
    this.stopPolling();
    this.pollTimer = setInterval(() => {
      if (!this.autoRefresh) return;
      if (this.runningJobsCount > 0 || this.selectedJob?.status === 'running') {
        this.loadJobs();
        if (this.selectedJob?.status === 'running') {
          this.inspectJob(this.selectedJob.jobId);
        }
      }
    }, 4000);
  }

  private stopPolling(): void {
    if (this.pollTimer !== null) {
      clearInterval(this.pollTimer);
      this.pollTimer = null;
    }
  }

  private notify(message: string): void {
    this.snackBar?.open(message, 'Dismiss', { duration: 3500 });
  }

  private describeError(err: any, fallback: string): string {
    return err?.error?.message || err?.error?.error || err?.message || fallback;
  }
}

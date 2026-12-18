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
import {
  EvalCatalogResponse,
  EvalFamilyInfo,
  EvalJobEntry,
  EvalQuickPreset,
  EvalReportDetailResponse,
  EvalReportSummary,
  EvalRunRequest,
  EvalSuiteSpec,
  HarnessEvalsService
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

  constructor(
    private readonly evalsService: HarnessEvalsService,
    @Optional() private readonly snackBar?: MatSnackBar
  ) {}

  ngOnInit(): void {
    this.refreshAll();
    this.startPolling();
  }

  ngOnDestroy(): void {
    this.stopPolling();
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
          if (!this.selectedSuite && this.allSuites.length > 0) {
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

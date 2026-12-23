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
import { ActivatedRoute, Router } from '@angular/router';
import { MatButtonModule } from '@angular/material/button';
import { MatCardModule } from '@angular/material/card';
import { MatCheckboxModule } from '@angular/material/checkbox';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatIconModule } from '@angular/material/icon';
import { MatInputModule } from '@angular/material/input';
import { MatProgressBarModule } from '@angular/material/progress-bar';
import { MatProgressSpinnerModule } from '@angular/material/progress-spinner';
import { MatSelectModule } from '@angular/material/select';
import { MatSlideToggleModule } from '@angular/material/slide-toggle';
import { MatSnackBar, MatSnackBarModule } from '@angular/material/snack-bar';
import { MatTabsModule } from '@angular/material/tabs';
import { MatTooltipModule } from '@angular/material/tooltip';
import { Subscription } from 'rxjs';
import { finalize } from 'rxjs/operators';
import {
  HarnessModelWorkflowsService,
  ModelWorkflowCatalogResponse,
  ModelWorkflowJob,
  ModelWorkflowSpec,
  StartModelWorkflowRequest
} from './model-workflows-page.service';
import { HarnessSourcesService, LocalModelEntry } from '../sources-page/sources-page.service';
import { LocalModelsPanelComponent } from '../local-models-panel/local-models-panel.component';

@Component({
  selector: 'app-model-workflows-page',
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
    MatProgressBarModule,
    MatProgressSpinnerModule,
    MatSelectModule,
    MatSlideToggleModule,
    MatSnackBarModule,
    MatTabsModule,
    MatTooltipModule,
    LocalModelsPanelComponent
  ],
  templateUrl: './model-workflows-page.component.html',
  styleUrls: ['./model-workflows-page.component.css']
})
export class ModelWorkflowsPageComponent implements OnInit, OnDestroy {
  activeTab = 0;
  openDiagnosticsSection = false;
  loadingCatalog = false;
  loadingJobs = false;
  submitting = false;
  registering = false;
  modelActionBusyId: string | null = null;
  errorMessage = '';

  catalog: ModelWorkflowCatalogResponse | null = null;
  jobs: ModelWorkflowJob[] = [];
  selectedJob: ModelWorkflowJob | null = null;
  jobStatusFilter = 'all';

  // Launch form state
  selectedWorkflow = 'finetune';
  baseModelId = '';
  outputModelId = '';
  teacherModelId = '';
  rewardModelId = '';
  datasetMode: 'file' | 'sessions' = 'file';
  datasetPath = '';
  fromSessions = 'all';
  peftType = 'LORA';
  loraRank = 8;
  loraAlpha = 16;
  mergeAdapter = true;
  epochs = 1;
  batchSize = 2;
  learningRate = 0.0002;
  optimizer = 'adam';
  maxSeqLength = 128;

  // Abliteration options
  abliterationMethod = 'PROJECTED';
  layerSelection = 'BEST_SINGLE';
  topK = 3;
  ablationStrength = 1.0;
  winsorize = true;
  harmfulPromptsFile = '';
  harmlessPromptsFile = '';
  maxPrompts = 16;

  // Alignment options
  alignmentAlgorithm = 'DPO';
  alignmentBeta = 0.1;

  // Distillation options
  distillationTemperature = 2.0;
  distillationAlpha = 0.5;

  // Optimize options
  optimizationProfile = 'INFERENCE';
  optimizationDtype = '';

  // Evaluate options
  evalBenchmark = 'perplexity';
  evalLimit = 32;

  saveToCatalog = true;
  viaStaging = false;
  dryRun = false;
  tagsInput = '';

  // Catalog registration form
  regModelId = '';
  regSourcePath = '';
  regBaseModelId = '';
  regWorkflowType = 'IMPORTED';
  regAdapterOnly = false;

  private activeEventSource: EventSource | null = null;
  private routeSub: Subscription | null = null;

  constructor(
    private readonly workflowsApi: HarnessModelWorkflowsService,
    private readonly sourcesApi: HarnessSourcesService,
    @Optional() private readonly route?: ActivatedRoute,
    @Optional() private readonly router?: Router,
    @Optional() private readonly snackBar?: MatSnackBar
  ) {}

  ngOnInit(): void {
    if (this.route) {
      this.routeSub = this.route.queryParamMap.subscribe(params => {
        const wf = params.get('workflow');
        const base = params.get('baseModel');
        const tab = (params.get('tab') || '').trim().toLowerCase();
        const section = (params.get('section') || '').trim().toLowerCase();
        if (wf) this.selectedWorkflow = wf;
        if (base) this.baseModelId = base;
        this.openDiagnosticsSection = section === 'diagnostics' || section === 'log-level' || section === 'logging';
        if (tab === 'jobs') this.activeTab = 2;
        else if (tab === 'workflows' || tab === 'studio' || wf || base) this.activeTab = 1;
        else if (tab === 'installed' || tab === 'catalog' || tab === 'local-models' || this.openDiagnosticsSection) this.activeTab = 0;
      });
    }
    this.refreshAll();
  }

  ngOnDestroy(): void {
    this.closeStream();
    this.routeSub?.unsubscribe();
  }

  refreshAll(): void {
    this.loadCatalog();
    this.loadJobs();
  }

  loadCatalog(): void {
    this.loadingCatalog = true;
    this.errorMessage = '';
    this.workflowsApi.getCatalog()
      .pipe(finalize(() => { this.loadingCatalog = false; }))
      .subscribe({
        next: res => {
          this.catalog = res;
          if (!this.baseModelId && res.models?.length) {
            const firstDeployable = res.models.find(m => m.deployable !== false && m.artifactKind !== 'PEFT_ADAPTER');
            this.baseModelId = (firstDeployable || res.models[0]).id;
          }
        },
        error: err => {
          this.errorMessage = err?.error?.message || err?.message || 'Failed to load model workflows catalog.';
        }
      });
  }

  loadJobs(): void {
    this.loadingJobs = true;
    this.workflowsApi.listJobs(this.jobStatusFilter)
      .pipe(finalize(() => { this.loadingJobs = false; }))
      .subscribe({
        next: res => {
          this.jobs = res.jobs || [];
          if (this.selectedJob) {
            const updated = this.jobs.find(j => j.jobId === this.selectedJob?.jobId);
            if (updated) {
              this.selectedJob = { ...this.selectedJob, ...updated };
            }
          }
        },
        error: err => {
          this.notify(err?.error?.message || err?.message || 'Failed to load workflow jobs.');
        }
      });
  }

  get currentWorkflowSpec(): ModelWorkflowSpec | undefined {
    return this.catalog?.workflows?.find(w => w.id === this.selectedWorkflow);
  }

  get catalogModels(): LocalModelEntry[] {
    return this.catalog?.models || [];
  }

  get standaloneModels(): LocalModelEntry[] {
    return this.catalogModels.filter(m => m.deployable !== false && m.artifactKind !== 'PEFT_ADAPTER');
  }

  get adapterEntries(): LocalModelEntry[] {
    return this.catalogModels.filter(m => m.artifactKind === 'PEFT_ADAPTER' || m.deployable === false);
  }

  selectWorkflow(id: string): void {
    this.selectedWorkflow = id;
    if (id === 'peft-merge' && this.adapterEntries.length > 0 && !this.adapterEntries.some(a => a.id === this.baseModelId)) {
      this.baseModelId = this.adapterEntries[0].id;
    }
  }

  launchWorkflow(): void {
    if (!this.baseModelId.trim()) {
      this.notify('Select or enter a base model first.');
      return;
    }
    const spec = this.currentWorkflowSpec;
    const useSessions = this.selectedWorkflow === 'finetune' && this.datasetMode === 'sessions';
    if (spec?.requiresDataset && !useSessions && !this.datasetPath.trim()) {
      this.notify('Provide a dataset JSONL/CSV path (or switch to Chat Sessions export).');
      return;
    }
    if (spec?.supportsTeacher && !this.teacherModelId.trim()) {
      this.notify('Select a teacher model for distillation.');
      return;
    }

    const req: StartModelWorkflowRequest = {
      workflowType: this.selectedWorkflow,
      baseModelId: this.baseModelId.trim(),
      outputModelId: this.outputModelId.trim() || undefined,
      saveToCatalog: this.saveToCatalog,
      viaStaging: this.viaStaging,
      dryRun: this.dryRun,
      tags: this.parseTags(this.tagsInput)
    };

    if (useSessions) {
      req.fromSessions = this.fromSessions.trim() || 'all';
    } else if (this.datasetPath.trim()) {
      req.datasetPath = this.datasetPath.trim();
    }

    if (spec?.supportsPeft) {
      req.peftType = this.peftType;
      if (this.peftType !== 'FULL') {
        req.loraRank = this.loraRank;
        req.loraAlpha = this.loraAlpha;
        req.mergeAdapter = this.mergeAdapter;
        req.adapterOnly = !this.mergeAdapter;
      }
    }

    if (['finetune', 'align', 'distill', 'pretrain'].includes(this.selectedWorkflow)) {
      req.epochs = this.epochs;
      req.batchSize = this.batchSize;
      req.learningRate = this.learningRate;
      req.optimizer = this.optimizer;
      req.maxSeqLength = this.maxSeqLength;
    }

    if (this.selectedWorkflow === 'abliterate') {
      req.abliterationMethod = this.abliterationMethod;
      req.layerSelection = this.layerSelection;
      if (this.layerSelection === 'TOP_K') req.topK = this.topK;
      req.ablationStrength = this.ablationStrength;
      req.winsorize = this.winsorize;
      req.maxPrompts = this.maxPrompts;
      if (this.harmfulPromptsFile.trim()) req.harmfulPromptsFile = this.harmfulPromptsFile.trim();
      if (this.harmlessPromptsFile.trim()) req.harmlessPromptsFile = this.harmlessPromptsFile.trim();
    }

    if (this.selectedWorkflow === 'align') {
      req.alignmentAlgorithm = this.alignmentAlgorithm;
      req.alignmentBeta = this.alignmentBeta;
      if (this.rewardModelId.trim()) req.rewardModelId = this.rewardModelId.trim();
    }

    if (this.selectedWorkflow === 'distill') {
      req.teacherModelId = this.teacherModelId.trim();
      req.distillationTemperature = this.distillationTemperature;
      req.distillationAlpha = this.distillationAlpha;
    }

    if (this.selectedWorkflow === 'optimize') {
      req.optimizationProfile = this.optimizationProfile;
      if (this.optimizationDtype) req.optimizationDtype = this.optimizationDtype;
    }

    if (this.selectedWorkflow === 'evaluate') {
      req.evalBenchmark = this.evalBenchmark;
      req.evalLimit = this.evalLimit;
    }

    this.submitting = true;
    this.workflowsApi.startWorkflow(req)
      .pipe(finalize(() => { this.submitting = false; }))
      .subscribe({
        next: job => {
          this.notify(job.dryRun
            ? `Dry run validated for ${job.workflowType} (${job.outputModelId || job.baseModelId}).`
            : `Started ${job.workflowType} job ${job.jobId}.`);
          this.selectedJob = job;
          if (!job.dryRun) {
            this.activeTab = 1;
            this.loadJobs();
            this.watchJobStream(job.jobId);
          }
        },
        error: err => {
          this.notify(err?.error?.message || err?.message || 'Failed to launch model workflow.');
        }
      });
  }

  inspectJob(job: ModelWorkflowJob): void {
    this.workflowsApi.getJob(job.jobId, 150).subscribe({
      next: detail => {
        this.selectedJob = detail;
        if (detail.status === 'RUNNING') {
          this.watchJobStream(detail.jobId);
        }
      },
      error: err => this.notify(err?.error?.message || err?.message || 'Failed to load job details.')
    });
  }

  watchJobStream(jobId: string): void {
    this.closeStream();
    if (typeof EventSource === 'undefined') return;
    const es = new EventSource(this.workflowsApi.streamJobUrl(jobId));
    this.activeEventSource = es;
    es.addEventListener('job', (ev: MessageEvent) => {
      try {
        const snap = JSON.parse(ev.data) as ModelWorkflowJob;
        this.selectedJob = snap;
        this.upsertJobInList(snap);
      } catch {
        // ignore parse errors
      }
    });
    es.addEventListener('complete', (ev: MessageEvent) => {
      try {
        const snap = JSON.parse(ev.data) as ModelWorkflowJob;
        this.selectedJob = snap;
        this.upsertJobInList(snap);
      } catch {
        // ignore
      }
      this.closeStream();
      this.loadCatalog();
    });
    es.onerror = () => {
      this.closeStream();
    };
  }

  cancelJob(jobId: string): void {
    this.workflowsApi.cancelJob(jobId).subscribe({
      next: res => {
        this.notify(res.message || `Cancelled job ${jobId}.`);
        this.closeStream();
        this.loadJobs();
      },
      error: err => this.notify(err?.error?.message || err?.message || 'Failed to cancel job.')
    });
  }

  registerExternalModel(): void {
    if (!this.regModelId.trim() || !this.regSourcePath.trim()) {
      this.notify('Both Model ID and Source Path are required.');
      return;
    }
    this.registering = true;
    this.workflowsApi.registerModel({
      modelId: this.regModelId.trim(),
      sourcePath: this.regSourcePath.trim(),
      baseModelId: this.regBaseModelId.trim() || undefined,
      workflowType: this.regWorkflowType || 'IMPORTED',
      adapterOnly: this.regAdapterOnly
    })
      .pipe(finalize(() => { this.registering = false; }))
      .subscribe({
        next: res => {
          this.notify(res.message || `Registered ${this.regModelId} in local catalog.`);
          this.regModelId = '';
          this.regSourcePath = '';
          this.loadCatalog();
        },
        error: err => this.notify(err?.error?.message || err?.message || 'Failed to register model.')
      });
  }

  startServingModel(modelId: string): void {
    this.modelActionBusyId = modelId;
    this.sourcesApi.startLocalModel(modelId)
      .pipe(finalize(() => { this.modelActionBusyId = null; }))
      .subscribe({
        next: () => {
          this.notify(`Started local server for ${modelId}.`);
          this.loadCatalog();
          this.sourcesApi.notifyLocalModelsChanged?.();
        },
        error: err => this.notify(err?.error?.message || err?.message || `Failed to start ${modelId}.`)
      });
  }

  stopServingModel(modelId: string): void {
    this.modelActionBusyId = modelId;
    this.sourcesApi.stopLocalModel(modelId)
      .pipe(finalize(() => { this.modelActionBusyId = null; }))
      .subscribe({
        next: () => {
          this.notify(`Stopped local server for ${modelId}.`);
          this.loadCatalog();
          this.sourcesApi.notifyLocalModelsChanged?.();
        },
        error: err => this.notify(err?.error?.message || err?.message || `Failed to stop ${modelId}.`)
      });
  }

  removeCatalogModel(modelId: string): void {
    this.modelActionBusyId = modelId;
    this.sourcesApi.removeLocalModel(modelId)
      .pipe(finalize(() => { this.modelActionBusyId = null; }))
      .subscribe({
        next: () => {
          this.notify(`Removed ${modelId} from local model catalog.`);
          this.loadCatalog();
          this.sourcesApi.notifyLocalModelsChanged?.();
        },
        error: err => this.notify(err?.error?.message || err?.message || `Failed to remove ${modelId}.`)
      });
  }

  useInChat(modelId: string): void {
    if (this.router) {
      this.router.navigate(['/chat'], { queryParams: { provider: 'kompile-local', model: modelId } });
    }
  }

  prepareWorkflowForModel(modelId: string, workflowId: string): void {
    this.selectedWorkflow = workflowId;
    this.baseModelId = modelId;
    this.activeTab = 1;
  }

  formatBytes(bytes?: number): string {
    if (!bytes || bytes <= 0) return '—';
    const units = ['B', 'KB', 'MB', 'GB', 'TB'];
    let v = bytes;
    let u = 0;
    while (v >= 1024 && u < units.length - 1) {
      v /= 1024;
      u++;
    }
    return `${v.toFixed(v >= 10 ? 0 : 1)} ${units[u]}`;
  }

  metricEntries(metrics?: Record<string, any>): Array<{ key: string; value: string }> {
    if (!metrics) return [];
    return Object.entries(metrics)
      .filter(([, v]) => v !== null && v !== undefined && typeof v !== 'object')
      .map(([key, v]) => ({
        key,
        value: typeof v === 'number' ? (Number.isInteger(v) ? String(v) : v.toFixed(4)) : String(v)
      }));
  }

  private upsertJobInList(snap: ModelWorkflowJob): void {
    const idx = this.jobs.findIndex(j => j.jobId === snap.jobId);
    if (idx >= 0) {
      this.jobs[idx] = snap;
    } else {
      this.jobs = [snap, ...this.jobs];
    }
  }

  private parseTags(raw: string): string[] {
    return raw.split(',').map(s => s.trim()).filter(Boolean);
  }

  private closeStream(): void {
    if (this.activeEventSource) {
      this.activeEventSource.close();
      this.activeEventSource = null;
    }
  }

  private notify(msg: string): void {
    this.snackBar?.open(msg, 'Dismiss', { duration: 4500 });
  }
}

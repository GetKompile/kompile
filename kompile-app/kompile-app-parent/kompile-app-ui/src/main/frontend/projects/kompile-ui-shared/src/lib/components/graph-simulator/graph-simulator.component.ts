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

import { Component, EventEmitter, NgZone, OnDestroy, OnInit, Optional, Output } from '@angular/core';
import { CommonModule } from '@angular/common';
import { FormsModule } from '@angular/forms';
import { Router } from '@angular/router';
import { MatButtonModule } from '@angular/material/button';
import { MatButtonToggleModule } from '@angular/material/button-toggle';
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
import { MatTooltipModule } from '@angular/material/tooltip';

import { FactSheet } from '../../models/api-models';
import { GraphVisualizerComponent } from '../../components/graph-visualizer/graph-visualizer.component';
import { ReasoningTrailComponent } from '../../components/reasoning-trail/reasoning-trail.component';
import { FactSheetService } from '../../services/fact-sheet.service';
import { ExplainResponse, KbGroundingService } from '../../services/kb-grounding.service';
import {
  GraphSimulatorService,
  SimInferredFact,
  SimRunSnapshot,
  SimScenario,
  SimTickReport,
  SimTruthOverlay,
  StartSimRunRequest
} from '../../services/graph-simulator.service';

/**
 * Graph Simulator ("Graph Lab") — hydrate a sandbox fact-sheet graph from a synthetic scenario,
 * run the existing reasoning cascade over it, and watch what patterns it learns in the EXISTING
 * graph visualizer, scored against the scenario's planted ground truth.
 * See docs/architecture/graph-simulator-design.md.
 */
@Component({
  selector: 'app-graph-simulator',
  standalone: true,
  imports: [
    CommonModule,
    FormsModule,
    MatButtonModule,
    MatButtonToggleModule,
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
    MatTooltipModule,
    GraphVisualizerComponent,
    ReasoningTrailComponent
  ],
  templateUrl: './graph-simulator.component.html',
  styleUrls: ['./graph-simulator.component.css']
})
export class GraphSimulatorComponent implements OnInit, OnDestroy {

  /** Ask the host to show the sim sheet's graph (Graphs hub jumps to its Visualizer sub-tab). */
  @Output() navigateToTab = new EventEmitter<string>();

  readonly stages = ['DERIVATION', 'PRUNE_COMPACT', 'GNN_SCORING', 'ONTOLOGY_CONFORMANCE', 'HEALTH'];
  readonly bandOrder = ['ESTABLISHED', 'HIGH', 'PROBABLE', 'SPECULATIVE', 'SUPPRESSED'];

  sourceMode: 'synthetic' | 'fork' = 'synthetic';
  scenarios: SimScenario[] = [];
  selectedScenario: SimScenario | null = null;
  availableFactSheets: FactSheet[] = [];
  forkFactSheetId: number | null = null;
  forkTicks = 1;
  paramValues: Record<string, number> = {};
  seed = 42;
  mode: 'ALL' | 'STEP' | 'PLAY' = 'PLAY';
  reasonEveryK = 1;
  stageEnabled: Record<string, boolean> = {};
  dryRun = false;
  starting = false;

  runs: SimRunSnapshot[] = [];
  activeRun: SimRunSnapshot | null = null;
  truth: SimTruthOverlay | null = null;
  /** nodeId → recovery status; drives the visualizer's ground-truth compare tint. */
  truthNodeMap: Record<string, string> | null = null;
  revealTruth = false;
  showViz = true;

  // Learned-fact inline explanation inspector
  selectedFact: SimInferredFact | null = null;
  factExplanation: ExplainResponse | null = null;
  explainingFact = false;
  explainFactError: string | null = null;

  private eventSource: EventSource | null = null;
  private refreshTimer: ReturnType<typeof setTimeout> | null = null;
  private pollTimer: ReturnType<typeof setInterval> | null = null;

  constructor(private simulator: GraphSimulatorService,
              private factSheetService: FactSheetService,
              private kbGrounding: KbGroundingService,
              private snackBar: MatSnackBar,
              private zone: NgZone,
              @Optional() private router?: Router) {
    this.stages.forEach(s => this.stageEnabled[s] = true);
  }

  ngOnInit(): void {
    this.simulator.scenarios().subscribe({
      next: list => {
        this.scenarios = list;
        if (list.length > 0) {
          this.selectScenario(list[0]);
        }
      },
      error: () => this.snackBar.open('Failed to load simulator scenarios', 'Dismiss', { duration: 4000 })
    });
    this.loadForkableFactSheets();
    this.refreshRuns();
    // Fallback safety poll while a run is actively working (native SSE is primary).
    this.pollTimer = setInterval(() => {
      if (this.activeRun && ['HYDRATING', 'REASONING', 'SCORING'].includes(this.activeRun.status)) {
        this.refreshActiveRun();
      }
    }, 3000);
  }

  private loadForkableFactSheets(): void {
    this.factSheetService.loadSheets().subscribe({
      next: sheets => {
        this.availableFactSheets = (sheets || []).filter(
          s => !(s.description || '').includes('Graph Simulator sandbox')
        );
        if (this.forkFactSheetId === null && this.availableFactSheets.length > 0) {
          this.forkFactSheetId = this.availableFactSheets[0].id;
        }
      },
      error: () => { this.availableFactSheets = []; }
    });
  }

  ngOnDestroy(): void {
    this.closeStream();
    if (this.refreshTimer) clearTimeout(this.refreshTimer);
    if (this.pollTimer) clearInterval(this.pollTimer);
  }

  // ── setup rail ────────────────────────────────────────────────────────────────

  selectScenario(scenario: SimScenario): void {
    this.selectedScenario = scenario;
    this.paramValues = {};
    scenario.params.forEach(p => this.paramValues[p.key] = p.defaultValue);
  }

  onScenarioSelected(id: string): void {
    const scenario = this.scenarios.find(s => s.id === id);
    if (scenario) this.selectScenario(scenario);
  }

  start(): void {
    if (this.starting) return;
    if (this.sourceMode === 'synthetic' && !this.selectedScenario) return;
    if (this.sourceMode === 'fork' && this.forkFactSheetId === null) return;
    const enabled = this.stages.filter(s => this.stageEnabled[s]);
    const request: StartSimRunRequest = this.sourceMode === 'fork'
      ? {
          forkFactSheetId: this.forkFactSheetId!,
          seed: this.seed,
          params: { ticks: Math.max(1, Math.min(20, this.forkTicks || 1)) },
          mode: this.mode,
          reasonEveryK: this.mode === 'ALL' ? 0 : this.reasonEveryK,
          enabledStages: enabled.length === this.stages.length ? [] : enabled,
          dryRun: this.dryRun
        }
      : {
          scenarioId: this.selectedScenario!.id,
          seed: this.seed,
          params: this.paramValues,
          mode: this.mode,
          reasonEveryK: this.mode === 'ALL' ? 0 : this.reasonEveryK,
          enabledStages: enabled.length === this.stages.length ? [] : enabled,
          dryRun: this.dryRun
        };
    this.starting = true;
    this.simulator.start(request).subscribe({
      next: run => {
        this.starting = false;
        this.attach(run);
        this.refreshRuns();
        this.snackBar.open(`Run ${run.runId} started on sandbox sheet #${run.factSheetId}`,
          'OK', { duration: 4000 });
      },
      error: err => {
        this.starting = false;
        this.snackBar.open('Start failed: ' + (err?.error?.error || err?.message || 'unknown error'),
          'Dismiss', { duration: 6000 });
      }
    });
  }

  canStart(): boolean {
    if (this.starting) return false;
    return this.sourceMode === 'fork' ? this.forkFactSheetId !== null : !!this.selectedScenario;
  }

  // ── run attachment + live updates ─────────────────────────────────────────────

  attach(run: SimRunSnapshot): void {
    this.activeRun = run;
    this.truth = null;
    this.truthNodeMap = null;
    this.revealTruth = false;
    this.selectedFact = null;
    this.factExplanation = null;
    this.explainFactError = null;
    this.openStream(run.runId);
    this.bumpVisualizer();
  }

  refreshRuns(): void {
    this.simulator.runs().subscribe(list => this.runs = list);
  }

  refreshActiveRun(): void {
    if (!this.activeRun) return;
    const id = this.activeRun.runId;
    this.simulator.run(id).subscribe({
      next: run => {
        if (this.activeRun?.runId !== id) return;
        const graphChanged =
          run.ticksApplied !== this.activeRun.ticksApplied
          || run.nodesCreated !== this.activeRun.nodesCreated
          || run.edgesCreated !== this.activeRun.edgesCreated
          || run.timeline.length !== this.activeRun.timeline.length
          || JSON.stringify(run.lastScore) !== JSON.stringify(this.activeRun.lastScore);
        const finishedNow = this.activeRun.status !== run.status
          && ['COMPLETED', 'ERROR', 'PAUSED', 'WAITING'].includes(run.status);
        this.activeRun = run;
        if (graphChanged) {
          this.bumpVisualizer();
          if (this.revealTruth) this.loadTruth();
        }
        if (finishedNow) {
          this.refreshRuns();
        }
      },
      error: () => { /* run may have been disposed elsewhere */ }
    });
  }

  private openStream(runId: string): void {
    this.closeStream();
    const source = new EventSource(this.simulator.streamUrl(runId));
    ['snapshot', 'started', 'progress', 'phase_change', 'source_complete', 'decision']
      .forEach(name => source.addEventListener(name, () => this.zone.run(() => this.scheduleRefresh())));
    ['completed', 'error', 'cancelled']
      .forEach(name => source.addEventListener(name, () => this.zone.run(() => {
        this.scheduleRefresh();
        this.refreshRuns();
      })));
    source.onerror = () => { /* EventSource auto-reconnects; polling covers gaps */ };
    this.eventSource = source;
  }

  private closeStream(): void {
    if (this.eventSource) {
      this.eventSource.close();
      this.eventSource = null;
    }
  }

  private scheduleRefresh(): void {
    if (this.refreshTimer) return;
    this.refreshTimer = setTimeout(() => {
      this.refreshTimer = null;
      this.refreshActiveRun();
    }, 300);
  }

  /** Re-create the embedded visualizer so it reloads the sim graph after a reasoning pass. */
  bumpVisualizer(): void {
    this.showViz = false;
    setTimeout(() => this.showViz = true, 50);
  }

  // ── run controls ──────────────────────────────────────────────────────────────

  step(): void {
    if (!this.activeRun) return;
    this.simulator.step(this.activeRun.runId).subscribe(r => {
      this.activeRun = r;
      this.scheduleRefresh();
    });
  }

  play(): void {
    if (!this.activeRun) return;
    this.simulator.play(this.activeRun.runId).subscribe(r => {
      this.activeRun = r;
      this.scheduleRefresh();
    });
  }

  pause(): void {
    if (!this.activeRun) return;
    this.simulator.pause(this.activeRun.runId).subscribe(r => {
      this.activeRun = r;
      this.refreshRuns();
    });
  }

  reasonNow(): void {
    if (!this.activeRun) return;
    this.simulator.reason(this.activeRun.runId).subscribe(r => {
      this.activeRun = r;
      this.scheduleRefresh();
    });
  }

  promote(): void {
    if (!this.activeRun) return;
    this.simulator.promote(this.activeRun.runId).subscribe(res => {
      this.snackBar.open(`Sandbox kept as permanent fact sheet #${res.factSheetId}`, 'OK', { duration: 4000 });
      this.loadForkableFactSheets();
      this.refreshRuns();
    });
  }

  dispose(run: SimRunSnapshot): void {
    if (!confirm(`Dispose run ${run.runId} and delete its sandbox sheet #${run.factSheetId}?`)) return;
    this.simulator.dispose(run.runId).subscribe({
      next: () => {
        if (this.activeRun?.runId === run.runId) {
          this.activeRun = null;
          this.truth = null;
          this.closeStream();
        }
        this.refreshRuns();
        this.snackBar.open('Run disposed', 'OK', { duration: 3000 });
      },
      error: err => this.snackBar.open('Dispose failed: ' + (err?.error?.error || 'unknown'),
        'Dismiss', { duration: 5000 })
    });
  }

  openInGraphsHub(): void {
    if (!this.activeRun) return;
    this.factSheetService.activateSheet(this.activeRun.factSheetId).subscribe({
      next: () => {
        if (this.navigateToTab.observed) {
          this.navigateToTab.emit('visualizer');
        } else if (this.router) {
          this.router.navigate(['/explore']);
        }
        this.snackBar.open('Sandbox sheet activated — opening in the graph visualizer', 'OK', { duration: 3000 });
      },
      error: () => this.snackBar.open('Could not activate the sandbox sheet', 'Dismiss', { duration: 4000 })
    });
  }

  // ── learned-fact explanation inspector ───────────────────────────────────────

  inspectFact(fact: SimInferredFact): void {
    if (!this.activeRun || !fact?.atomKey) return;
    if (this.selectedFact?.atomKey === fact.atomKey) {
      this.selectedFact = null;
      this.factExplanation = null;
      this.explainFactError = null;
      return;
    }
    this.selectedFact = fact;
    this.factExplanation = null;
    this.explainFactError = null;
    this.explainingFact = true;
    this.kbGrounding.explain({ atom: fact.atomKey, factSheetId: this.activeRun.factSheetId }).subscribe({
      next: res => {
        this.explainingFact = false;
        this.factExplanation = res;
      },
      error: err => {
        this.explainingFact = false;
        this.explainFactError = err?.error?.message || err?.message || 'Could not explain fact';
      }
    });
  }

  openFactInQa(fact: SimInferredFact): void {
    if (!this.activeRun || !fact?.atomKey || !this.router) return;
    this.factSheetService.activateSheet(this.activeRun.factSheetId).subscribe({
      next: () => {
        this.router!.navigate(['/ask'], { queryParams: { atom: fact.atomKey, mode: 'explain' } });
      },
      error: () => {
        this.router!.navigate(['/ask'], { queryParams: { atom: fact.atomKey, mode: 'explain' } });
      }
    });
  }

  // ── timeline / learning curves & calibration ─────────────────────────────────

  reasonedTimeline(): SimTickReport[] {
    return (this.activeRun?.timeline || []).filter(t => t.reasoned);
  }

  /** SVG polyline points (240x56 viewBox) for Macro-F1 across reasoned ticks. */
  f1SparklinePoints(): string {
    const pts = this.reasonedTimeline();
    if (pts.length === 0) return '';
    const w = 240;
    const h = 56;
    const pad = 6;
    return pts.map((t, idx) => {
      const x = pts.length === 1 ? w / 2 : pad + (idx * (w - pad * 2)) / (pts.length - 1);
      const f1 = Math.max(0, Math.min(1, Number(t.score?.macroF1 ?? 0)));
      const y = h - pad - f1 * (h - pad * 2);
      return `${x.toFixed(1)},${y.toFixed(1)}`;
    }).join(' ');
  }

  f1SparklineDots(): { x: number; y: number; tick: number; f1: number; derived: number }[] {
    const pts = this.reasonedTimeline();
    if (pts.length === 0) return [];
    const w = 240;
    const h = 56;
    const pad = 6;
    return pts.map((t, idx) => {
      const x = pts.length === 1 ? w / 2 : pad + (idx * (w - pad * 2)) / (pts.length - 1);
      const f1 = Math.max(0, Math.min(1, Number(t.score?.macroF1 ?? 0)));
      const y = h - pad - f1 * (h - pad * 2);
      const derived = Number(t.hydration?.['relationsDerived'] ?? 0);
      return { x, y, tick: t.tick + 1, f1, derived };
    });
  }

  calibrationBuckets(): { label: string; count: number; confPct: number; accPct: number }[] {
    const buckets = this.activeRun?.lastScore?.calibration || [];
    return buckets
      .filter(b => b.count > 0)
      .map(b => ({
        label: `${Math.round(b.lo * 100)}–${Math.round(b.hi * 100)}%`,
        count: b.count,
        confPct: Math.round(Math.max(0, Math.min(1, b.meanConfidence)) * 100),
        accPct: Math.round(Math.max(0, Math.min(1, b.accuracy)) * 100)
      }));
  }

  totalDerivedLastPass(): number {
    const last = this.lastReasonedReport();
    return Number(last?.hydration?.['relationsDerived'] ?? 0);
  }

  totalMaterializedLastPass(): number {
    const last = this.lastReasonedReport();
    return Number(last?.hydration?.['factsMaterialized'] ?? 0);
  }

  // ── ground truth ──────────────────────────────────────────────────────────────

  toggleTruth(): void {
    this.revealTruth = !this.revealTruth;
    if (this.revealTruth) this.loadTruth();
  }

  loadTruth(): void {
    if (!this.activeRun) return;
    this.simulator.groundTruth(this.activeRun.runId).subscribe(t => {
      this.truth = t;
      this.rebuildTruthNodeMap();
    });
  }

  /** Endpoint nodes of truth/hallucinated items, tinted by worst status (violation > hallucinated > missed > recovered). */
  private rebuildTruthNodeMap(): void {
    if (!this.truth) {
      this.truthNodeMap = null;
      return;
    }
    const rank: Record<string, number> = { recovered: 0, missed: 1, hallucinated: 2, violation: 3 };
    const map: Record<string, string> = {};
    const put = (nodeId: string | undefined, status: string) => {
      if (!nodeId) return;
      const current = map[nodeId];
      if (current === undefined || (rank[status] ?? -1) > (rank[current] ?? -1)) {
        map[nodeId] = status;
      }
    };
    for (const e of this.truth.edges) {
      if (e.status === 'pending' || e.status === 'avoided') continue;
      put(e.sourceNodeId, e.status);
      put(e.targetNodeId, e.status);
    }
    for (const h of this.truth.hallucinatedEdges) {
      put(h.sourceNodeId, 'hallucinated');
      put(h.targetNodeId, 'hallucinated');
    }
    this.truthNodeMap = map;
  }

  // ── template helpers ──────────────────────────────────────────────────────────

  statusClass(status: string | undefined): string {
    switch (status) {
      case 'HYDRATING': case 'REASONING': case 'SCORING': return 'status-working';
      case 'COMPLETED': return 'status-done';
      case 'ERROR': return 'status-error';
      case 'PAUSED': case 'WAITING': return 'status-paused';
      default: return 'status-idle';
    }
  }

  truthStatusIcon(status: string): string {
    switch (status) {
      case 'recovered': return 'check_circle';
      case 'missed': return 'help_outline';
      case 'violation': return 'warning';
      case 'avoided': return 'shield';
      default: return 'hourglass_empty';
    }
  }

  /** Band distribution of the latest reasoned tick, as proportional bar segments. */
  bandSegments(): { band: string; count: number; pct: number }[] {
    const report = this.lastReasonedReport();
    const bands = report?.learning?.bandCounts as Record<string, number> | undefined;
    if (!bands) return [];
    const total = Object.values(bands).reduce((a, b) => a + b, 0);
    if (total <= 0) return [];
    return this.bandOrder
      .filter(b => (bands[b] || 0) > 0)
      .map(b => ({ band: b, count: bands[b], pct: Math.round(100 * bands[b] / total) }));
  }

  lastReasonedReport(): SimTickReport | null {
    const timeline = this.activeRun?.timeline || [];
    for (let i = timeline.length - 1; i >= 0; i--) {
      if (timeline[i].reasoned) return timeline[i];
    }
    return null;
  }

  transcriptTail(): string[] {
    const t = this.activeRun?.transcript || [];
    return t.slice(Math.max(0, t.length - 14));
  }

  isWorking(): boolean {
    return !!this.activeRun && ['HYDRATING', 'REASONING', 'SCORING'].includes(this.activeRun.status);
  }
}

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

import { Component, OnInit, OnDestroy, OnChanges, SimpleChanges, Input, Optional } from '@angular/core';
import { CommonModule } from '@angular/common';
import { FormsModule } from '@angular/forms';
import { MatIconModule } from '@angular/material/icon';
import { MatSnackBar, MatSnackBarModule } from '@angular/material/snack-bar';
import { MatTabsModule } from '@angular/material/tabs';
import { MatButtonModule } from '@angular/material/button';
import { MatTooltipModule } from '@angular/material/tooltip';
import { Router, ActivatedRoute } from '@angular/router';
import { Subject, takeUntil } from 'rxjs';

import { FactSheetService } from '../../services/fact-sheet.service';
import { GraphCatalogService, GraphCatalogSnapshot } from '../../services/graph-catalog.service';
import {
  ActiveKgraphState,
  KgraphActivationService,
  KgraphArchiveItem
} from '../../services/kgraph-activation.service';
import { FactSheet } from '../../models/api-models';
import { GraphNode } from '../../models/graph-models';
import { GraphOverviewComponent } from '../../components/graph-overview/graph-overview.component';
import { GraphMaintenanceHubComponent } from '../graph-maintenance-hub/graph-maintenance-hub.component';
import { GraphHealthPanelComponent } from '../graph-health-panel/graph-health-panel.component';
import { GraphRulesPanelComponent } from '../graph-rules-panel/graph-rules-panel.component';
import { GraphIoPanelComponent } from '../graph-io-panel/graph-io-panel.component';
import { GraphPipelinesPanelComponent } from '../graph-pipelines-panel/graph-pipelines-panel.component';
import { GraphProvenancePanelComponent } from '../graph-provenance-panel/graph-provenance-panel.component';
import { GraphDiffPanelComponent } from '../graph-diff-panel/graph-diff-panel.component';
import { GraphEvalDebuggerComponent } from '../graph-eval-debugger/graph-eval-debugger.component';
import { GraphDataPatchComponent } from '../graph-data-patch/graph-data-patch.component';
import { MultiAgentGraphExtractionComponent } from '../multi-agent-graph-extraction/multi-agent-graph-extraction.component';
import { GraphVisualizerComponent } from '../../components/graph-visualizer/graph-visualizer.component';
import { KnowledgeGraphBuilderComponent } from '../knowledge-graph-builder/knowledge-graph-builder.component';
import { GraphHierarchyComponent } from '../../components/graph-hierarchy/graph-hierarchy.component';
import { EventObservationDashboardComponent } from '../event-observation/event-observation-dashboard.component';
import { CausalAttributionPanelComponent } from '../event-observation/causal-attribution-panel.component';
import { GroundingConsolePanelComponent } from '../../components/grounding-console-panel/grounding-console-panel.component';
import { AuditTimelineComponent } from '../audit-timeline/audit-timeline.component';
import { GroundingMonitorComponent } from '../grounding-monitor/grounding-monitor.component';
import { GraphSimulatorComponent } from '../graph-simulator/graph-simulator.component';
import { FactsByTierPanelComponent } from '../facts-by-tier-panel/facts-by-tier-panel.component';
import { KbWeightsPanelComponent } from '../kb-weights-panel/kb-weights-panel.component';
import { OpinionBrowserComponent } from '../opinion-browser/opinion-browser.component';
import { CommunityPanelComponent } from '../../components/community-panel/community-panel.component';
import { FolRulesBrowserComponent } from '../fol-rules-browser/fol-rules-browser.component';
import { GraphOntologyPanelComponent } from '../../components/graph-ontology-panel/graph-ontology-panel.component';
import { ProcessOntologyComponent } from '../process-engine/process-ontology.component';
import { TaxonomyBrowserComponent } from '../taxonomy-browser/taxonomy-browser.component';
import { CategoryManagerComponent } from '../category-manager/category-manager.component';
import { ProbabilisticReasoningPanelComponent } from '../probabilistic-reasoning-panel/probabilistic-reasoning-panel.component';
import { TypeResolutionPanelComponent } from '../type-resolution-panel/type-resolution-panel.component';
import { GraphExtractionControlsComponent } from '../graph-extraction-controls/graph-extraction-controls.component';

/** Outer sections for the two-level navigation. */
export type GraphsSection = 'explore' | 'build' | 'reason' | 'audit' | 'ontology';

/** Every leaf tab, keyed by the value used in query-params (?tab=). */
export type GraphsTab =
  // explore
  'visualizer' | 'hierarchy' | 'overview' | 'communities' |
  // build
  'builder' | 'extract' | 'extractionControls' | 'patch' | 'io' | 'pipelines' | 'maintenance' |
  // reason
  'grounding' | 'liveReasoning' | 'mebnPsl' | 'simulator' | 'rules' | 'folRules' |
  'weights' | 'opinions' | 'factsByTier' | 'causalAttribution' | 'eventObservation' |
  // audit
  'provenance' | 'diff' | 'audit' | 'health' | 'eval' |
  // ontology (inner tabs rendered by mat-tab-group inside the panel)
  'ontology';

/** Map each section to its ordered set of leaf tabs. */
const SECTION_TABS: Record<GraphsSection, GraphsTab[]> = {
  explore:  ['visualizer', 'hierarchy', 'overview', 'communities'],
  build:    ['builder', 'extract', 'extractionControls', 'patch', 'io', 'pipelines', 'maintenance'],
  reason:   ['grounding', 'liveReasoning', 'mebnPsl', 'simulator', 'rules', 'folRules', 'weights', 'opinions', 'factsByTier', 'causalAttribution', 'eventObservation'],
  audit:    ['provenance', 'diff', 'audit', 'health', 'eval'],
  ontology: ['ontology'],
};

/** Infer which section a tab belongs to. */
function sectionOf(tab: GraphsTab): GraphsSection {
  for (const [section, tabs] of Object.entries(SECTION_TABS) as [GraphsSection, GraphsTab[]][]) {
    if ((tabs as string[]).includes(tab)) return section;
  }
  return 'explore';
}

/**
 * Unified "Graphs" workspace — a first-class home for knowledge graphs as assets.
 * Two-level navigation: 5 outer sections → leaf tabs inside each section.
 * Supports ?section= and ?tab= query params for deep-linking.
 */
@Component({
  selector: 'app-graphs-hub',
  standalone: true,
  imports: [
    CommonModule,
    FormsModule,
    MatIconModule,
    MatSnackBarModule,
    MatTabsModule,
    MatButtonModule,
    MatTooltipModule,
    GraphOverviewComponent,
    GraphMaintenanceHubComponent,
    GraphHealthPanelComponent,
    GraphRulesPanelComponent,
    GraphIoPanelComponent,
    GraphPipelinesPanelComponent,
    GraphProvenancePanelComponent,
    GraphDiffPanelComponent,
    GraphEvalDebuggerComponent,
    GraphDataPatchComponent,
    MultiAgentGraphExtractionComponent,
    GraphVisualizerComponent,
    KnowledgeGraphBuilderComponent,
    GraphHierarchyComponent,
    EventObservationDashboardComponent,
    CausalAttributionPanelComponent,
    GroundingConsolePanelComponent,
    AuditTimelineComponent,
    GroundingMonitorComponent,
    GraphSimulatorComponent,
    FactsByTierPanelComponent,
    KbWeightsPanelComponent,
    OpinionBrowserComponent,
    CommunityPanelComponent,
    FolRulesBrowserComponent,
    GraphOntologyPanelComponent,
    ProcessOntologyComponent,
    TaxonomyBrowserComponent,
    CategoryManagerComponent,
    ProbabilisticReasoningPanelComponent,
    TypeResolutionPanelComponent,
    GraphExtractionControlsComponent
  ],
  templateUrl: './graphs-hub.component.html',
  styleUrls: ['./graphs-hub.component.css']
})
export class GraphsHubComponent implements OnInit, OnDestroy, OnChanges {
  /** When set (e.g. from the Index Browser "View in Graph" action) jump to the visualizer. */
  @Input() focusNodeId: string | null = null;
  /** Optional initial section when mounted from a dedicated section route (e.g. /ontology, /reasoning). */
  @Input() initialSection: GraphsSection | null = null;
  /** When true, hide the duplicate outer "Graphs" heading and section tabs (shell nav already owns them). */
  @Input() hideOuterChrome = false;

  activeSection: GraphsSection = 'explore';
  activeTab: GraphsTab = 'visualizer';
  activeFactSheet: FactSheet | null = null;
  activeFactSheetId: number | null = null;
  factSheets: FactSheet[] = [];
  catalog: GraphCatalogSnapshot;
  showMcpGuide = false;

  /** Discovered portable .kgraph archives & currently active mounted .kgraph state. */
  kgraphArchives: KgraphArchiveItem[] = [];
  activeKgraph: ActiveKgraphState | null = null;
  activatingKgraph = false;
  selectedScopeKey = '';

  /** Node id handed to the Causal Attribution panel when "Use in Causal Attribution" is clicked. */
  attributionSeedNodeId: string | null = null;

  /** Ontology linear workflow tab state & cross-tab sync. */
  ontologyTabIndex = 0;
  ontologyRefreshToken = 0;
  builderFocusSchemaId: string | null = null;

  /**
   * D1 cold-start banner: true when a fact sheet is active but has no facts (nothing crawled yet).
   * Dismissed locally; reappears if the user switches to another empty sheet.
   */
  showColdStartBanner = false;
  coldStartBannerDismissed = false;

  readonly sections: GraphsSection[] = ['explore', 'build', 'reason', 'audit', 'ontology'];
  readonly sectionTabs = SECTION_TABS;

  private destroy$ = new Subject<void>();

  constructor(
    private factSheetService: FactSheetService,
    private graphCatalog: GraphCatalogService,
    private snackBar: MatSnackBar,
    private router: Router,
    private route: ActivatedRoute,
    @Optional() private kgraphActivation?: KgraphActivationService
  ) {
    this.catalog = this.graphCatalog.current;
  }

  ngOnInit(): void {
    this.factSheetService.sheets$
      .pipe(takeUntil(this.destroy$))
      .subscribe(sheets => {
        this.factSheets = sheets || [];
      });
    this.factSheetService.loadSheets().subscribe({ error: () => {} });

    if (this.kgraphActivation) {
      this.kgraphActivation.archives$
        .pipe(takeUntil(this.destroy$))
        .subscribe(list => {
          this.kgraphArchives = list || [];
        });
      this.kgraphActivation.activeKgraph$
        .pipe(takeUntil(this.destroy$))
        .subscribe(active => {
          this.activeKgraph = active;
          this.syncSelectedScopeKey();
        });
      this.kgraphActivation.activating$
        .pipe(takeUntil(this.destroy$))
        .subscribe(flag => {
          this.activatingKgraph = flag;
        });
      this.kgraphActivation.ensureLoaded();
    }

    this.graphCatalog.snapshot$
      .pipe(takeUntil(this.destroy$))
      .subscribe(snap => {
        this.catalog = snap;
        if (!this.coldStartBannerDismissed && this.activeFactSheet != null) {
          const emptySheet = (this.activeFactSheet.factCount ?? 0) === 0;
          const emptyGraph = snap.loaded && snap.totalNodes === 0 && snap.predicates.length === 0;
          this.showColdStartBanner = emptySheet && (!snap.loaded || emptyGraph);
        }
      });

    this.factSheetService.activeSheet$
      .pipe(takeUntil(this.destroy$))
      .subscribe(sheet => {
        this.activeFactSheet = sheet;
        this.activeFactSheetId = sheet ? sheet.id : null;
        this.coldStartBannerDismissed = false;
        this.showColdStartBanner = sheet != null && (sheet.factCount ?? 0) === 0;
        this.syncSelectedScopeKey();
        this.graphCatalog.load(this.activeFactSheetId);
      });

    // Read query params for deep-linking (?section=build&tab=extract&focusNode=<id>)
    this.route.queryParams
      .pipe(takeUntil(this.destroy$))
      .subscribe(params => {
        const sectionParam = params['section'] as GraphsSection | undefined;
        const tabParam = params['tab'] as GraphsTab | undefined;
        const focusNodeParam = params['focusNode'] as string | undefined;
        if (sectionParam && this.sections.includes(sectionParam)) {
          this.activeSection = sectionParam;
          // Default to first tab in section if none specified
          this.activeTab = (SECTION_TABS[sectionParam][0]) as GraphsTab;
        }
        if (tabParam && this.isValidTab(tabParam)) {
          this.activeSection = sectionOf(tabParam);
          this.activeTab = tabParam;
        }
        // ?focusNode= deep-link: jump to Explore → Visualizer and expose the node
        if (focusNodeParam) {
          this.focusNodeId = focusNodeParam;
          this.activeSection = 'explore';
          this.activeTab = 'visualizer';
        }
      });
  }

  private isValidTab(tab: string): tab is GraphsTab {
    return Object.values(SECTION_TABS).flat().includes(tab as GraphsTab);
  }

  dismissColdStartBanner(): void {
    this.showColdStartBanner = false;
    this.coldStartBannerDismissed = true;
  }

  ngOnChanges(changes: SimpleChanges): void {
    if (changes['initialSection'] && this.initialSection && this.sections.includes(this.initialSection)) {
      this.activeSection = this.initialSection;
      this.activeTab = SECTION_TABS[this.initialSection][0];
    }
    if (changes['focusNodeId'] && this.focusNodeId) {
      this.activeSection = 'explore';
      this.activeTab = 'visualizer';
    }
  }

  ngOnDestroy(): void {
    this.destroy$.next();
    this.destroy$.complete();
  }

  selectSection(section: GraphsSection): void {
    this.activeSection = section;
    this.activeTab = SECTION_TABS[section][0];
  }

  selectTab(tab: GraphsTab): void {
    this.activeSection = sectionOf(tab);
    this.activeTab = tab;
  }

  /** Legacy compat: called from other components that used selectSubTab. */
  selectSubTab(tab: GraphsTab): void {
    this.selectTab(tab);
  }

  tabsForSection(section: GraphsSection): GraphsTab[] {
    return SECTION_TABS[section];
  }

  sectionLabel(section: GraphsSection): string {
    return { explore: 'Explore', build: 'Build', reason: 'Reason', audit: 'Audit', ontology: 'Ontology' }[section];
  }

  sectionIcon(section: GraphsSection): string {
    return {
      explore:  'travel_explore',
      build:    'construction',
      reason:   'psychology',
      audit:    'history',
      ontology: 'schema'
    }[section];
  }

  tabLabel(tab: GraphsTab): string {
    const labels: Record<GraphsTab, string> = {
      visualizer: 'Visualizer', hierarchy: 'Hierarchy', overview: 'Overview', communities: 'Communities',
      builder: 'Builder', extract: 'Extraction', extractionControls: 'Extraction Controls', patch: 'Data Patch', io: 'Import / Export',
      pipelines: 'Channel Pipelines', maintenance: 'Maintenance',
      grounding: 'Grounding', liveReasoning: 'Live Reasoning', mebnPsl: 'Causal & Fuzzy Logic', simulator: 'Simulator',
      rules: 'Rules', folRules: 'FOL Rules', weights: 'Rule & Link Weights', opinions: 'Belief & Uncertainty',
      factsByTier: 'Confidence Tiers', causalAttribution: 'Causal Analysis', eventObservation: 'Event Observation',
      provenance: 'Provenance', diff: 'Diff', audit: 'Audit Timeline', health: 'Health', eval: 'Eval Debugger',
      ontology: 'Ontology'
    };
    return labels[tab] ?? tab;
  }

  tabIcon(tab: GraphsTab): string {
    const icons: Record<GraphsTab, string> = {
      visualizer: 'scatter_plot', hierarchy: 'lan', overview: 'account_tree', communities: 'bubble_chart',
      builder: 'construction', extract: 'auto_awesome', extractionControls: 'tune', patch: 'edit_note', io: 'import_export',
      pipelines: 'cable', maintenance: 'build',
      grounding: 'insights', liveReasoning: 'monitor', mebnPsl: 'functions', simulator: 'science',
      rules: 'rule', folRules: 'rule', weights: 'scale', opinions: 'psychology_alt',
      factsByTier: 'grade', causalAttribution: 'psychology', eventObservation: 'query_stats',
      provenance: 'history_edu', diff: 'difference', audit: 'history', health: 'monitor_heart', eval: 'bug_report',
      ontology: 'schema'
    };
    return icons[tab] ?? 'circle';
  }

  onEntitySelected(entity: GraphNode): void {
    console.log('Entity selected:', entity);
  }

  onNavigateToGraph(entity: GraphNode): void {
    this.activeSection = 'explore';
    this.activeTab = 'visualizer';
    this.snackBar.open(`Showing "${entity.title || entity.nodeId}" in graph`, 'Dismiss', { duration: 2000 });
  }

  /** Event Observation → "Use in Causal Attribution": seed the node and switch to that panel. */
  onAttributeNode(nodeId: string): void {
    if (!nodeId) return;
    this.attributionSeedNodeId = nodeId;
    this.activeSection = 'reason';
    this.activeTab = 'causalAttribution';
  }

  /**
   * Simulator "Open in Graphs Hub": the sandbox sheet is already activated by the simulator,
   * so showing it means jumping to the visualizer sub-tab.
   */
  onSimulatorNavigate(): void {
    this.activeSection = 'explore';
    this.activeTab = 'visualizer';
  }

  /** Navigate to Ask & QA (in Contextual Intelligence) or Chat (in full server). */
  openChat(): void {
    this.router.navigate([this.hideOuterChrome ? '/ask' : '/chat']);
  }

  openAsk(question?: string): void {
    this.router.navigate(['/ask'], question ? { queryParams: { q: question } } : undefined);
  }

  openKgraphWorkspace(): void {
    this.router.navigate(['/kgraph']);
  }

  openSimulator(): void {
    this.activeSection = 'reason';
    this.activeTab = 'simulator';
  }

  onOpenTypeBuilder(schemaId: string | null): void {
    this.builderFocusSchemaId = schemaId;
    this.ontologyTabIndex = 1;
  }

  onOntologySchemaChanged(): void {
    this.ontologyRefreshToken++;
  }

  private syncSelectedScopeKey(): void {
    if (this.activeKgraph?.active && this.activeKgraph.path
        && (this.activeFactSheetId == null || this.activeKgraph.factSheetId === this.activeFactSheetId)) {
      this.selectedScopeKey = `kgraph:${this.activeKgraph.path}`;
      return;
    }
    this.selectedScopeKey = this.activeFactSheetId != null ? `sheet:${this.activeFactSheetId}` : '';
  }

  onSwitchScope(scopeKey: string): void {
    if (!scopeKey || scopeKey === this.selectedScopeKey) return;
    if (scopeKey.startsWith('kgraph:')) {
      const path = scopeKey.slice('kgraph:'.length);
      this.activateKgraphArchive(path, false);
      return;
    }
    if (scopeKey.startsWith('sheet:')) {
      const id = Number(scopeKey.slice('sheet:'.length));
      if (!isNaN(id)) {
        this.onSwitchFactSheet(id);
      }
    }
  }

  activateKgraphArchive(path: string, reload = false): void {
    if (!this.kgraphActivation || !path) return;
    this.kgraphActivation.activate(path, { reload }).subscribe({
      next: res => {
        this.snackBar.open(
          `${res.imported ? 'Loaded' : 'Activated'} ${res.name} (${res.nodes} nodes, ${res.edges} edges) across all pages`,
          'OK',
          { duration: 3500 }
        );
      },
      error: err => {
        this.syncSelectedScopeKey();
        this.snackBar.open(
          `Could not activate .kgraph: ${err?.error?.error || err?.message || 'error'}`,
          'Dismiss',
          { duration: 5000 }
        );
      }
    });
  }

  reloadActiveKgraph(): void {
    if (this.activeKgraph?.path) {
      this.activateKgraphArchive(this.activeKgraph.path, true);
    }
  }

  onSwitchFactSheet(sheetId: number): void {
    const match = this.factSheets.find(s => s.id === sheetId);
    if (!match || match.id === this.activeFactSheetId) return;
    this.factSheetService.activateSheet(match.id).subscribe({
      next: () => {
        this.kgraphActivation?.syncWithFactSheet(match.id);
        this.graphCatalog.load(match.id, true);
      },
      error: () => {
        this.syncSelectedScopeKey();
        this.snackBar.open('Could not switch fact sheet.', 'Dismiss', { duration: 2500 });
      }
    });
  }

  refreshCatalog(): void {
    this.factSheetService.loadSheets().subscribe({ error: () => {} });
    this.graphCatalog.load(this.activeFactSheetId, true);
  }

  /** Send an unconfigured user to the fact-sheet workspace. */
  openFactSheetCreation(): void {
    this.router.navigate(['/fact-sheets']);
  }
}

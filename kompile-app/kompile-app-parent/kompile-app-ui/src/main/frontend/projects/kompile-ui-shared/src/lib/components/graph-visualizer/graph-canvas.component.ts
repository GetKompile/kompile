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

import {
  Component,
  ElementRef,
  EventEmitter,
  Input,
  OnChanges,
  OnDestroy,
  OnInit,
  Output,
  SimpleChanges,
  ViewChild,
  ChangeDetectionStrategy,
  ChangeDetectorRef,
  NgZone
} from '@angular/core';
import { CommonModule } from '@angular/common';
import { MatIconModule } from '@angular/material/icon';
import { MatTooltipModule } from '@angular/material/tooltip';
import { Subject, takeUntil } from 'rxjs';
import Sigma from 'sigma';
import Graph from 'graphology';
import { ThemeService } from '../../services/theme.service';
import {
  D3Node,
  D3Link,
  D3VisualizationData,
  NodeLevel,
  EdgeType,
  ForceConfig,
  DEFAULT_FORCE_CONFIG,
  NODE_COLORS,
  NODE_SIZES,
  EDGE_COLORS,
  EDGE_DASH_PATTERNS,
  getEdgeTypeColor,
  ReasoningLayerVisualOverlay
} from '../../models/graph-models';

// Community palette (same as original)
const COMMUNITY_PALETTE: string[] = [
  '#4285F4', '#EA4335', '#FBBC05', '#34A853', '#FF6D00',
  '#9C27B0', '#00BCD4', '#FF5722', '#607D8B', '#795548',
  '#E91E63', '#009688', '#FF9800', '#3F51B5', '#8BC34A',
  '#F44336', '#2196F3', '#4CAF50', '#FFC107', '#9E9E9E'
];

// Strength band border colors (same as original)
const STRENGTH_BORDER_COLORS: Record<string, string> = {
  ESTABLISHED:  '#4CAF50',
  HIGH:         '#8BC34A',
  PROBABLE:     '#FFC107',
  SPECULATIVE:  '#FF9800',
  SUPPRESSED:   '#F44336',
};

// MFrag accent colors (maps each unique MFrag to a color)
const MFRAG_ACCENT_COLORS: string[] = [
  '#667eea', '#22c55e', '#f59e0b', '#8b5cf6', '#ef4444',
  '#0ea5e9', '#ec4899'
];

@Component({
  selector: 'app-graph-canvas',
  standalone: true,
  imports: [CommonModule, MatIconModule, MatTooltipModule],
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    <div class="graph-canvas-container" #container>
      <!-- Empty-state overlay: shown after data loads but graph has 0 nodes -->
      <div *ngIf="showEmptyState" class="canvas-empty-state">
        <mat-icon class="empty-icon">device_hub</mat-icon>
        <p class="empty-message">No nodes yet — run a crawl or build the graph to populate it.</p>
      </div>
      <!-- Sigma.js WebGL container — Sigma injects its canvas elements here -->
      <div #sigmaContainer class="sigma-container"></div>
      <div class="zoom-controls">
        <button (click)="zoomIn()" title="Zoom In">+</button>
        <button (click)="zoomOut()" title="Zoom Out">-</button>
        <button (click)="resetZoom()" title="Reset View">Reset</button>
        <button (click)="fitToScreen()" title="Fit to Screen">Fit</button>
        <button (click)="toggleEdgeLabels()"
                [class.active]="showEdgeLabels"
                [title]="showEdgeLabels ? 'Hide Edge Labels' : 'Show Edge Labels'">
          Labels
        </button>
      </div>
      <div class="legend" *ngIf="showLegend">
        <div class="legend-title">Node Types</div>
        <div class="legend-item" *ngFor="let nodeType of visibleNodeTypes">
          <span class="legend-color" [style.background-color]="nodeColors[nodeType] || '#999999'"></span>
          <span class="legend-label">{{nodeType}}</span>
        </div>
        <div class="legend-item" *ngIf="hasStaleNodes" matTooltip="Nodes marked stale pending re-verification or refresh">
          <span class="legend-color" style="background:#94a3b8;border:1px dashed #64748b"></span>
          <span class="legend-label">Stale node</span>
        </div>
        <div class="legend-title">Edge Types</div>
        <div class="legend-item" *ngFor="let edgeType of visibleEdgeTypes">
          <span class="legend-line" [style.border-color]="getEdgeColor(edgeType)"
                [style.border-style]="getEdgeBorderStyle(edgeType)"></span>
          <span class="legend-label">{{formatEdgeType(edgeType)}}</span>
        </div>
        <div class="legend-item" matTooltip="OWL-RL inferred has-a transitive-closure edges">
          <span class="legend-line" style="border-color:#B388FF;border-style:solid;"></span>
          <span class="legend-label">Inferred (OWL)</span>
        </div>
        <div class="legend-item" *ngIf="hasAmbiguousEdges" matTooltip="Edges with AMBIGUOUS epistemic provenance">
          <span class="legend-line" style="border-color:#FFB300;border-style:dashed;"></span>
          <span class="legend-label">Ambiguous</span>
        </div>
        <div class="legend-item" *ngIf="hasDirectedEdges" matTooltip="Arrowheads indicate directed relationships; plain lines are bidirectional">
          <span class="legend-arrow-hint">&rarr;</span>
          <span class="legend-label">Directed edge</span>
        </div>
        <ng-container *ngIf="simTruthNodeMap">
          <div class="legend-title">Simulator truth</div>
          <div class="legend-item" matTooltip="Participates in a planted pattern the reasoner recovered">
            <span class="legend-color" style="background:#2e7d32"></span>
            <span class="legend-label">Recovered</span>
          </div>
          <div class="legend-item" matTooltip="Participates in a planted pattern the reasoner missed">
            <span class="legend-color" style="background:#f9a825"></span>
            <span class="legend-label">Missed</span>
          </div>
          <div class="legend-item" matTooltip="Participates in a hallucinated or forbidden inference">
            <span class="legend-color" style="background:#c62828"></span>
            <span class="legend-label">Hallucinated / violation</span>
          </div>
        </ng-container>
        <ng-container *ngIf="processEvidenceNodeIds.size || processEvidenceEdgeIds.size">
          <div class="legend-title">Process evidence</div>
          <div class="legend-item" *ngIf="processEvidenceNodeIds.size">
            <span class="legend-color" style="background:#00838f"></span>
            <span class="legend-label">Evidence node</span>
          </div>
          <div class="legend-item" *ngIf="processEvidenceEdgeIds.size">
            <span class="legend-line" style="border-color:#00acc1;border-style:solid;"></span>
            <span class="legend-label">Process relation</span>
          </div>
        </ng-container>
        <ng-container *ngIf="posteriorOverlay || priorOverlay || mebnMfragMap || findingNodeMap">
          <div class="legend-title">Bayesian</div>
          <div class="legend-item" *ngIf="priorOverlay">
            <span class="legend-ring"></span>
            <span class="legend-label">Prior (heat tint)</span>
          </div>
          <div class="legend-item" *ngIf="posteriorOverlay && !influenceOverlayActive">
            <span class="legend-heat-swatch"></span>
            <span class="legend-label">Posterior heat</span>
          </div>
          <!-- Heat gradient bar: low (blue) → mid (yellow) → high (red) -->
          <div class="legend-item legend-heat-bar-row" *ngIf="posteriorOverlay && !influenceOverlayActive">
            <span class="legend-heat-bar"></span>
            <div class="legend-heat-ticks">
              <span>0%</span><span>50%</span><span>100%</span>
            </div>
          </div>
          <div class="legend-item" *ngIf="posteriorOverlay && influenceOverlayActive">
            <span class="legend-influence-swatch"></span>
            <span class="legend-label">Influence score</span>
          </div>
          <!-- Evidence/Finding swatch -->
          <div class="legend-item" *ngIf="findingNodeMap">
            <span class="legend-color" style="background:#ff6b00"></span>
            <span class="legend-label">Evidence / Finding</span>
          </div>
          <!-- Per-fragment MFrag swatches (replaces the generic single swatch) -->
          <ng-container *ngIf="mebnMfragMap && uniqueMfrags.length > 0">
            <div class="legend-item" *ngFor="let frag of uniqueMfrags; let fi = index">
              <span class="legend-color"
                    [style.background-color]="mfragAccentColor(fi)"
                    style="border-radius:3px"></span>
              <span class="legend-label">{{ fragLabelCanvas(frag) }}</span>
            </div>
          </ng-container>
          <ng-container *ngIf="mebnMfragMap && uniqueMfrags.length === 0">
            <div class="legend-item">
              <span class="legend-mfrag-swatch"></span>
              <span class="legend-label">MFrag region</span>
            </div>
          </ng-container>
        </ng-container>
        <ng-container *ngIf="strengthOverlayEnabled">
          <div class="legend-title">Strength</div>
          <div class="legend-item">
            <span class="legend-color" style="background:#4CAF50"></span>
            <span class="legend-label">Established</span>
          </div>
          <div class="legend-item">
            <span class="legend-color" style="background:#8BC34A"></span>
            <span class="legend-label">High</span>
          </div>
          <div class="legend-item">
            <span class="legend-color" style="background:#FFC107"></span>
            <span class="legend-label">Probable</span>
          </div>
          <div class="legend-item">
            <span class="legend-color" style="background:#FF9800"></span>
            <span class="legend-label">Speculative</span>
          </div>
          <div class="legend-item">
            <span class="legend-color" style="background:#F44336"></span>
            <span class="legend-label">Suppressed</span>
          </div>
        </ng-container>
        <ng-container *ngIf="provenanceOverlayEnabled">
          <div class="legend-title">Provenance</div>
          <div class="legend-item">
            <span class="legend-circle-swatch"></span>
            <span class="legend-label">Observed (circle)</span>
          </div>
          <div class="legend-item">
            <span class="legend-diamond-swatch"></span>
            <span class="legend-label">Derived (diamond)</span>
          </div>
        </ng-container>
        <ng-container *ngIf="conformanceOverlayEnabled">
          <div class="legend-title">Conformance</div>
          <div class="legend-item">
            <span class="legend-color" style="background:#4CAF50"></span>
            <span class="legend-label">Conformant</span>
          </div>
          <div class="legend-item">
            <span class="legend-color" style="background:#F44336"></span>
            <span class="legend-label">Violation</span>
          </div>
          <div class="legend-item">
            <span class="legend-color" style="background:#9E9E9E"></span>
            <span class="legend-label">Untagged</span>
          </div>
        </ng-container>
        <ng-container *ngIf="communityOverlayEnabled && visibleCommunityIds.length > 0">
          <div class="legend-title">Communities</div>
          <div class="legend-item" *ngFor="let cid of visibleCommunityIds">
            <span class="legend-color" [style.background-color]="communityColor(cid)"></span>
            <span class="legend-label">Community {{cid}}</span>
          </div>
          <div class="legend-item" *ngIf="extraCommunityCount > 0">
            <span class="legend-label">+{{extraCommunityCount}} more</span>
          </div>
        </ng-container>
        <ng-container *ngIf="reasoningLayerOverlayEnabled">
          <div class="legend-title">Reasoning</div>
          <div class="legend-item">
            <span class="legend-color" style="background:#F44336"></span>
            <span class="legend-label">Ontology violation</span>
          </div>
          <div class="legend-item">
            <span class="legend-color" style="background:#7c3aed"></span>
            <span class="legend-label">Inferred relation</span>
          </div>
          <div class="legend-item">
            <span class="legend-color" style="background:#0ea5e9"></span>
            <span class="legend-label">PSL grounding</span>
          </div>
          <div class="legend-item">
            <span class="legend-heat-swatch"></span>
            <span class="legend-label">MEBN posterior</span>
          </div>
          <div class="legend-item">
            <span class="legend-color" style="background:#14b8a6"></span>
            <span class="legend-label">Neural score</span>
          </div>
          <div class="legend-item">
            <span class="legend-color" style="background:#f59e0b"></span>
            <span class="legend-label">Opinion confidence</span>
          </div>
          <div class="legend-item">
            <span class="legend-color" style="background:#ce93d8"></span>
            <span class="legend-label">Provenance</span>
          </div>
        </ng-container>
      </div>
    </div>
  `,
  styles: [`
    :host {
      display: block;
      width: 100%;
      height: 100%;
    }

    .graph-canvas-container {
      position: relative;
      width: 100%;
      height: 100%;
      background: var(--graph-bg, linear-gradient(135deg, #f8fafc 0%, #f1f5f9 100%));
      overflow: hidden;
    }

    /* Sigma.js WebGL canvas container — fills the full graph area */
    .sigma-container {
      position: absolute;
      inset: 0;
      width: 100%;
      height: 100%;
    }

    /* Empty-state overlay shown when graph loaded but has 0 nodes */
    .canvas-empty-state {
      position: absolute;
      inset: 0;
      display: flex;
      flex-direction: column;
      align-items: center;
      justify-content: center;
      gap: 12px;
      pointer-events: none;
      z-index: 10;
    }

    .empty-icon {
      font-size: 48px;
      width: 48px;
      height: 48px;
      color: var(--text-tertiary, #c0c7d0);
    }

    .empty-message {
      margin: 0;
      font-size: 14px;
      color: var(--text-tertiary, #9aa5b4);
      text-align: center;
      max-width: 320px;
      line-height: 1.5;
    }

    .zoom-controls {
      position: absolute;
      top: 16px;
      right: 16px;
      display: flex;
      flex-direction: column;
      gap: 6px;
      z-index: 20;
    }

    .zoom-controls button {
      min-width: 36px;
      height: 36px;
      padding: 0 12px;
      border: 1px solid var(--border-color, #e3e8ee);
      background: var(--bg-surface, #ffffff);
      color: var(--text-primary, #1a1f36);
      font-size: 13px;
      font-weight: 500;
      cursor: pointer;
      border-radius: 8px;
      transition: all 0.2s ease;
      box-shadow: 0 1px 3px rgba(0, 0, 0, 0.1);
      white-space: nowrap;
    }

    .zoom-controls button:hover {
      background: var(--bg-body, #f1f5f9);
      border-color: #667eea;
      color: #667eea;
      transform: translateY(-1px);
      box-shadow: 0 2px 6px rgba(102, 126, 234, 0.15);
    }

    .zoom-controls button:active {
      transform: translateY(0);
    }

    .zoom-controls button.active {
      background: #667eea;
      border-color: #667eea;
      color: #ffffff;
    }

    .legend {
      position: absolute;
      bottom: 16px;
      left: 16px;
      background: var(--bg-surface, #ffffff);
      border: 1px solid var(--border-color, #e3e8ee);
      border-radius: 12px;
      padding: 14px 16px;
      color: var(--text-primary, #1a1f36);
      font-size: 12px;
      box-shadow: 0 4px 12px rgba(0, 0, 0, 0.08);
      min-width: 160px;
      max-width: 220px;
      max-height: calc(100% - 90px);
      overflow-y: auto;
      z-index: 20;
    }

    .legend-arrow-hint {
      width: 24px;
      min-width: 24px;
      text-align: center;
      font-weight: 700;
      color: var(--text-secondary, #697386);
      line-height: 1;
    }

    .legend-title {
      font-weight: 600;
      margin-bottom: 8px;
      margin-top: 12px;
      color: var(--text-secondary, #697386);
      font-size: 10px;
      text-transform: uppercase;
      letter-spacing: 0.5px;
    }

    .legend-title:first-child {
      margin-top: 0;
    }

    .legend-item {
      display: flex;
      align-items: center;
      gap: 10px;
      margin-bottom: 6px;
    }

    .legend-color {
      width: 14px;
      height: 14px;
      min-width: 14px;
      border-radius: 50%;
      box-shadow: 0 1px 2px rgba(0, 0, 0, 0.1);
    }

    .legend-line {
      width: 24px;
      min-width: 24px;
      height: 0;
      border-width: 2px;
    }

    .legend-label {
      text-transform: capitalize;
      color: var(--text-primary, #1a1f36);
      font-size: 11px;
      white-space: nowrap;
      overflow: visible;
    }

    .legend-ring {
      width: 14px;
      height: 14px;
      border-radius: 50%;
      border: 2px dashed var(--text-tertiary, #8792a2);
      background: transparent;
    }

    .legend-heat-swatch {
      width: 14px;
      height: 14px;
      border-radius: 50%;
      background: radial-gradient(circle, #ef5350 0%, #66bb6a 100%);
    }

    .legend-influence-swatch {
      width: 14px;
      height: 14px;
      border-radius: 50%;
      background: radial-gradient(circle, #ce93d8 0%, #7e57c2 100%);
    }

    .legend-mfrag-swatch {
      width: 14px;
      height: 14px;
      border-radius: 3px;
      background: rgba(144, 202, 249, 0.1);
      border: 1.5px dashed rgba(144, 202, 249, 0.3);
    }

    /* Posterior heat gradient bar (feature 4) */
    .legend-heat-bar-row {
      flex-direction: column;
      align-items: stretch;
      gap: 2px;
      margin-bottom: 4px;
    }

    .legend-heat-bar {
      display: block;
      width: 100%;
      height: 8px;
      border-radius: 4px;
      background: linear-gradient(to right, #3b82f6 0%, #f59e0b 50%, #ef4444 100%);
    }

    .legend-heat-ticks {
      display: flex;
      justify-content: space-between;
      font-size: 9px;
      color: var(--text-secondary, #697386);
      margin-top: 1px;
    }

    .legend-circle-swatch {
      width: 14px;
      height: 14px;
      border-radius: 50%;
      background: transparent;
      border: 2px solid #888;
    }

    .legend-diamond-swatch {
      width: 12px;
      height: 12px;
      background: transparent;
      border: 2px dashed #ce93d8;
      transform: rotate(45deg);
    }

    /* Dark-theme background override for the graph canvas */
    :host-context(body.dark-theme) .graph-canvas-container {
      background: linear-gradient(135deg, #12161e 0%, #0f1318 100%);
    }
  `]
})
export class GraphCanvasComponent implements OnInit, OnChanges, OnDestroy {
  @ViewChild('container', { static: true }) containerRef!: ElementRef<HTMLDivElement>;
  @ViewChild('sigmaContainer', { static: true }) sigmaContainerRef!: ElementRef<HTMLDivElement>;

  @Input() data: D3VisualizationData | null = null;
  /** ForceConfig is accepted for API compatibility; Sigma handles its own layout. */
  @Input() forceConfig: ForceConfig = DEFAULT_FORCE_CONFIG;
  @Input() showLegend: boolean = true;
  @Input() linkMode: boolean = false;
  @Input() posteriorOverlay: Record<string, number> | null = null;
  @Input() priorOverlay: Record<string, number> | null = null;
  @Input() mebnMfragMap: Record<string, string> | null = null;
  @Input() findingNodeMap: Record<string, boolean> | null = null;
  @Input() influenceOverlayActive: boolean = false;
  /**
   * Graph-simulator ground-truth compare: nodeId → 'recovered' | 'missed' | 'hallucinated' |
   * 'violation'. When set, participating nodes are tinted by recovery status (same additive
   * pattern as posteriorOverlay). Null = overlay off.
   */
  @Input() simTruthNodeMap: Record<string, string> | null = null;

  // Phase-2 KB overlays
  @Input() strengthOverlayEnabled: boolean = false;
  @Input() strengthBandMap: Map<string, string> = new Map();
  @Input() provenanceOverlayEnabled: boolean = false;
  @Input() communityOverlayEnabled: boolean = false;
  @Input() communityMap: Map<string, number> = new Map();

  // Conformance overlay
  @Input() conformanceOverlayEnabled: boolean = false;
  @Input() conformanceMap: Map<string, boolean | null> = new Map();
  @Input() reasoningLayerOverlayEnabled: boolean = false;
  @Input() reasoningNodeLayerMap: Map<string, ReasoningLayerVisualOverlay> = new Map();
  @Input() reasoningEdgeLayerMap: Map<string, ReasoningLayerVisualOverlay> = new Map();
  @Input() processEvidenceNodeIds: ReadonlySet<string> = new Set<string>();
  @Input() processEvidenceEdgeIds: ReadonlySet<string> = new Set<string>();
  /**
   * Node to select and centre once it is drawn, such as a deep link's focus. The request waits
   * until a data change brings the node in; {@link focused} reports it applied.
   */
  @Input() focusNodeId: string | null = null;
  /** When true, Sigma renders edge labels (semantic relationType / label / type). */
  @Input() showEdgeLabels: boolean = false;

  @Output() nodeSelected = new EventEmitter<D3Node | null>();
  @Output() edgeSelected = new EventEmitter<D3Link | null>();
  @Output() nodeDoubleClicked = new EventEmitter<D3Node>();
  @Output() edgeCreated = new EventEmitter<{ source: string; target: string }>();
  @Output() nodeContextMenu = new EventEmitter<{ node: D3Node; event: MouseEvent }>();
  @Output() linkSourceChanged = new EventEmitter<D3Node | null>();
  /** The {@link focusNodeId} node, once it has been selected and centred. */
  @Output() focused = new EventEmitter<D3Node>();

  nodeColors = NODE_COLORS;
  edgeColors = EDGE_COLORS;
  nodeTypes: NodeLevel[] = ['SOURCE', 'DOCUMENT', 'SNIPPET', 'ENTITY', 'CUSTOM', 'TABLE', 'ATTACHMENT', 'IDENTIFIER', 'ALIAS'];
  edgeTypes: EdgeType[] = [
    'HIERARCHICAL', 'EMBEDDING_SIMILARITY', 'SHARED_ENTITY', 'USER_DEFINED',
    'CITATION', 'TEMPORAL', 'CROSS_SOURCE', 'RESOLVES_TO', 'ALIAS_OF', 'HAS_OWNER', 'OWNED_BY'
  ];
  /** Dynamic legend lists reflecting the types actually present in the current graph. */
  visibleNodeTypes: NodeLevel[] = [...this.nodeTypes];
  visibleEdgeTypes: EdgeType[] = [...this.edgeTypes];
  visibleCommunityIds: number[] = [];
  extraCommunityCount = 0;
  hasStaleNodes = false;
  hasAmbiguousEdges = false;
  hasDirectedEdges = false;

  /** True after data has been received but the node list resolved to 0 entries. */
  showEmptyState = false;

  // Sigma/graphology state
  private sigmaInstance: Sigma | null = null;
  private graph: Graph | null = null;

  /** Fast lookup: node key → original D3Node. */
  private nodeMap = new Map<string, D3Node>();
  /** Fast lookup: edge key → original D3Link (includes LOD-expanded edges). */
  private edgeMap = new Map<string, D3Link>();

  private selectedNodeKey: string | null = null;
  private selectedEdgeKey: string | null = null;
  private linkSourceKey: string | null = null;
  private hoveredNodeKey: string | null = null;
  private hoveredNeighbors = new Set<string>();
  /** A focus request whose node is not drawn yet. */
  private pendingFocusKey: string | null = null;
  private isDarkTheme = false;

  // Drag interaction state
  private isDragging = false;
  private dragNode: string | null = null;

  // Unique MFrag name list + O(1) index — built when mebnMfragMap changes
  uniqueMfrags: string[] = [];
  private mfragIndexMap = new Map<string, number>();

  private destroy$ = new Subject<void>();

  constructor(
    private cdr: ChangeDetectorRef,
    private ngZone: NgZone,
    private themeService: ThemeService
  ) {}

  private runOutsideZone<T>(fn: () => T): T {
    return typeof this.ngZone?.runOutsideAngular === 'function'
      ? this.ngZone.runOutsideAngular(fn)
      : fn();
  }

  private refreshCanvas(skipIndexation = false): void {
    if (!this.sigmaInstance) return;
    this.runOutsideZone(() => {
      if (skipIndexation) {
        (this.sigmaInstance as any).refresh({ skipIndexation: true });
      } else {
        this.sigmaInstance!.refresh();
      }
    });
  }

  ngOnInit(): void {
    this.isDarkTheme = !!this.themeService?.isDark;
    this.initializeSigma();
    if (this.data) {
      this.updateGraph();
    }
    this.applyPendingFocus();
    // Sync Sigma label colors when the theme toggles (no full node/edge graphology mutation needed)
    this.themeService.theme$
      .pipe(takeUntil(this.destroy$))
      .subscribe((theme) => {
        const nextDark = theme === 'dark' || (theme == null && !!this.themeService?.isDark);
        if (nextDark !== this.isDarkTheme) {
          this.isDarkTheme = nextDark;
          this.applyRenderSettings(true);
        }
      });
  }

  ngOnChanges(changes: SimpleChanges): void {
    if (changes['focusNodeId']) {
      this.pendingFocusKey = this.focusNodeId;
    }
    let updatedGraph = false;
    if (changes['data'] && this.data && this.sigmaInstance) {
      this.updateGraph();
      updatedGraph = true;
    }
    if (changes['showEdgeLabels'] && this.sigmaInstance) {
      this.applyRenderSettings(!updatedGraph);
    }
    // Overlay changes: recompute colors + refresh ONLY when updateGraph didn't already run
    const overlayKeys = [
      'posteriorOverlay', 'priorOverlay', 'mebnMfragMap',
      'findingNodeMap', 'simTruthNodeMap',
      'strengthOverlayEnabled', 'strengthBandMap',
      'provenanceOverlayEnabled',
      'communityOverlayEnabled', 'communityMap',
      'conformanceOverlayEnabled', 'conformanceMap',
      'reasoningLayerOverlayEnabled', 'reasoningNodeLayerMap', 'reasoningEdgeLayerMap',
      'processEvidenceNodeIds', 'processEvidenceEdgeIds',
      'influenceOverlayActive',
    ];
    if (overlayKeys.some(k => !!changes[k]) && this.sigmaInstance) {
      if (changes['mebnMfragMap']) {
        this.rebuildMfragIndex();
      }
      if (changes['communityMap'] || changes['communityOverlayEnabled']) {
        this.rebuildCommunityLegend();
      }
      if (!updatedGraph) {
        this.refreshNodeColors();
      }
    }
    this.applyPendingFocus();
  }

  ngOnDestroy(): void {
    this.destroy$.next();
    this.destroy$.complete();
    if (this.sigmaInstance) {
      this.runOutsideZone(() => this.sigmaInstance?.kill());
      this.sigmaInstance = null;
    }
    this.graph = null;
    this.nodeMap.clear();
    this.edgeMap.clear();
    this.hoveredNeighbors.clear();
  }

  // ── Initialization ────────────────────────────────────────────────────────────

  private initializeSigma(): void {
    this.graph = new Graph({ multi: true, allowSelfLoops: false });

    // Run Sigma creation and DOM/WebGL event wiring outside NgZone so mousemoves,
    // pan/zoom wheel events, and requestAnimationFrame loops never trigger Angular CD.
    this.runOutsideZone(() => {
      this.sigmaInstance = this.createRenderer(this.graph!, this.sigmaContainerRef.nativeElement);
      this.applyRenderSettings(false);

      // ── Node click — selection / link-mode ────────────────────────────────────
      this.sigmaInstance.on('clickNode', ({ node }) => {
        this.ngZone.run(() => this.handleNodeClick(node));
      });

      // ── Edge click — inspect edge properties & reasoning ──────────────────────
      this.sigmaInstance.on('clickEdge', ({ edge }) => {
        this.ngZone.run(() => this.handleEdgeClick(edge));
      });

      // ── Node double-click ─────────────────────────────────────────────────────
      this.sigmaInstance.on('doubleClickNode', ({ node, event }) => {
        event.preventSigmaDefault();
        this.ngZone.run(() => {
          const d3Node = this.nodeMap.get(node);
          if (d3Node) this.nodeDoubleClicked.emit(d3Node);
        });
      });

      // ── Right-click context menu ───────────────────────────────────────────────
      this.sigmaInstance.on('rightClickNode', ({ node, event }) => {
        event.preventSigmaDefault();
        this.ngZone.run(() => {
          const d3Node = this.nodeMap.get(node);
          if (d3Node) {
            this.nodeContextMenu.emit({ node: d3Node, event: event.original as MouseEvent });
          }
        });
      });

      // ── Hover neighborhood focus (pure outside-NgZone WebGL reducer refresh) ──
      this.sigmaInstance.on('enterNode', ({ node }) => {
        if (this.isDragging || !this.graph) return;
        this.hoveredNodeKey = node;
        this.hoveredNeighbors.clear();
        this.hoveredNeighbors.add(node);
        if (this.graph.hasNode(node)) {
          this.graph.forEachNeighbor(node, (nb) => this.hoveredNeighbors.add(nb));
        }
        this.refreshCanvas(true);
      });

      this.sigmaInstance.on('leaveNode', () => {
        if (this.hoveredNodeKey === null) return;
        this.hoveredNodeKey = null;
        this.hoveredNeighbors.clear();
        this.refreshCanvas(true);
      });

      // ── Background click — deselect ────────────────────────────────────────────
      this.sigmaInstance.on('clickStage', () => {
        this.ngZone.run(() => {
          const prevNode = this.selectedNodeKey;
          const prevEdge = this.selectedEdgeKey;
          this.selectedNodeKey = null;
          this.selectedEdgeKey = null;
          if (prevNode !== null) this.nodeSelected.emit(null);
          if (prevEdge !== null) this.edgeSelected.emit(null);
          if (prevNode !== null || prevEdge !== null) {
            this.updateHighlightKeys([prevNode]);
          }
          this.cdr.markForCheck();
        });
      });

      // ── Node dragging ─────────────────────────────────────────────────────────
      this.setupDragging();
    });
  }

  /** Builds the renderer that draws the graph. Sigma draws with WebGL, so a test supplies its own. */
  protected createRenderer(graph: Graph, container: HTMLElement): Sigma {
    return new Sigma(graph, container, {
      renderEdgeLabels: this.showEdgeLabels,
      enableEdgeEvents: true,
      labelFont: 'system-ui, -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif',
      labelSize: 11,
      labelWeight: '500',
      labelColor: { color: this.isDarkTheme ? '#e2e8f0' : '#1a1f36' },
      edgeLabelFont: 'system-ui, -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif',
      edgeLabelSize: 10,
      edgeLabelWeight: '500',
      edgeLabelColor: { color: this.isDarkTheme ? '#cbd5e1' : '#475569' },
      defaultEdgeType: 'line',
      zIndex: true,
      minCameraRatio: 0.05,
      maxCameraRatio: 20,
      nodeReducer: (node, attrs) => this.reduceNode(node, attrs),
      edgeReducer: (edge, attrs) => this.reduceEdge(edge, attrs),
    });
  }

  /**
   * Zero-mutation Sigma node reducer for hover neighborhood focus and selected-edge endpoints.
   */
  private reduceNode(node: string, attrs: Record<string, any>): Record<string, any> {
    if (this.hoveredNodeKey && !this.isDragging) {
      if (node === this.hoveredNodeKey) {
        return { ...attrs, highlighted: true, forceLabel: true, zIndex: 2 };
      }
      if (this.hoveredNeighbors.has(node)) {
        return { ...attrs, zIndex: 1 };
      }
      return {
        ...attrs,
        color: this.isDarkTheme ? '#283142' : '#dce2ea',
        label: '',
        zIndex: 0
      };
    }
    if (this.selectedEdgeKey && this.graph?.hasEdge(this.selectedEdgeKey)) {
      const [src, tgt] = this.graph.extremities(this.selectedEdgeKey);
      if (node === src || node === tgt) {
        return { ...attrs, highlighted: true, forceLabel: true, zIndex: 2 };
      }
    }
    return attrs;
  }

  /**
   * Zero-mutation Sigma edge reducer for hover neighborhood focus and selected-edge highlighting.
   */
  private reduceEdge(edge: string, attrs: Record<string, any>): Record<string, any> {
    if (this.selectedEdgeKey && edge === this.selectedEdgeKey) {
      return {
        ...attrs,
        color: '#f59e0b',
        size: Math.max((attrs['size'] as number) || 1.5, 3.6),
        forceLabel: true,
        zIndex: 2
      };
    }
    if (this.hoveredNodeKey && !this.isDragging && this.graph?.hasEdge(edge)) {
      const [src, tgt] = this.graph.extremities(edge);
      if (src === this.hoveredNodeKey || tgt === this.hoveredNodeKey) {
        return { ...attrs, size: Math.max((attrs['size'] as number) || 1.5, 2.4), zIndex: 2 };
      }
      return { ...attrs, hidden: this.graph.size > 400, color: this.isDarkTheme ? '#1e2633' : '#e2e8f0', zIndex: 0 };
    }
    return attrs;
  }

  /**
   * Sync theme label colors, edge-label visibility, and adaptive large-graph performance knobs.
   */
  private applyRenderSettings(triggerRefresh: boolean): void {
    const sigma = this.sigmaInstance as any;
    if (!sigma || typeof sigma.setSetting !== 'function') return;
    const nodeCount = this.graph?.order ?? 0;
    const edgeCount = this.graph?.size ?? 0;

    this.runOutsideZone(() => {
      sigma.setSetting('labelColor', { color: this.isDarkTheme ? '#e2e8f0' : '#1a1f36' });
      sigma.setSetting('edgeLabelColor', { color: this.isDarkTheme ? '#cbd5e1' : '#475569' });
      sigma.setSetting('renderEdgeLabels', this.showEdgeLabels);
      sigma.setSetting('hideEdgesOnMove', edgeCount > 2000);
      sigma.setSetting('hideLabelsOnMove', nodeCount > 500);
      sigma.setSetting('labelRenderedSizeThreshold', nodeCount > 1000 ? 10 : 6);
      if (triggerRefresh) {
        sigma.refresh({ skipIndexation: true });
      }
    });
  }

  private setupDragging(): void {
    if (!this.sigmaInstance) return;
    const sigma = this.sigmaInstance;

    sigma.on('downNode', ({ node }) => {
      this.isDragging = true;
      this.dragNode = node;
      sigma.getCamera().disable();
    });

    sigma.getMouseCaptor().on('mousemovebody', (event: any) => {
      if (!this.isDragging || !this.dragNode || !this.graph) return;
      const pos = sigma.viewportToGraph({ x: event.x, y: event.y });
      if (this.graph.hasNode(this.dragNode)) {
        // Atomic single graphology update (1 event instead of 2)
        this.graph.mergeNodeAttributes(this.dragNode, { x: pos.x, y: pos.y });
      }
      event.preventSigmaDefault?.();
    });

    sigma.getMouseCaptor().on('mouseup', () => {
      if (this.isDragging) {
        this.isDragging = false;
        this.dragNode = null;
        sigma.getCamera().enable();
      }
    });
  }

  // ── Graph data update ─────────────────────────────────────────────────────────

  /**
   * Diff-based graph update: adds/removes/updates only the nodes and edges that
   * actually changed relative to the current graphology state. Existing node
   * positions (including user drags) are never touched — only visual attributes
   * (color, label, size) are updated. Layout is computed only for genuinely new
   * nodes. One sigma.refresh() fires at the end.
   *
   * This replaces the old clear()-and-rebuild approach, which destroyed and
   * recreated every graphology object on every 5s auto-refresh tick even when
   * the graph content was stable.
   */
  private updateGraph(): void {
    if (!this.data || !this.graph || !this.sigmaInstance) return;

    // Rebuild internal index of unique MFrag names & community legend
    this.rebuildMfragIndex();
    this.rebuildCommunityLegend();

    const nodes = this.data.nodes;
    const links = this.data.links;
    this.showEmptyState = nodes.length === 0;
    this.rebuildDataLegend(nodes, links);
    this.cdr.markForCheck();

    let mutated = false;

    // ── 1. Compute which node ids are incoming ────────────────────────────────
    const incomingNodeIds = new Set(nodes.map(n => n.id));

    // ── 2. Drop nodes absent from the new data (graphology also drops their edges) ──
    const toDropNodes: string[] = [];
    this.graph.forEachNode((id) => {
      if (!incomingNodeIds.has(id)) toDropNodes.push(id);
    });
    for (const id of toDropNodes) {
      this.graph.dropNode(id);
      this.nodeMap.delete(id);
      if (this.selectedNodeKey === id) this.selectedNodeKey = null;
      if (this.linkSourceKey === id) this.linkSourceKey = null;
      if (this.hoveredNodeKey === id) {
        this.hoveredNodeKey = null;
        this.hoveredNeighbors.clear();
      }
      mutated = true;
    }

    if (nodes.length === 0) {
      this.edgeMap.clear();
      this.selectedEdgeKey = null;
      if (mutated) {
        this.applyRenderSettings(false);
        this.refreshCanvas(false);
      }
      return;
    }

    // ── 3. Identify genuinely new nodes; compute positions only for them ──────
    const newNodes = nodes.filter(n => !this.graph!.hasNode(n.id));
    const newPositions = newNodes.length > 0 ? this.computeCircularLayout(newNodes) : null;

    // ── 4. Add new nodes / dirty-check existing node attributes ───────────────
    for (const node of nodes) {
      const anyNode = node as any;
      const isSelected = node.id === this.selectedNodeKey;
      const isLinkSource = node.id === this.linkSourceKey;
      const color = isLinkSource ? '#fbbf24' : this.resolveNodeColor(node);
      const highlighted = isSelected || isLinkSource;
      const label = this.truncateLabel(anyNode.label || anyNode.title || node.id, 24);
      const size = this.resolveNodeSize(node);

      if (this.graph.hasNode(node.id)) {
        // Existing node: update visual attributes ONLY when changed — NEVER touch x/y so
        // user-dragged positions are preserved and unchanged ticks emit zero graphology events.
        const attrs = this.graph.getNodeAttributes(node.id);
        if (attrs['color'] !== color || attrs['label'] !== label || attrs['size'] !== size || !!attrs['highlighted'] !== highlighted) {
          this.graph.mergeNodeAttributes(node.id, { color, label, size, highlighted });
          mutated = true;
        }
      } else {
        // New node: assign a layout position.
        const pos = newPositions!.get(node.id)!;
        this.graph.addNode(node.id, {
          x: anyNode.x !== undefined ? anyNode.x : pos.x,
          y: anyNode.y !== undefined ? anyNode.y : pos.y,
          size,
          color,
          label,
          highlighted,
        });
        mutated = true;
      }
      this.nodeMap.set(node.id, node);
    }

    // ── 5. Diff edges: build the expected key set, add missing, drop stale ────
    const incomingEdgeKeys = new Set<string>();
    for (const link of links) {
      const srcKey = typeof link.source === 'string' ? link.source : (link.source as any).id;
      const tgtKey = typeof link.target === 'string' ? link.target : (link.target as any).id;
      if (!this.graph.hasNode(srcKey) || !this.graph.hasNode(tgtKey)) continue;
      const edgeKey = link.id || `${srcKey}→${tgtKey}:${link.type}`;
      incomingEdgeKeys.add(edgeKey);
      this.edgeMap.set(edgeKey, link);
      const visual = this.resolveEdgeVisual(link);
      const edgeType = this.resolveSigmaEdgeType(link);
      const edgeLabel = this.resolveEdgeLabel(link);
      if (!this.graph.hasEdge(edgeKey)) {
        try {
          this.graph.addEdgeWithKey(edgeKey, srcKey, tgtKey, {
            color: visual.color,
            size: visual.size,
            type: edgeType,
            label: edgeLabel,
          });
          mutated = true;
        } catch {
          // Duplicate edge key (edge exists under a different key) — skip
        }
      } else {
        const eAttrs = this.graph.getEdgeAttributes(edgeKey);
        if (eAttrs['color'] !== visual.color || eAttrs['size'] !== visual.size || eAttrs['type'] !== edgeType || eAttrs['label'] !== edgeLabel) {
          this.graph.mergeEdgeAttributes(edgeKey, {
            color: visual.color,
            size: visual.size,
            type: edgeType,
            label: edgeLabel,
          });
          mutated = true;
        }
      }
    }

    // Drop edges that are no longer in the incoming data. Collect first to avoid
    // mutating the graph while iterating over it.
    const toDropEdges: string[] = [];
    this.graph.forEachEdge((edgeKey) => {
      if (!incomingEdgeKeys.has(edgeKey)) toDropEdges.push(edgeKey);
    });
    for (const edgeKey of toDropEdges) {
      try { this.graph.dropEdge(edgeKey); } catch { /* already gone */ }
      this.edgeMap.delete(edgeKey);
      if (this.selectedEdgeKey === edgeKey) this.selectedEdgeKey = null;
      mutated = true;
    }

    if (mutated) {
      this.applyRenderSettings(false);
      this.refreshCanvas(false);
    }
  }

  /**
   * Merge the given visualization data into the existing Sigma graph (LOD expand).
   *
   * Only nodes/edges absent from the graph are added — existing positions and
   * dragged placements are preserved. New nodes are placed radially around the
   * first incoming node that is already in the graph (the "anchor"), using the
   * same FNV-1a jitter as computeCircularLayout so positions are stable across
   * subsequent calls for the same nodeId. Calls sigma.refresh() once at the end.
   *
   * Called by GraphVisualizerComponent on double-click expand.
   */
  addNodesToGraph(data: D3VisualizationData): void {
    if (!data || !this.graph || !this.sigmaInstance) return;

    // Locate anchor: the first incoming node already present in the graph.
    // This is the node the user double-clicked, which anchors the radial layout.
    let anchorX = 0;
    let anchorY = 0;
    let foundAnchor = false;
    for (const node of data.nodes) {
      if (this.graph.hasNode(node.id)) {
        anchorX = this.graph.getNodeAttribute(node.id, 'x') as number;
        anchorY = this.graph.getNodeAttribute(node.id, 'y') as number;
        foundAnchor = true;
        break;
      }
    }
    if (!foundAnchor && this.graph.order > 0) {
      // Fall back to centroid of the whole graph
      let sumX = 0, sumY = 0, count = 0;
      this.graph.forEachNode((_, attrs) => {
        const a = attrs as any;
        sumX += (a.x as number) || 0;
        sumY += (a.y as number) || 0;
        count++;
      });
      if (count > 0) {
        anchorX = sumX / count;
        anchorY = sumY / count;
      }
    }

    // Identify genuinely new nodes and compute their radial positions
    const newNodes = data.nodes.filter(n => !this.graph!.hasNode(n.id));
    const n = newNodes.length;
    const radius = Math.max(100, Math.sqrt(n + 1) * 50);
    const jitterScale = radius * 0.08;
    let mutated = false;

    newNodes.forEach((node, i) => {
      const angle = (2 * Math.PI * i) / Math.max(1, n);
      const x = anchorX + Math.cos(angle) * radius + (this.hashToUnit(node.id, 1) - 0.5) * jitterScale;
      const y = anchorY + Math.sin(angle) * radius + (this.hashToUnit(node.id, 2) - 0.5) * jitterScale;
      const anyNode = node as any;
      this.graph!.addNode(node.id, {
        x,
        y,
        size: this.resolveNodeSize(node),
        color: this.resolveNodeColor(node),
        label: this.truncateLabel(anyNode.label || anyNode.title || node.id, 24),
        highlighted: node.id === this.selectedNodeKey || node.id === this.linkSourceKey,
      });
      this.nodeMap.set(node.id, node);
      mutated = true;
    });

    // Refresh nodeMap for existing nodes too when expansion brings richer metadata
    for (const node of data.nodes) {
      this.nodeMap.set(node.id, node);
    }

    // Add only missing edges (same key scheme as updateGraph)
    for (const link of data.links) {
      const srcKey = typeof link.source === 'string' ? link.source : (link.source as any).id;
      const tgtKey = typeof link.target === 'string' ? link.target : (link.target as any).id;
      if (!this.graph.hasNode(srcKey) || !this.graph.hasNode(tgtKey)) continue;
      const edgeKey = link.id || `${srcKey}→${tgtKey}:${link.type}`;
      this.edgeMap.set(edgeKey, link);
      const visual = this.resolveEdgeVisual(link);
      const edgeType = this.resolveSigmaEdgeType(link);
      const edgeLabel = this.resolveEdgeLabel(link);
      if (this.graph.hasEdge(edgeKey)) {
        const eAttrs = this.graph.getEdgeAttributes(edgeKey);
        if (eAttrs['color'] !== visual.color || eAttrs['size'] !== visual.size || eAttrs['type'] !== edgeType || eAttrs['label'] !== edgeLabel) {
          this.graph.mergeEdgeAttributes(edgeKey, {
            color: visual.color,
            size: visual.size,
            type: edgeType,
            label: edgeLabel,
          });
          mutated = true;
        }
        continue;
      }
      try {
        this.graph.addEdgeWithKey(edgeKey, srcKey, tgtKey, {
          color: visual.color,
          size: visual.size,
          type: edgeType,
          label: edgeLabel,
        });
        mutated = true;
      } catch {
        // Duplicate edge key (possible if the edge exists under a different key) — skip
      }
    }

    if (n > 0) {
      this.showEmptyState = false;
      this.rebuildDataLegend(Array.from(this.nodeMap.values()), Array.from(this.edgeMap.values()));
      this.cdr.markForCheck();
    }

    if (mutated) {
      this.applyRenderSettings(false);
      this.refreshCanvas(false);
    }
    this.applyPendingFocus();
  }

  /**
   * Selects and centres the pending focus node once it is drawn. The selection is the one a click
   * makes, but the host hears of it through {@link focused}, emitted after the current change
   * detection pass rather than inside it.
   */
  private applyPendingFocus(): void {
    const key = this.pendingFocusKey;
    if (!key || !this.graph || !this.sigmaInstance || !this.graph.hasNode(key)) return;
    const node = this.nodeMap.get(key);
    if (!node) return;
    const prevSelected = this.selectedNodeKey;
    this.pendingFocusKey = null;
    this.selectedNodeKey = key;
    this.selectedEdgeKey = null;
    this.updateHighlightKeys([prevSelected, key]);
    // Display data is in the normalized frame the camera uses; refresh() has just updated it.
    const position = this.sigmaInstance.getNodeDisplayData(key);
    if (position) {
      this.runOutsideZone(() => {
        const camera = this.sigmaInstance!.getCamera();
        camera.animate({ x: position.x, y: position.y, ratio: Math.min(camera.ratio, 0.5) }, { duration: 400 });
      });
    }
    Promise.resolve().then(() => this.ngZone.run(() => this.focused.emit(node)));
  }

  /**
   * Circular layout: groups nodes by NodeLevel + entity_type around a circle whose radius grows
   * with sqrt(n). When adding incremental nodes to an already-populated graph, places them on an
   * outer perimeter ring outside existing nodes so they don't overlap prior positions.
   */
  private computeCircularLayout(nodes: D3Node[]): Map<string, { x: number; y: number }> {
    const positions = new Map<string, { x: number; y: number }>();
    const n = nodes.length;
    if (n === 0) return positions;

    // Group by node type & semantic entity_type for cleaner visual clustering (deterministic)
    const ordered = nodes.slice().sort((a, b) => {
      if (a.type !== b.type) return a.type < b.type ? -1 : 1;
      const eta = String(a.metadata?.['entity_type'] || '');
      const etb = String(b.metadata?.['entity_type'] || '');
      if (eta !== etb) return eta < etb ? -1 : 1;
      return a.id < b.id ? -1 : a.id > b.id ? 1 : 0;
    });

    let baseRadius = Math.max(200, Math.sqrt(n) * 60);
    if (this.graph && this.graph.order > 0) {
      let maxR = 0;
      this.graph.forEachNode((_, attrs) => {
        const x = (attrs['x'] as number) || 0;
        const y = (attrs['y'] as number) || 0;
        const r = Math.hypot(x, y);
        if (r > maxR) maxR = r;
      });
      if (maxR > 0) {
        baseRadius = Math.max(baseRadius, maxR + 90);
      }
    }
    const jitterScale = baseRadius * 0.08;

    ordered.forEach((node, i) => {
      const angle = (2 * Math.PI * i) / n;
      // Deterministic jitter seeded by node id (FNV-1a) so layout is stable across refreshes.
      positions.set(node.id, {
        x: Math.cos(angle) * baseRadius + (this.hashToUnit(node.id, 1) - 0.5) * jitterScale,
        y: Math.sin(angle) * baseRadius + (this.hashToUnit(node.id, 2) - 0.5) * jitterScale,
      });
    });

    return positions;
  }

  /**
   * Deterministic [0,1) hash of a string id + salt (FNV-1a). Stable per id, so the
   * circular-layout jitter is reproducible across refreshes instead of random.
   */
  private hashToUnit(s: string, salt: number): number {
    let h = (2166136261 ^ salt) >>> 0;
    for (let i = 0; i < s.length; i++) {
      h ^= s.charCodeAt(i);
      h = Math.imul(h, 16777619);
    }
    return ((h >>> 0) % 100000) / 100000;
  }

  // ── Node color resolution (overlays in priority order) ─────────────────────

  /** Simulator ground-truth status → tint (matches the legend + sim inspector). */
  private static simTruthColor(status: string): string {
    switch (status) {
      case 'recovered': return '#2e7d32';
      case 'missed': return '#f9a825';
      case 'hallucinated':
      case 'violation': return '#c62828';
      default: return '#9e9e9e';
    }
  }

  private resolveNodeColor(node: D3Node): string {
    // 0. Simulator ground-truth compare — an explicit user-toggled mode, so it wins.
    if (this.simTruthNodeMap && this.simTruthNodeMap[node.id]) {
      return GraphCanvasComponent.simTruthColor(this.simTruthNodeMap[node.id]);
    }
    // Selected process evidence is an explicit overlay and wins over ambient inference layers.
    if (this.processEvidenceNodeIds.has(node.id)) {
      return '#00838f';
    }
    // 1. Posterior / influence heat
    if (this.posteriorOverlay && this.posteriorOverlay[node.id] !== undefined) {
      return this.posteriorHeatColor(this.posteriorOverlay[node.id]);
    }
    // 1b. Evidence/finding nodes — orange, rendered after posterior so findings that also
    //     have posteriors keep the heat color when inference is running.
    if (this.findingNodeMap?.[node.id]) {
      return '#ff6b00';
    }
    // 2. Prior rings — tint toward heat color
    if (this.priorOverlay && this.priorOverlay[node.id] !== undefined) {
      const h = this.posteriorHeatColor(this.priorOverlay[node.id]);
      return this.blendColor(NODE_COLORS[node.type] || '#999999', h, 0.45);
    }
    // 2b. Typed reasoning-layer overlays from the graph reasoning endpoint.
    if (this.reasoningLayerOverlayEnabled && this.reasoningNodeLayerMap.has(node.id)) {
      const color = this.resolveReasoningOverlayColor(this.reasoningNodeLayerMap.get(node.id)!);
      if (color) return color;
    }
    // 3. Strength band
    if (this.strengthOverlayEnabled && this.strengthBandMap.has(node.id)) {
      return STRENGTH_BORDER_COLORS[this.strengthBandMap.get(node.id)!] || (NODE_COLORS[node.type] || '#999999');
    }
    // 4. Community
    if (this.communityOverlayEnabled && this.communityMap.has(node.id)) {
      return COMMUNITY_PALETTE[this.communityMap.get(node.id)! % COMMUNITY_PALETTE.length];
    }
    // 5. Conformance
    if (this.conformanceOverlayEnabled && this.conformanceMap.has(node.id)) {
      const v = this.conformanceMap.get(node.id);
      if (v === true)  return '#4CAF50';
      if (v === false) return '#F44336';
      return '#9E9E9E';
    }
    // 6. MFrag membership — accent color per unique MFrag name (O(1) map lookup)
    if (this.mebnMfragMap && this.mebnMfragMap[node.id]) {
      const idx = this.mfragIndexMap.get(this.mebnMfragMap[node.id]) ?? 0;
      return MFRAG_ACCENT_COLORS[idx % MFRAG_ACCENT_COLORS.length];
    }
    // 7. Provenance-derived nodes — purple tint
    if (this.provenanceOverlayEnabled && this.isDerivedNode(node)) {
      return '#ce93d8';
    }
    // 8. Default: ENTITY nodes are colored by their semantic entity_type (stable palette hash),
    //    so the ontological type is visible at a glance; other node levels use the NodeLevel color.
    let baseColor = NODE_COLORS[node.type] || '#999999';
    if (node.type === 'ENTITY') {
      const et = node.metadata?.['entity_type'];
      if (et) {
        baseColor = COMMUNITY_PALETTE[Math.floor(this.hashToUnit(String(et), 0) * COMMUNITY_PALETTE.length) % COMMUNITY_PALETTE.length];
      }
    }
    // Stale nodes are visibly desaturated when no explicit overlay colors them
    if (node.stale) {
      return this.blendColor(baseColor, '#94a3b8', 0.55);
    }
    return baseColor;
  }

  private resolveNodeSize(node: D3Node): number {
    const base = (NODE_SIZES[node.type] || 10) * 0.75;
    const degree = typeof node.edgeCount === 'number' && node.edgeCount > 0 ? node.edgeCount : 0;
    if (degree === 0) return base;
    return base + Math.min(6, Math.log2(1 + degree) * 1.1);
  }

  private resolveSigmaEdgeType(link: D3Link): 'arrow' | 'line' {
    return link.bidirectional === false ? 'arrow' : 'line';
  }

  private resolveEdgeLabel(link: D3Link): string {
    if (link.relationType) return this.formatEdgeType(link.relationType);
    if (link.label) return link.label;
    return this.formatEdgeType(link.type);
  }

  private resolveEdgeVisual(link: D3Link): { color: string; size: number } {
    const baseSize = Math.max(0.5, (link.weight || 1) * 1.5);
    if (this.isProcessEvidenceEdge(link)) {
      return { color: '#00acc1', size: Math.max(baseSize, 3.2) };
    }
    const overlay = this.reasoningLayerOverlayEnabled ? this.reasoningEdgeOverlay(link) : undefined;
    let color: string | null = null;
    let size = baseSize;
    if (overlay) {
      color = this.resolveReasoningOverlayColor(overlay);
      if (overlay.inferredRelationship) {
        size = Math.max(baseSize, 2.8);
      } else {
        size = Math.max(baseSize, 2.2);
      }
    }
    if (!color) {
      if (link.inferred) {
        color = '#B388FF';
      } else if (link.provenanceType === 'AMBIGUOUS') {
        color = '#FFB300';
      } else {
        color = getEdgeTypeColor(link.type);
      }
    }
    return { color, size };
  }

  private resolveEdgeColor(link: D3Link): string {
    return this.resolveEdgeVisual(link).color;
  }

  private resolveEdgeSize(link: D3Link): number {
    return this.resolveEdgeVisual(link).size;
  }

  private isProcessEvidenceEdge(link: D3Link): boolean {
    return !!link.id && this.processEvidenceEdgeIds.has(link.id);
  }

  private reasoningEdgeOverlay(link: D3Link): ReasoningLayerVisualOverlay | undefined {
    if (this.reasoningEdgeLayerMap.size === 0) return undefined;
    if (link.id) {
      const direct = this.reasoningEdgeLayerMap.get(link.id);
      if (direct) return direct;
    }
    const srcKey = typeof link.source === 'string' ? link.source : (link.source as any)?.id;
    const tgtKey = typeof link.target === 'string' ? link.target : (link.target as any)?.id;
    if (srcKey && tgtKey && link.type) {
      const arrowAscii = this.reasoningEdgeLayerMap.get(`${srcKey}->${tgtKey}:${link.type}`);
      if (arrowAscii) return arrowAscii;
      return this.reasoningEdgeLayerMap.get(`${srcKey}→${tgtKey}:${link.type}`);
    }
    return undefined;
  }

  private resolveReasoningOverlayColor(overlay: ReasoningLayerVisualOverlay): string | null {
    if (overlay.ontologyViolation) return '#F44336';
    if (overlay.inferredRelationship) {
      return overlay.inferredRelationshipScore !== undefined
        ? this.blendColor('#7c3aed', '#14b8a6', this.clamp01(overlay.inferredRelationshipScore))
        : '#7c3aed';
    }
    if (overlay.activeLayers.includes('ontology') && overlay.ontologyConformant === true) return '#4CAF50';
    if (overlay.activeLayers.includes('ontology') && overlay.ontologyConformant === null) return '#9E9E9E';
    if (overlay.mebnPosterior !== undefined) return this.posteriorHeatColor(this.clamp01(overlay.mebnPosterior));
    if (overlay.mebnFinding) return '#ff6b00';
    if (overlay.pslTruthValue !== undefined) {
      return this.blendColor('#0ea5e9', '#22c55e', this.clamp01(overlay.pslTruthValue));
    }
    if (overlay.neuralScore !== undefined) {
      return this.blendColor('#64748b', '#14b8a6', this.clamp01(overlay.neuralScore));
    }
    if (overlay.opinionConfidence !== undefined) {
      return this.blendColor('#f59e0b', '#22c55e', this.clamp01(overlay.opinionConfidence));
    }
    if (overlay.provenance) return '#ce93d8';
    return null;
  }

  /**
   * O(1) highlight update for selection / link-source transitions — updates only the affected
   * nodes instead of scanning all V nodes and E edges on every click.
   */
  private updateHighlightKeys(keys: Array<string | null | undefined>): void {
    if (!this.graph || !this.sigmaInstance) return;
    const seen = new Set<string>();
    for (const key of keys) {
      if (!key || seen.has(key) || !this.graph.hasNode(key)) continue;
      seen.add(key);
      const d3Node = this.nodeMap.get(key);
      if (!d3Node) continue;
      const isLinkSource = key === this.linkSourceKey;
      const highlighted = key === this.selectedNodeKey || isLinkSource;
      const color = isLinkSource ? '#fbbf24' : this.resolveNodeColor(d3Node);
      const attrs = this.graph.getNodeAttributes(key);
      if (attrs['color'] !== color || !!attrs['highlighted'] !== highlighted) {
        this.graph.mergeNodeAttributes(key, { color, highlighted });
      }
    }
    this.refreshCanvas(true);
  }

  private refreshNodeColors(): void {
    if (!this.graph || !this.sigmaInstance) return;

    let mutated = false;
    this.graph.forEachNode((nodeKey, attrs) => {
      const d3Node = this.nodeMap.get(nodeKey);
      if (!d3Node) return;
      const isLinkSource = nodeKey === this.linkSourceKey;
      const highlighted = nodeKey === this.selectedNodeKey || isLinkSource;
      const color = isLinkSource ? '#fbbf24' : this.resolveNodeColor(d3Node);
      if (attrs['color'] !== color || !!attrs['highlighted'] !== highlighted) {
        this.graph!.mergeNodeAttributes(nodeKey, { color, highlighted });
        mutated = true;
      }
    });

    // Iterate edgeMap so LOD-expanded edges are updated too (not just this.data.links)
    for (const [edgeKey, link] of this.edgeMap.entries()) {
      if (!this.graph.hasEdge(edgeKey)) continue;
      const visual = this.resolveEdgeVisual(link);
      const eAttrs = this.graph.getEdgeAttributes(edgeKey);
      if (eAttrs['color'] !== visual.color || eAttrs['size'] !== visual.size) {
        this.graph.mergeEdgeAttributes(edgeKey, { color: visual.color, size: visual.size });
        mutated = true;
      }
    }

    if (mutated) {
      this.refreshCanvas(true);
    }
  }

  // ── Click / interaction handlers ──────────────────────────────────────────────

  private handleNodeClick(nodeKey: string): void {
    const d3Node = this.nodeMap.get(nodeKey);
    if (!d3Node) return;

    const prevSelected = this.selectedNodeKey;
    const prevLinkSource = this.linkSourceKey;
    const prevEdge = this.selectedEdgeKey;

    if (this.linkMode && this.linkSourceKey) {
      if (this.linkSourceKey !== nodeKey) {
        this.edgeCreated.emit({ source: this.linkSourceKey, target: nodeKey });
      }
      this.linkSourceKey = null;
      this.linkSourceChanged.emit(null);
    } else if (this.linkMode) {
      this.linkSourceKey = nodeKey;
      this.linkSourceChanged.emit(d3Node);
    } else {
      this.selectedEdgeKey = null;
      if (prevEdge !== null) {
        this.edgeSelected.emit(null);
      }
      // Toggle selection
      if (this.selectedNodeKey === nodeKey) {
        this.selectedNodeKey = null;
        this.nodeSelected.emit(null);
      } else {
        this.selectedNodeKey = nodeKey;
        this.nodeSelected.emit(d3Node);
      }
      this.cdr.markForCheck();
    }

    this.updateHighlightKeys([prevSelected, this.selectedNodeKey, prevLinkSource, this.linkSourceKey]);
  }

  private handleEdgeClick(edgeKey: string): void {
    const link = this.edgeMap.get(edgeKey);
    if (!link) return;
    const prevNode = this.selectedNodeKey;
    this.selectedNodeKey = null;
    if (prevNode !== null) {
      this.nodeSelected.emit(null);
    }
    if (this.selectedEdgeKey === edgeKey) {
      this.selectedEdgeKey = null;
      this.edgeSelected.emit(null);
    } else {
      this.selectedEdgeKey = edgeKey;
      this.edgeSelected.emit(link);
    }
    this.updateHighlightKeys([prevNode]);
    this.cdr.markForCheck();
  }

  // ── Zoom & display controls (public — called from template) ───────────────────

  toggleEdgeLabels(): void {
    this.showEdgeLabels = !this.showEdgeLabels;
    this.applyRenderSettings(true);
    this.cdr.markForCheck();
  }

  zoomIn(): void {
    if (!this.sigmaInstance) return;
    this.runOutsideZone(() => {
      const cam = this.sigmaInstance!.getCamera();
      cam.animate({ ratio: cam.ratio / 1.3 }, { duration: 300 });
    });
  }

  zoomOut(): void {
    if (!this.sigmaInstance) return;
    this.runOutsideZone(() => {
      const cam = this.sigmaInstance!.getCamera();
      cam.animate({ ratio: cam.ratio * 1.3 }, { duration: 300 });
    });
  }

  resetZoom(): void {
    if (!this.sigmaInstance) return;
    this.runOutsideZone(() => this.sigmaInstance!.getCamera().animatedReset());
  }

  fitToScreen(): void {
    if (!this.sigmaInstance) return;
    this.runOutsideZone(() => this.sigmaInstance!.getCamera().animatedReset());
  }

  // ── Utility helpers ───────────────────────────────────────────────────────────

  private truncateLabel(text: string, maxLength: number): string {
    if (!text) return '';
    return text.length <= maxLength ? text : text.substring(0, maxLength - 3) + '...';
  }

  private isDerivedNode(node: D3Node): boolean {
    const meta = (node as any).metadata as Record<string, unknown> | undefined;
    if (!meta) return false;
    if (meta['_derived'] === true) return true;
    const src = meta['_source'] as string | undefined;
    if (src?.toLowerCase().includes('derived')) return true;
    const prov = meta['_provenance'] as string | undefined;
    if (prov?.toLowerCase().includes('derived')) return true;
    return false;
  }

  private rebuildMfragIndex(): void {
    this.mfragIndexMap.clear();
    if (!this.mebnMfragMap) {
      this.uniqueMfrags = [];
      return;
    }
    const unique: string[] = [];
    for (const name of Object.values(this.mebnMfragMap)) {
      if (!this.mfragIndexMap.has(name)) {
        this.mfragIndexMap.set(name, unique.length);
        unique.push(name);
      }
    }
    this.uniqueMfrags = unique;
  }

  private rebuildCommunityLegend(): void {
    if (!this.communityOverlayEnabled || !this.communityMap || this.communityMap.size === 0) {
      this.visibleCommunityIds = [];
      this.extraCommunityCount = 0;
      return;
    }
    const counts = new Map<number, number>();
    for (const cid of this.communityMap.values()) {
      counts.set(cid, (counts.get(cid) || 0) + 1);
    }
    const sorted = Array.from(counts.entries())
      .sort((a, b) => b[1] - a[1])
      .map(([cid]) => cid);
    const MAX_LEGEND_COMMUNITIES = 8;
    this.visibleCommunityIds = sorted.slice(0, MAX_LEGEND_COMMUNITIES);
    this.extraCommunityCount = Math.max(0, sorted.length - MAX_LEGEND_COMMUNITIES);
  }

  private rebuildDataLegend(nodes: D3Node[], links: D3Link[]): void {
    if (nodes.length === 0) {
      this.visibleNodeTypes = [...this.nodeTypes];
      this.visibleEdgeTypes = [...this.edgeTypes];
      this.hasStaleNodes = false;
      this.hasAmbiguousEdges = false;
      this.hasDirectedEdges = false;
      return;
    }
    const seenNodeTypes = new Set<NodeLevel>();
    let stale = false;
    for (const n of nodes) {
      if (n.type) seenNodeTypes.add(n.type);
      if (n.stale) stale = true;
    }
    this.visibleNodeTypes = Array.from(seenNodeTypes);
    this.hasStaleNodes = stale;

    const seenEdgeTypes = new Set<EdgeType>();
    let ambiguous = false;
    let directed = false;
    for (const l of links) {
      if (l.type) seenEdgeTypes.add(l.type);
      if (l.provenanceType === 'AMBIGUOUS') ambiguous = true;
      if (l.bidirectional === false) directed = true;
    }
    this.visibleEdgeTypes = seenEdgeTypes.size > 0 ? Array.from(seenEdgeTypes) : [...this.edgeTypes];
    this.hasAmbiguousEdges = ambiguous;
    this.hasDirectedEdges = directed;
  }

  getEdgeColor(edgeType: EdgeType): string {
    return getEdgeTypeColor(edgeType);
  }

  communityColor(communityId: number): string {
    return COMMUNITY_PALETTE[Math.abs(communityId) % COMMUNITY_PALETTE.length];
  }

  /**
   * Heat colour interpolation: blue (0) → yellow (0.5) → red (1).
   * Matches the original D3 implementation for visual consistency.
   */
  private posteriorHeatColor(value: number): string {
    const r = value < 0.5 ? Math.round(value * 2 * 255) : 255;
    const g = value < 0.5
      ? Math.round(100 + value * 2 * 155)
      : Math.round(255 - (value - 0.5) * 2 * 200);
    const b = value < 0.5
      ? Math.round(255 - value * 2 * 200)
      : Math.round(55 - (value - 0.5) * 2 * 55);
    return `rgb(${r},${g},${b})`;
  }

  /**
   * Linear blend between two hex/rgb colours. alpha=0 → a, alpha=1 → b.
   * Used to produce a gentle prior-ring tint.
   */
  private blendColor(a: string, b: string, alpha: number): string {
    const pa = this.parseColor(a);
    const pb = this.parseColor(b);
    if (!pa || !pb) return b;
    const r = Math.round(pa[0] * (1 - alpha) + pb[0] * alpha);
    const g = Math.round(pa[1] * (1 - alpha) + pb[1] * alpha);
    const bl = Math.round(pa[2] * (1 - alpha) + pb[2] * alpha);
    return `rgb(${r},${g},${bl})`;
  }

  private parseColor(color: string): [number, number, number] | null {
    const hex = color.match(/^#([0-9a-f]{6})$/i);
    if (hex) {
      const v = parseInt(hex[1], 16);
      return [(v >> 16) & 255, (v >> 8) & 255, v & 255];
    }
    const rgb = color.match(/rgb\((\d+),\s*(\d+),\s*(\d+)\)/);
    if (rgb) return [+rgb[1], +rgb[2], +rgb[3]];
    return null;
  }

  private clamp01(value: number): number {
    if (!Number.isFinite(value)) return 0;
    return Math.max(0, Math.min(1, value));
  }

  // ── Legend helper methods (called from template) ──────────────────────────────

  getEdgeBorderStyle(edgeType: EdgeType): string {
    const pattern = EDGE_DASH_PATTERNS[edgeType];
    return pattern === 'none' ? 'solid' : 'dashed';
  }

  formatEdgeType(edgeType: EdgeType): string {
    return edgeType.toLowerCase().replace(/_/g, ' ');
  }

  /**
   * Human-readable label for an MFrag name — mirrors BayesianPanelComponent.fragLabel()
   * but lives here so the legend template can call it without importing the panel.
   */
  fragLabelCanvas(name: string | undefined | null): string {
    if (!name) return '';
    const tokens = name
      .replace(/([a-z0-9])([A-Z])/g, '$1 $2')
      .replace(/[_-]+/g, ' ')
      .trim()
      .split(/\s+/)
      .filter(w => w.length);
    const out: string[] = [];
    for (const w of tokens) {
      const titled = w.charAt(0).toUpperCase() + w.slice(1).toLowerCase();
      if (out.length === 0 || out[out.length - 1].toLowerCase() !== titled.toLowerCase()) {
        out.push(titled);
      }
    }
    return out.join(' ') || name;
  }

  /** Returns the MFRAG_ACCENT_COLORS entry for a given array index. */
  mfragAccentColor(index: number): string {
    return MFRAG_ACCENT_COLORS[index % MFRAG_ACCENT_COLORS.length];
  }
}

/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

import { Component, OnDestroy, OnInit, Optional } from '@angular/core';
import { CommonModule } from '@angular/common';
import { FormsModule } from '@angular/forms';
import { ActivatedRoute, Router } from '@angular/router';
import { MatIconModule } from '@angular/material/icon';
import { MatButtonModule } from '@angular/material/button';
import { MatTooltipModule } from '@angular/material/tooltip';
import { MatProgressSpinnerModule } from '@angular/material/progress-spinner';
import { MatSnackBar, MatSnackBarModule } from '@angular/material/snack-bar';
import { Subscription } from 'rxjs';
import {
  ActiveKgraphState,
  KgraphActivationService
} from '@shared/services/kgraph-activation.service';
import {
  ArtifactPreview,
  KgraphArchiveSummary,
  KgraphEntityView,
  KgraphInspectResponse,
  KgraphRelationView,
  KgraphWorkspaceService
} from '../../services/kgraph-workspace.service';

interface PositionedNode {
  entity: KgraphEntityView;
  x: number;
  y: number;
  color: string;
  radius: number;
}

interface PositionedEdge {
  rel: KgraphRelationView;
  x1: number;
  y1: number;
  x2: number;
  y2: number;
  mx: number;
  my: number;
}

const TYPE_PALETTE = [
  '#2563EB', '#16A34A', '#D97706', '#9333EA',
  '#DC2626', '#0891B2', '#DB2777', '#4F46E5',
  '#059669', '#EA580C'
];

@Component({
  standalone: true,
  selector: 'app-kgraph-workspace',
  imports: [
    CommonModule,
    FormsModule,
    MatIconModule,
    MatButtonModule,
    MatTooltipModule,
    MatProgressSpinnerModule,
    MatSnackBarModule
  ],
  templateUrl: './kgraph-workspace.component.html',
  styleUrls: ['./kgraph-workspace.component.css']
})
export class KgraphWorkspaceComponent implements OnInit, OnDestroy {
  archives: KgraphArchiveSummary[] = [];
  selectedPath = '';
  customPath = '';

  loadingList = false;
  loadingInspect = false;
  error = '';
  data: KgraphInspectResponse | null = null;

  activeTab: 'visual' | 'ontology' | 'logic' | 'artifacts' = 'visual';
  typeFilter = '';
  searchQuery = '';
  onlyConflicted = false;
  onlyFuzzyMultiType = false;
  maxEntities = 250;
  readonly entityLimitOptions = [100, 250, 500, 1000, 2000];

  selectedEntity: KgraphEntityView | null = null;
  positionedNodes: PositionedNode[] = [];
  positionedEdges: PositionedEdge[] = [];
  typeColorMap: Record<string, string> = {};

  selectedArtifact: ArtifactPreview | null = null;
  loadingArtifact = false;

  activeKgraph: ActiveKgraphState | null = null;
  activatingWorkspace = false;
  activationNotice = '';

  quickAskPrompts: { label: string; query?: string; atom?: string; mode?: 'verify' | 'explain' }[] = [];

  /** Collapsible archive sidebar; auto-collapsed on narrow/mobile viewports. */
  archivesOpen = typeof window === 'undefined' ? true : window.innerWidth > 960;

  /** Interactive SVG viewport (pan + wheel zoom). */
  private readonly BASE_W = 840;
  private readonly BASE_H = 520;
  vbX = 0;
  vbY = 0;
  vbW = 840;
  vbH = 520;
  isPanning = false;
  private panMoved = false;
  private panStartClientX = 0;
  private panStartClientY = 0;
  private panOrigVbX = 0;
  private panOrigVbY = 0;

  private readonly subs = new Subscription();

  constructor(
    private readonly kgraphService: KgraphWorkspaceService,
    @Optional() private readonly router?: Router,
    @Optional() private readonly route?: ActivatedRoute,
    @Optional() private readonly kgraphActivation?: KgraphActivationService,
    @Optional() private readonly snackBar?: MatSnackBar
  ) {}

  ngOnInit(): void {
    const queryPath = this.route?.snapshot?.queryParamMap?.get('path');
    if (queryPath && queryPath.trim()) {
      this.selectArchive(queryPath.trim());
    }
    this.loadArchives();

    if (this.kgraphActivation) {
      this.subs.add(this.kgraphActivation.activeKgraph$.subscribe(a => {
        const prevPath = this.activeKgraph?.path;
        this.activeKgraph = a;
        if (a?.active && a.path && (!this.selectedPath || (prevPath && prevPath !== a.path))) {
          this.selectArchive(a.path);
        }
      }));
      this.subs.add(this.kgraphActivation.activating$.subscribe(f => (this.activatingWorkspace = f)));
      this.kgraphActivation.ensureLoaded();
    }

    this.subs.add(this.kgraphService.updates$.subscribe(ev => {
      if (!this.kgraphService.autoRefresh) return;
      this.loadArchives(true);
      if (this.selectedPath && (!ev.changedKgraphs?.length || ev.changedKgraphs.includes(this.selectedPath))) {
        this.inspect(this.selectedPath, true, true);
      }
    }));

    this.subs.add(this.kgraphService.manualRefresh$.subscribe(() => {
      this.loadArchives(true);
      if (this.selectedPath) {
        this.inspect(this.selectedPath, true, true);
      }
    }));
  }

  ngOnDestroy(): void {
    this.subs.unsubscribe();
  }

  loadArchives(silent = false): void {
    if (!silent) this.loadingList = true;
    this.kgraphService.listArchives().subscribe({
      next: list => {
        this.archives = list || [];
        this.loadingList = false;
        if (!this.selectedPath) {
          const preferred = (this.activeKgraph?.active && this.activeKgraph.path)
            || this.kgraphService.lastSelectedPath
            || (this.archives.length > 0 ? this.archives[0].path : '');
          if (preferred) {
            this.selectArchive(preferred);
          }
        }
      },
      error: () => {
        this.loadingList = false;
      }
    });
  }

  toggleArchives(): void {
    this.archivesOpen = !this.archivesOpen;
  }

  selectArchive(path: string): void {
    const trimmed = (path || '').trim();
    if (!trimmed) return;
    this.selectedPath = trimmed;
    this.customPath = trimmed;
    this.kgraphService.lastSelectedPath = trimmed;
    this.selectedEntity = null;
    this.selectedArtifact = null;
    if (typeof window !== 'undefined' && window.innerWidth <= 960) {
      this.archivesOpen = false;
    }
    this.inspect(trimmed);
  }

  inspect(path: string, silent = false, force = false): void {
    if (!silent) this.loadingInspect = true;
    this.error = '';
    const maxRel = Math.min(4000, this.maxEntities * 2);
    this.kgraphService.inspectArchive(path, this.maxEntities, maxRel, force).subscribe({
      next: res => {
        this.data = res;
        this.loadingInspect = false;
        this.rebuildQuickAskPrompts(res);
        this.rebuildVisualLayout(true);
        if (this.selectedEntity) {
          this.selectedEntity = res.entities.find(e => e.id === this.selectedEntity?.id) || null;
        }
      },
      error: err => {
        if (!silent) {
          this.error = err?.error?.error || err?.message || 'Failed to inspect .kgraph archive.';
          this.data = null;
        }
        this.loadingInspect = false;
      }
    });
  }

  onEntityLimitChange(): void {
    if (this.selectedPath) {
      this.inspect(this.selectedPath);
    }
  }

  openArtifact(name: string): void {
    if (!this.selectedPath || !name) return;
    this.loadingArtifact = true;
    this.kgraphService.readArtifact(this.selectedPath, name).subscribe({
      next: preview => {
        this.selectedArtifact = preview;
        this.loadingArtifact = false;
      },
      error: () => {
        this.loadingArtifact = false;
      }
    });
  }

  get filteredEntities(): KgraphEntityView[] {
    if (!this.data) return [];
    const q = this.searchQuery.trim().toLowerCase();
    const tf = this.typeFilter.trim().toLowerCase();
    return this.data.entities.filter(e => {
      if (this.onlyFuzzyMultiType && (e.fuzzyTypes?.length || 0) <= 1) return false;
      if (this.onlyConflicted && !e.opinion?.conflicted) return false;
      if (tf) {
        const matchesType = e.type.toLowerCase() === tf
          || (e.fuzzyTypes || []).some(ft => ft.type.toLowerCase() === tf);
        if (!matchesType) return false;
      }
      if (q) {
        const hit = e.label.toLowerCase().includes(q)
          || e.id.toLowerCase().includes(q)
          || e.type.toLowerCase().includes(q);
        if (!hit) return false;
      }
      return true;
    });
  }

  get filteredRelations(): KgraphRelationView[] {
    if (!this.data) return [];
    const q = this.searchQuery.trim().toLowerCase();
    return this.data.relations.filter(r => {
      if (this.onlyConflicted && !r.opinion?.conflicted) return false;
      if (q) {
        return r.sourceLabel.toLowerCase().includes(q)
          || r.targetLabel.toLowerCase().includes(q)
          || r.type.toLowerCase().includes(q);
      }
      return true;
    });
  }

  get entityTypes(): { type: string; count: number }[] {
    if (!this.data?.entityTypeCounts) return [];
    return Object.entries(this.data.entityTypeCounts)
      .map(([type, count]) => ({ type, count }))
      .sort((a, b) => b.count - a.count);
  }

  get predicateList(): { type: string; count: number }[] {
    if (!this.data?.predicateCounts) return [];
    return Object.entries(this.data.predicateCounts)
      .map(([type, count]) => ({ type, count }))
      .sort((a, b) => b.count - a.count);
  }

  get selectedEntityRelations(): KgraphRelationView[] {
    if (!this.data || !this.selectedEntity) return [];
    const id = this.selectedEntity.id;
    return this.data.relations.filter(r => r.sourceId === id || r.targetId === id);
  }

  isNodeHighlighted(node: PositionedNode): boolean {
    if (!this.selectedEntity) return true;
    if (node.entity.id === this.selectedEntity.id) return true;
    return this.selectedEntityRelations.some(
      r => r.sourceId === node.entity.id || r.targetId === node.entity.id
    );
  }

  isEdgeHighlighted(edge: PositionedEdge): boolean {
    if (!this.selectedEntity) return true;
    return edge.rel.sourceId === this.selectedEntity.id || edge.rel.targetId === this.selectedEntity.id;
  }

  get svgViewBox(): string {
    return `${this.vbX.toFixed(1)} ${this.vbY.toFixed(1)} ${this.vbW.toFixed(1)} ${this.vbH.toFixed(1)}`;
  }

  get zoomPercent(): number {
    return Math.round((this.BASE_W / this.vbW) * 100);
  }

  zoomIn(): void {
    this.applyZoom(1 / 1.25, 0.5, 0.5);
  }

  zoomOut(): void {
    this.applyZoom(1.25, 0.5, 0.5);
  }

  resetView(): void {
    this.vbX = 0;
    this.vbY = 0;
    this.vbW = this.BASE_W;
    this.vbH = this.BASE_H;
  }

  fitToGraph(): void {
    if (!this.positionedNodes.length) {
      this.resetView();
      return;
    }
    let minX = Infinity;
    let maxX = -Infinity;
    let minY = Infinity;
    let maxY = -Infinity;
    for (const n of this.positionedNodes) {
      minX = Math.min(minX, n.x - n.radius - 34);
      maxX = Math.max(maxX, n.x + n.radius + 34);
      minY = Math.min(minY, n.y - n.radius - 18);
      maxY = Math.max(maxY, n.y + n.radius + 24);
    }
    const contentW = Math.max(200, maxX - minX);
    const contentH = Math.max(140, maxY - minY);
    const aspect = this.BASE_W / this.BASE_H;
    let targetW = contentW;
    let targetH = contentH;
    if (targetW / targetH > aspect) {
      targetH = targetW / aspect;
    } else {
      targetW = targetH * aspect;
    }
    const pad = 1.08;
    this.vbW = targetW * pad;
    this.vbH = targetH * pad;
    const centerX = (minX + maxX) / 2;
    const centerY = (minY + maxY) / 2;
    this.vbX = centerX - this.vbW / 2;
    this.vbY = centerY - this.vbH / 2;
  }

  onSvgWheel(event: WheelEvent): void {
    event.preventDefault();
    const svg = event.currentTarget as SVGSVGElement | null;
    const rect = svg?.getBoundingClientRect();
    const rx = rect && rect.width > 0 ? (event.clientX - rect.left) / rect.width : 0.5;
    const ry = rect && rect.height > 0 ? (event.clientY - rect.top) / rect.height : 0.5;
    const factor = event.deltaY > 0 ? 1.15 : 1 / 1.15;
    this.applyZoom(factor, rx, ry);
  }

  onSvgPointerDown(event: PointerEvent): void {
    if (event.button !== 0) return;
    this.isPanning = true;
    this.panMoved = false;
    this.panStartClientX = event.clientX;
    this.panStartClientY = event.clientY;
    this.panOrigVbX = this.vbX;
    this.panOrigVbY = this.vbY;
    const svg = event.currentTarget as SVGSVGElement | null;
    try {
      svg?.setPointerCapture(event.pointerId);
    } catch {
      // Ignore synthetic events without active pointer capture
    }
  }

  onSvgPointerMove(event: PointerEvent): void {
    if (!this.isPanning) return;
    const dx = event.clientX - this.panStartClientX;
    const dy = event.clientY - this.panStartClientY;
    if (!this.panMoved && Math.hypot(dx, dy) > 4) {
      this.panMoved = true;
    }
    if (!this.panMoved) return;
    const svg = event.currentTarget as SVGSVGElement | null;
    const rect = svg?.getBoundingClientRect();
    if (!rect || rect.width <= 0 || rect.height <= 0) return;
    this.vbX = this.panOrigVbX - (dx * this.vbW) / rect.width;
    this.vbY = this.panOrigVbY - (dy * this.vbH) / rect.height;
  }

  onSvgPointerUp(event: PointerEvent): void {
    if (!this.isPanning) return;
    this.isPanning = false;
    const svg = event.currentTarget as SVGSVGElement | null;
    try {
      svg?.releasePointerCapture(event.pointerId);
    } catch {
      // Ignore
    }
  }

  onNodeClick(entity: KgraphEntityView, event: MouseEvent): void {
    event.stopPropagation();
    if (this.panMoved) return;
    this.selectedEntity = entity;
  }

  private applyZoom(scaleFactor: number, anchorRx: number, anchorRy: number): void {
    const minW = this.BASE_W / 10;   // up to 1000% zoom in
    const maxW = this.BASE_W / 0.15; // down to 15% zoom out for large graphs
    const nextW = Math.max(minW, Math.min(maxW, this.vbW * scaleFactor));
    const ratio = nextW / this.vbW;
    const nextH = this.vbH * ratio;
    this.vbX += (this.vbW - nextW) * anchorRx;
    this.vbY += (this.vbH - nextH) * anchorRy;
    this.vbW = nextW;
    this.vbH = nextH;
  }

  rebuildVisualLayout(autoFit = false): void {
    this.positionedNodes = [];
    this.positionedEdges = [];
    this.typeColorMap = {};
    if (!this.data) return;

    const entities = this.filteredEntities;
    const byType = new Map<string, KgraphEntityView[]>();
    for (const e of entities) {
      const list = byType.get(e.type) || [];
      list.push(e);
      byType.set(e.type, list);
    }

    const types = Array.from(byType.keys());
    types.forEach((t, i) => {
      this.typeColorMap[t] = TYPE_PALETTE[i % TYPE_PALETTE.length];
    });

    const ordered: { entity: KgraphEntityView; type: string }[] = [];
    for (const t of types) {
      for (const entity of byType.get(t) || []) {
        ordered.push({ entity, type: t });
      }
    }

    // Distribute entities cleanly across expanding concentric rings so large windows (250-2000)
    // stay legible when zoomed and fit cleanly when framed.
    const cx = this.BASE_W / 2;
    const cy = this.BASE_H / 2;
    const nodePos = new Map<string, PositionedNode>();
    let offset = 0;
    let ringIndex = 0;
    while (offset < ordered.length) {
      const r = ordered.length <= 1 ? 0 : 120 + ringIndex * 82;
      const capacity = r === 0 ? 1 : Math.max(12, Math.floor((2 * Math.PI * r) / 56));
      const slice = ordered.slice(offset, offset + capacity);
      const count = slice.length;
      const phaseOffset = ringIndex % 2 === 0 ? -Math.PI / 2 : -Math.PI / 2 + Math.PI / Math.max(1, count);
      for (let i = 0; i < count; i++) {
        const item = slice[i];
        const angle = (2 * Math.PI * i) / count + phaseOffset;
        const x = cx + r * Math.cos(angle);
        const y = cy + r * Math.sin(angle);
        const radius = item.entity.fuzzyTypes.length > 1 ? 11 : 8;
        const positioned: PositionedNode = {
          entity: item.entity,
          x,
          y,
          color: this.typeColorMap[item.type] || '#2563EB',
          radius
        };
        this.positionedNodes.push(positioned);
        nodePos.set(item.entity.id, positioned);
      }
      offset += count;
      ringIndex++;
    }

    for (const rel of this.data.relations) {
      const src = nodePos.get(rel.sourceId);
      const dst = nodePos.get(rel.targetId);
      if (!src || !dst) continue;
      this.positionedEdges.push({
        rel,
        x1: src.x,
        y1: src.y,
        x2: dst.x,
        y2: dst.y,
        mx: (src.x + dst.x) / 2,
        my: (src.y + dst.y) / 2
      });
    }

    if (autoFit) {
      this.fitToGraph();
    }
  }

  onFilterChange(): void {
    this.rebuildVisualLayout(true);
  }

  filterByFuzzyType(typeName: string): void {
    this.typeFilter = this.typeFilter === typeName ? '' : typeName;
    this.activeTab = 'visual';
    this.rebuildVisualLayout(true);
  }

  pct(v?: number | null): string {
    if (v === undefined || v === null || isNaN(v)) return '0%';
    return `${Math.round(v * 100)}%`;
  }

  formatBytes(bytes: number): string {
    if (!bytes || bytes <= 0) return '0 B';
    if (bytes < 1024) return `${bytes} B`;
    if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
    return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
  }

  attributeEntries(attrs: Record<string, any>): { key: string; value: string }[] {
    return Object.entries(attrs || {}).map(([key, value]) => ({
      key,
      value: String(value)
    }));
  }

  private rebuildQuickAskPrompts(res: KgraphInspectResponse): void {
    const prompts: { label: string; query?: string; atom?: string; mode?: 'verify' | 'explain' }[] = [];
    const entities = (res?.entities || []).filter(e => e.label && e.label.trim().length > 1);
    const relations = (res?.relations || []).filter(r => r.type && r.sourceLabel && r.targetLabel);

    if (entities.length > 0) {
      const top = entities[0].label;
      prompts.push({
        label: `Summarize ${top}`,
        query: `What facts and relationships are known about ${top}?`
      });
    }
    if (relations.length > 0) {
      const r0 = relations[0];
      const atom = `${r0.type}(${this.formatAtomArg(r0.sourceLabel)}, ${this.formatAtomArg(r0.targetLabel)})`;
      prompts.push({
        label: `Verify ${r0.type}(${r0.sourceLabel}, ${r0.targetLabel})`,
        atom,
        mode: 'verify'
      });
      prompts.push({
        label: `How do ${r0.sourceLabel} and ${r0.targetLabel} relate?`,
        query: `How are ${r0.sourceLabel} and ${r0.targetLabel} connected in the knowledge graph?`
      });
    }
    if (entities.length > 1) {
      const e1 = entities[1].label;
      prompts.push({
        label: `Key connections of ${e1}`,
        query: `What are the most important relationships involving ${e1}?`
      });
    }
    this.quickAskPrompts = prompts.slice(0, 4);
  }

  private formatAtomArg(raw: string): string {
    const clean = (raw || '').trim();
    if (!clean) return '""';
    return /^[A-Za-z0-9_.-]+$/.test(clean) ? clean : `"${clean.replace(/"/g, '\\"')}"`;
  }

  runQuickAsk(p: { label: string; query?: string; atom?: string; mode?: 'verify' | 'explain' }): void {
    if (!this.router) return;
    if (p.atom) {
      this.router.navigate(['/ask'], {
        queryParams: { tab: 'verify', atom: p.atom, mode: p.mode || 'verify' }
      });
      return;
    }
    if (p.query) {
      this.router.navigate(['/ask'], { queryParams: { q: p.query } });
    }
  }

  askAboutEntity(e: KgraphEntityView): void {
    if (!this.router || !e) return;
    const label = e.label || e.id;
    this.router.navigate(['/ask'], {
      queryParams: { q: `What is known about ${label} (${e.type}) and its key relationships?` }
    });
  }

  verifyTriple(r: KgraphRelationView): void {
    if (!this.router || !r) return;
    const atom = `${r.type}(${this.formatAtomArg(r.sourceLabel)}, ${this.formatAtomArg(r.targetLabel)})`;
    this.router.navigate(['/ask'], {
      queryParams: { tab: 'verify', atom, mode: 'verify' }
    });
  }

  explainTriple(r: KgraphRelationView): void {
    if (!this.router || !r) return;
    const atom = `${r.type}(${this.formatAtomArg(r.sourceLabel)}, ${this.formatAtomArg(r.targetLabel)})`;
    this.router.navigate(['/ask'], {
      queryParams: { tab: 'verify', atom, mode: 'explain' }
    });
  }

  isArchiveActive(path?: string | null): boolean {
    return !!(path && this.activeKgraph?.active && this.activeKgraph.path === path);
  }

  useArchiveAcrossWorkspace(path: string, reload = false): void {
    if (!this.kgraphActivation || !path || this.activatingWorkspace) return;
    this.activationNotice = '';
    this.kgraphActivation.activate(path, { reload }).subscribe({
      next: res => {
        const verb = res.imported ? 'Loaded' : 'Activated';
        this.activationNotice = `${verb} "${res.name}" (${res.nodes} nodes, ${res.edges} edges${res.atoms > 0 ? ', ' + res.atoms + ' KB facts' : ''}) as Fact Sheet #${res.factSheetId} — now active across Explore, Ask & QA, Build, Ontology, Reasoning & Audit.`;
        this.snackBar?.open(`${verb} ${res.name} across all workspace pages`, 'OK', { duration: 3500 });
      },
      error: err => {
        const msg = err?.error?.error || err?.message || 'Failed to activate .kgraph archive';
        this.snackBar?.open(msg, 'Dismiss', { duration: 5000 });
      }
    });
  }

  openWorkspacePage(route: string): void {
    this.router?.navigate([route]);
  }

  openAssociatedFactSheet(): void {
    const sheetId = this.activeKgraph?.factSheetId;
    if (sheetId != null) {
      this.router?.navigate(['/fact-sheets'], { queryParams: { sheetId } });
    } else {
      this.router?.navigate(['/fact-sheets']);
    }
  }
}

/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

import { Injectable } from '@angular/core';
import { BehaviorSubject, forkJoin, of } from 'rxjs';
import { catchError } from 'rxjs/operators';
import { GraphNode, GraphStatistics } from '../models/graph-models';
import { GraphRagSearchType } from './graph-rag.service';
import { GraphService } from './graph.service';
import { KbGroundingService, PredicateEntry } from './kb-grounding.service';

export interface CatalogTypeSummary {
  type: string;
  count: number;
}

export interface SuggestedQuestion {
  text: string;
  strategy: GraphRagSearchType;
  hint: string;
}

export interface SuggestedClaim {
  atom: string;
  label: string;
  predicate: string;
}

export interface GraphCatalogSnapshot {
  factSheetId: number | null;
  loading: boolean;
  loaded: boolean;
  totalNodes: number;
  totalEdges: number;
  nodes: GraphNode[];
  entityTypes: CatalogTypeSummary[];
  predicates: PredicateEntry[];
  suggestedQuestions: SuggestedQuestion[];
  suggestedClaims: SuggestedClaim[];
}

const EMPTY_SNAPSHOT: GraphCatalogSnapshot = {
  factSheetId: null,
  loading: false,
  loaded: false,
  totalNodes: 0,
  totalEdges: 0,
  nodes: [],
  entityTypes: [],
  predicates: [],
  suggestedQuestions: [],
  suggestedClaims: []
};

/**
 * Shared live discovery catalog for Contextual Intelligence panels.
 *
 * Auto-loads browseable graph variables/entities, discovered entity types, KB predicates,
 * and context-aware starter questions/claims from the active fact sheet so every reasoning,
 * QA, provenance, and grounding view opens populated and actionable rather than blank.
 */
@Injectable({ providedIn: 'root' })
export class GraphCatalogService {
  private readonly snapshotSubject = new BehaviorSubject<GraphCatalogSnapshot>(EMPTY_SNAPSHOT);
  readonly snapshot$ = this.snapshotSubject.asObservable();

  private readonly cacheByScope = new Map<string, GraphCatalogSnapshot>();
  private readonly MAX_CACHED_SCOPES = 16;
  private inFlightKey: string | null = null;

  constructor(
    private readonly graphService: GraphService,
    private readonly kbGrounding: KbGroundingService
  ) {}

  get current(): GraphCatalogSnapshot {
    return this.snapshotSubject.value;
  }

  /** Load or switch to the cached catalog for the given factSheetId (null = global scope). */
  load(factSheetId: number | null = null, force = false): void {
    const key = factSheetId == null ? 'global' : String(factSheetId);
    if (!force) {
      const cached = this.cacheByScope.get(key);
      if (cached) {
        if (this.snapshotSubject.value !== cached) {
          this.snapshotSubject.next(cached);
        }
        return;
      }
      if (this.inFlightKey === key) {
        return;
      }
    }
    this.inFlightKey = key;
    const prev = this.snapshotSubject.value;
    this.snapshotSubject.next({
      ...prev,
      factSheetId,
      loading: true
    });

    const stats$ = factSheetId != null
      ? this.graphService.getFactSheetStatistics(factSheetId).pipe(catchError(() => of(null)))
      : this.graphService.getStatistics().pipe(catchError(() => of(null)));

    forkJoin({
      nodes: this.graphService.getNodes(undefined, undefined, 80).pipe(catchError(() => of([] as GraphNode[]))),
      stats: stats$,
      predicates: this.kbGrounding.listPredicates(factSheetId).pipe(catchError(() => of([] as PredicateEntry[])))
    }).subscribe({
      next: ({ nodes, stats, predicates }) => {
        this.inFlightKey = null;

        const sortedNodes = this.prioritizeNodes(nodes || []);
        const rawPredicates: PredicateEntry[] = Array.isArray(predicates)
          ? predicates
          : ((predicates as { predicates?: PredicateEntry[] } | null)?.predicates || []);
        const sortedPredicates = [...rawPredicates].sort((a, b) => (b.count || 0) - (a.count || 0));
        const entityTypes = this.extractEntityTypes(sortedNodes, stats);
        const totalNodes = (stats as GraphStatistics | null)?.totalNodes ?? sortedNodes.length;
        const totalEdges = (stats as GraphStatistics | null)?.totalEdges ?? 0;

        const nextSnapshot: GraphCatalogSnapshot = {
          factSheetId,
          loading: false,
          loaded: true,
          totalNodes,
          totalEdges,
          nodes: sortedNodes,
          entityTypes,
          predicates: sortedPredicates,
          suggestedQuestions: this.buildSuggestedQuestions(sortedNodes, sortedPredicates, entityTypes),
          suggestedClaims: this.buildSuggestedClaims(sortedNodes, sortedPredicates)
        };
        if (this.cacheByScope.size >= this.MAX_CACHED_SCOPES) {
          const oldest = this.cacheByScope.keys().next().value;
          if (oldest !== undefined) this.cacheByScope.delete(oldest);
        }
        this.cacheByScope.set(key, nextSnapshot);
        this.snapshotSubject.next(nextSnapshot);
      },
      error: () => {
        this.inFlightKey = null;
        this.snapshotSubject.next({
          ...this.snapshotSubject.value,
          factSheetId,
          loading: false,
          loaded: true
        });
      }
    });
  }

  /** Force a fresh reload for the currently tracked scope (e.g. after MCP/crawl writes). */
  refresh(): void {
    this.load(this.snapshotSubject.value.factSheetId, true);
  }

  /** Display label for any graph node/variable. */
  nodeLabel(node: GraphNode | null | undefined): string {
    if (!node) return '';
    return (node.title || node.externalId || node.nodeId || '').trim();
  }

  /** Domain entity type (e.g. Person, Organization, Service) falling back to structural nodeType. */
  nodeEntityType(node: GraphNode | null | undefined): string {
    if (!node) return 'ENTITY';
    const meta = node.metadata || {};
    const domain = meta['entityType'] || meta['category'] || meta['type'] || meta['ontologyType'];
    if (typeof domain === 'string' && domain.trim()) {
      return domain.trim();
    }
    return node.nodeType || 'ENTITY';
  }

  private prioritizeNodes(nodes: GraphNode[]): GraphNode[] {
    const rank = (n: GraphNode): number => {
      switch (n.nodeType) {
        case 'ENTITY': return 0;
        case 'CUSTOM': return 1;
        case 'IDENTIFIER': return 2;
        case 'DOCUMENT': return 3;
        case 'SOURCE': return 4;
        case 'TABLE': return 5;
        default: return 6;
      }
    };
    return [...nodes].sort((a, b) => {
      const r = rank(a) - rank(b);
      if (r !== 0) return r;
      return this.nodeLabel(a).localeCompare(this.nodeLabel(b));
    });
  }

  private extractEntityTypes(
    nodes: GraphNode[],
    stats: GraphStatistics | { nodesByType?: Record<string, number> } | null
  ): CatalogTypeSummary[] {
    const counts = new Map<string, number>();
    for (const n of nodes) {
      const t = this.nodeEntityType(n);
      if (t) {
        counts.set(t, (counts.get(t) || 0) + 1);
      }
    }
    if (counts.size === 0 && stats?.nodesByType) {
      for (const [t, c] of Object.entries(stats.nodesByType)) {
        if (c > 0) counts.set(t, c);
      }
    }
    return Array.from(counts.entries())
      .map(([type, count]) => ({ type, count }))
      .sort((a, b) => b.count - a.count);
  }

  private buildSuggestedQuestions(
    nodes: GraphNode[],
    predicates: PredicateEntry[],
    types: CatalogTypeSummary[]
  ): SuggestedQuestion[] {
    const out: SuggestedQuestion[] = [];
    const namedNodes = nodes
      .filter(n => n.nodeType === 'ENTITY' || n.nodeType === 'CUSTOM' || !!n.title)
      .map(n => this.nodeLabel(n))
      .filter(label => label.length >= 2 && label.length <= 60);

    const uniqNames = Array.from(new Set(namedNodes));
    const first = uniqNames[0];
    const second = uniqNames[1];
    const topPred = predicates[0]?.name;
    const topType = types[0]?.type;

    if (first && second) {
      out.push({
        text: `How are ${first} and ${second} connected in this graph?`,
        strategy: 'HYBRID',
        hint: 'Multi-hop PPR'
      });
    }
    if (first) {
      out.push({
        text: `Summarize everything known about ${first} and its direct neighbors.`,
        strategy: 'LOCAL',
        hint: 'Local neighborhood'
      });
      out.push({
        text: `What causes or depends on ${first}?`,
        strategy: 'CAUSAL',
        hint: 'Causal chain'
      });
    }
    if (topPred) {
      out.push({
        text: `Which entities participate in "${topPred}" relationships and with what confidence?`,
        strategy: 'PROBABILISTIC',
        hint: 'Probabilistic / PSL'
      });
    }
    if (topType) {
      out.push({
        text: `What are the main communities and themes across ${topType} entities?`,
        strategy: 'GLOBAL',
        hint: 'Global communities'
      });
    }

    if (out.length === 0) {
      out.push(
        {
          text: 'What are the main entities, relationships, and communities in this knowledge graph?',
          strategy: 'GLOBAL',
          hint: 'Global overview'
        },
        {
          text: 'Which causal chains or high-confidence dependencies exist in this graph?',
          strategy: 'CAUSAL',
          hint: 'Causal reasoning'
        },
        {
          text: 'Which inferred facts have the highest uncertainty or conflict?',
          strategy: 'PROBABILISTIC',
          hint: 'Probabilistic / PSL'
        }
      );
    }

    return out.slice(0, 5);
  }

  private buildSuggestedClaims(nodes: GraphNode[], predicates: PredicateEntry[]): SuggestedClaim[] {
    const out: SuggestedClaim[] = [];
    const sampleNames = nodes
      .map(n => this.nodeLabel(n))
      .filter(s => s.length >= 2 && s.length <= 40);

    for (const p of predicates.slice(0, 6)) {
      if (p.sampleAtom && p.sampleAtom.trim()) {
        out.push({
          atom: p.sampleAtom.trim(),
          label: `${p.name} (${p.count})`,
          predicate: p.name
        });
      } else {
        const arity = p.arity && p.arity > 0 ? p.arity : 2;
        const args = Array.from({ length: arity }, (_, idx) => {
          const cand = sampleNames[idx];
          if (!cand) return `arg${idx + 1}`;
          return /\s/.test(cand) ? `"${cand}"` : cand;
        });
        out.push({
          atom: `${p.name}(${args.join(', ')})`,
          label: `${p.name}/${arity} (${p.count})`,
          predicate: p.name
        });
      }
    }
    return out;
  }
}

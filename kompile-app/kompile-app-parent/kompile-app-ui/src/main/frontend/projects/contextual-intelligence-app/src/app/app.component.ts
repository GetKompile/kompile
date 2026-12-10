/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

import { Component } from '@angular/core';
import { ShellNavItem } from '@shared/components/app-shell/app-shell.component';

/**
 * Contextual Intelligence root (:8083) — dedicated standalone workspace for knowledge graphs,
 * portable .kgraph archives, schemas, fuzzy types, ontologies, OWL entailment traces,
 * probabilistic/logical reasoning, grounding, and graph audit/simulation.
 *
 * Cross-application peer navigation tabs (Chat / Coding Tools / Crawl Manager) and 1-click
 * peer launch pills are provided automatically by {@link AppShellComponent} via
 * {@link AppInteropService}.
 */
@Component({
  standalone: false,
  selector: 'app-root',
  template: `
    <app-shell
      persona="contextual-intelligence"
      [navItems]="navItems"
      [legacyKeyMap]="legacyKeyMap"
      [showProjectExplorer]="false">
      <div shell-header-actions>
        <app-ci-community-cta></app-ci-community-cta>
      </div>
    </app-shell>
    <app-ci-live-refresh-bar></app-ci-live-refresh-bar>
  `
})
export class AppComponent {
  readonly navItems: ShellNavItem[] = [
    { label: 'Explore',     shortLabel: 'Explore',  route: '/explore',     icon: 'hub' },
    { label: '.kgraph',     shortLabel: '.kgraph',  route: '/kgraph',      icon: 'scatter_plot' },
    { label: 'Ask & QA',    shortLabel: 'Ask',      route: '/ask',         icon: 'question_answer' },
    { label: 'Build',       shortLabel: 'Build',    route: '/build',       icon: 'tune' },
    { label: 'Ontology',    shortLabel: 'Ontology', route: '/ontology',    icon: 'schema' },
    { label: 'Reasoning',   shortLabel: 'Reason',   route: '/reasoning',   icon: 'psychology' },
    { label: 'Audit',       shortLabel: 'Audit',    route: '/audit',       icon: 'fact_check' },
    { label: 'Fact Sheets', shortLabel: 'Sheets',   route: '/fact-sheets', icon: 'description' }
  ];

  readonly legacyKeyMap: Record<string, string> = {
    ask: '/ask',
    qa: '/ask',
    sources: '/fact-sheets',
    knowledgeGraph: '/explore',
    kgraph: '/kgraph',
    build: '/build',
    extraction: '/build',
    ontology: '/ontology',
    grounding: '/grounding',
    graphSimulator: '/graph-simulator'
  };
}

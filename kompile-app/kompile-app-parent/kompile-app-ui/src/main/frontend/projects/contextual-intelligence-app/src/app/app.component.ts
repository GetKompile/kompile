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
 * schemas, ontologies, OWL entailment traces, probabilistic/logical reasoning, grounding, and
 * graph audit/simulation.
 */
@Component({
  standalone: false,
  selector: 'app-root',
  template: `
    <app-shell
      persona="contextual-intelligence"
      [navItems]="navItems"
      [legacyKeyMap]="legacyKeyMap"
      [showProjectExplorer]="true">
    </app-shell>
  `
})
export class AppComponent {
  readonly navItems: ShellNavItem[] = [
    { label: 'Ask & QA',    route: '/ask',         icon: 'question_answer' },
    { label: 'Explore',     route: '/explore',     icon: 'hub' },
    { label: 'Build',       route: '/build',       icon: 'tune' },
    { label: 'Ontology',    route: '/ontology',    icon: 'schema' },
    { label: 'Reasoning',   route: '/reasoning',   icon: 'psychology' },
    { label: 'Audit',       route: '/audit',       icon: 'fact_check' },
    { label: 'Fact Sheets', route: '/fact-sheets', icon: 'description' }
  ];

  readonly legacyKeyMap: Record<string, string> = {
    ask: '/ask',
    qa: '/ask',
    sources: '/fact-sheets',
    knowledgeGraph: '/explore',
    build: '/build',
    extraction: '/build',
    ontology: '/ontology',
    grounding: '/grounding',
    graphSimulator: '/graph-simulator'
  };
}

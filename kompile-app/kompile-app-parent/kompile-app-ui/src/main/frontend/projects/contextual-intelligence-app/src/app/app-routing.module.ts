/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

import { NgModule } from '@angular/core';
import { RouterModule, Routes } from '@angular/router';

import { GraphQaPanelComponent } from '@shared/components/graph-qa-panel/graph-qa-panel.component';
import { GroundingConsolePanelComponent } from '@shared/components/grounding-console-panel/grounding-console-panel.component';
import { GraphSimulatorComponent } from '@shared/components/graph-simulator/graph-simulator.component';
import { WorkspacePageComponent } from './components/workspace-page/workspace-page.component';
import { KgraphWorkspaceComponent } from './components/kgraph-workspace/kgraph-workspace.component';
import { FactSheetWorkspaceComponent } from './components/fact-sheet-workspace/fact-sheet-workspace.component';

/**
 * Contextual Intelligence routes — dedicated unified workspace for Ask & Logic QA, Graphs,
 * Portable .kgraph Archives & Fuzzy Types, Extraction & Build Controls, Ontologies, Reasoning & Audit.
 * Deliberately absent: /chat, /crawl, /developer, /agents, /enforcer.
 */
export const routes: Routes = [
  { path: '', redirectTo: 'explore', pathMatch: 'full' },

  // Primary nav tabs
  { path: 'ask',         component: GraphQaPanelComponent,                                 title: 'Contextual Intelligence — Ask & QA' },
  { path: 'explore',     component: WorkspacePageComponent, data: { section: 'explore' },  title: 'Contextual Intelligence — Graphs' },
  { path: 'kgraph',      component: KgraphWorkspaceComponent,                              title: 'Contextual Intelligence — .kgraph & Fuzzy Types' },
  { path: 'build',       component: WorkspacePageComponent, data: { section: 'build' },    title: 'Contextual Intelligence — Build & Extraction' },
  { path: 'ontology',    component: WorkspacePageComponent, data: { section: 'ontology' }, title: 'Contextual Intelligence — Ontologies' },
  { path: 'reasoning',   component: WorkspacePageComponent, data: { section: 'reason' },   title: 'Contextual Intelligence — Reasoning' },
  { path: 'audit',       component: WorkspacePageComponent, data: { section: 'audit' },    title: 'Contextual Intelligence — Audit' },
  { path: 'fact-sheets', component: FactSheetWorkspaceComponent,                           title: 'Contextual Intelligence — Fact Sheets' },

  // Direct deep-link routes (compatible with cross-persona links)
  { path: 'graph',           component: WorkspacePageComponent, data: { section: 'explore' }, title: 'Contextual Intelligence — Graph' },
  { path: 'knowledge-graph', component: WorkspacePageComponent, data: { section: 'explore' }, title: 'Contextual Intelligence — Knowledge Graph' },
  { path: 'grounding',       component: GroundingConsolePanelComponent,                       title: 'Contextual Intelligence — Grounding' },
  { path: 'graph-simulator', component: GraphSimulatorComponent,                              title: 'Contextual Intelligence — Simulator' },
  { path: 'knowledge',       redirectTo: 'fact-sheets', pathMatch: 'full' },

  { path: '**', redirectTo: 'explore' }
];

@NgModule({
  imports: [RouterModule.forRoot(routes, { useHash: true })],
  exports: [RouterModule]
})
export class AppRoutingModule {}

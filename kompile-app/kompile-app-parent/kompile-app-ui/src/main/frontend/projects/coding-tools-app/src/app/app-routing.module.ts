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

import { PrListComponent } from './components/pr-list/pr-list.component';
import { PrDetailComponent } from './components/pr-detail/pr-detail.component';
import { DraftsBrowserComponent } from './components/drafts-browser/drafts-browser.component';
import { DiffIndexExplorerComponent } from './components/diff-index-explorer/diff-index-explorer.component';
import { BuildBrowserComponent } from './components/build-browser/build-browser.component';
import { MilestoneBrowserComponent } from './components/milestone-browser/milestone-browser.component';
import { ScriptRunBrowserComponent } from './components/script-run-browser/script-run-browser.component';
import { GitHistoryComponent } from './components/git-history/git-history.component';
import { CodeExplorerComponent } from './components/code-explorer/code-explorer.component';
import { FileContextPageComponent } from './components/file-context-page/file-context-page.component';
import { GitHubPullsComponent } from './components/github-pulls/github-pulls.component';

/**
 * Coding Tools routes (:8084) — Pull Requests / Conversation Reviews, GitHub pull requests,
 * JGit Drafts, Diff Index Explorer, File Context (file_context MCP), Git History, and Code Index Explorer.
 * Deliberately absent: /chat, /crawl, /developer, /agents, /enforcer.
 */
export const routes: Routes = [
  { path: '', redirectTo: 'reviews', pathMatch: 'full' },

  { path: 'reviews',            component: PrListComponent,            title: 'Coding Tools — Pull Requests' },
  { path: 'reviews/:sessionId', component: PrDetailComponent,          title: 'Coding Tools — Review Conversation' },
  { path: 'github',             component: GitHubPullsComponent,       title: 'Coding Tools — GitHub Pull Requests' },
  { path: 'drafts',             component: DraftsBrowserComponent,     title: 'Coding Tools — Drafts' },
  { path: 'drafts/:draftId',    component: DraftsBrowserComponent,     title: 'Coding Tools — Review Draft' },
  { path: 'diffs',              component: DiffIndexExplorerComponent, title: 'Coding Tools — Diff Index' },
  { path: 'builds',             component: BuildBrowserComponent,      title: 'Coding Tools — Builds' },
  { path: 'milestones',         component: MilestoneBrowserComponent,  title: 'Coding Tools — Test Milestones' },
  { path: 'scripts',            component: ScriptRunBrowserComponent,  title: 'Coding Tools — Script Runs' },
  { path: 'context',            component: FileContextPageComponent,   title: 'Coding Tools — File Context' },
  { path: 'git',                component: GitHistoryComponent,        title: 'Coding Tools — Git History' },
  { path: 'code',               component: CodeExplorerComponent,      title: 'Coding Tools — Code Explorer' },

  { path: '**', redirectTo: 'reviews' }
];

@NgModule({
  imports: [RouterModule.forRoot(routes, { useHash: true })],
  exports: [RouterModule]
})
export class AppRoutingModule {}

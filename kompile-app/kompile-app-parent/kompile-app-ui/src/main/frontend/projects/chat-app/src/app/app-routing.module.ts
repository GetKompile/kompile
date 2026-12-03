/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

import { NgModule } from '@angular/core';
import { RouterModule, Routes } from '@angular/router';

import { UnifiedChatComponent } from './components/unified-chat/unified-chat.component';
import { ProductChatPageComponent } from './components/product-chat/product-chat-page.component';
import { productChatRouteGuard } from './components/product-chat/product-chat-context.service';
import { ChatWorkspaceComponent } from './components/chat-workspace/chat-workspace.component';
import { ProjectPageComponent } from './components/project-page/project-page.component';
import { GraphPageComponent } from './components/graph-page/graph-page.component';
import { ChatSettingsComponent } from './components/settings/chat-settings.component';
import { InsightsPageComponent } from './components/insights-page/insights-page.component';
import { ProcessesPageComponent } from './components/processes-page/processes-page.component';
import { SourcesPageComponent } from './components/sources-page/sources-page.component';
import { FactSheetPageComponent } from '@shared/components/fact-sheet-page/fact-sheet-page.component';

/**
 * Chat app routes — chat, project browsing, fact sheets, read-only graph exploration, and the
 * insights reports on the project's chat sessions: judge verdicts, tool calls, test milestones,
 * crawls and knowledge graphs.
 *
 * Deliberately absent: /data, /developer, /agents, /enforcer and the graph build / reason /
 * audit / ontology surfaces. Those are admin routes and their components are not on this
 * project's classpath, so they cannot be added here by accident. /settings is Chat-owned and
 * configures the independently distributed Model Staging dependency.
 */
// Exported so app-routing.module.spec.ts asserts the real table rather than a copy of it.
export const routes: Routes = [
  // ── Default ─────────────────────────────────────────────────────────────
  { path: '', redirectTo: 'chat', pathMatch: 'full' },

  // ── Primary nav tabs ────────────────────────────────────────────────────
  { path: 'chat',        component: ChatWorkspaceComponent, canActivate: [productChatRouteGuard], title: 'Kompile Chat' },
  { path: 'play',        component: ProductChatPageComponent, canActivate: [productChatRouteGuard], title: 'Elthoria Play' },
  { path: 'workspace',   redirectTo: 'chat', pathMatch: 'full' },
  { path: 'single-chat', component: UnifiedChatComponent, canActivate: [productChatRouteGuard], title: 'Kompile Chat — Single chat' },
  { path: 'project',     component: ProjectPageComponent,  canActivate: [productChatRouteGuard], title: 'Kompile Chat — Project' },
  { path: 'fact-sheets', component: FactSheetPageComponent, canActivate: [productChatRouteGuard], title: 'Kompile Chat — Fact Sheets' },
  { path: 'graph',       component: GraphPageComponent,    canActivate: [productChatRouteGuard], title: 'Kompile Chat — Graph' },
  { path: 'insights',    component: InsightsPageComponent, canActivate: [productChatRouteGuard], title: 'Kompile Chat — Insights' },
  { path: 'processes',   component: ProcessesPageComponent, canActivate: [productChatRouteGuard], title: 'Kompile Chat — Processes & Subagents' },
  { path: 'sources',     component: SourcesPageComponent,  canActivate: [productChatRouteGuard], title: 'Kompile Chat — Sources & Peers' },
  { path: 'settings',    component: ChatSettingsComponent, canActivate: [productChatRouteGuard], title: 'Kompile Chat — Connections' },

  // ── Legacy path redirects ────────────────────────────────────────────────
  { path: 'knowledge', redirectTo: 'fact-sheets', pathMatch: 'full' },

  // ── Wildcard ─────────────────────────────────────────────────────────────
  { path: '**', redirectTo: 'chat' }
];

@NgModule({
  imports: [RouterModule.forRoot(routes, { useHash: true })],
  exports: [RouterModule]
})
export class AppRoutingModule { }

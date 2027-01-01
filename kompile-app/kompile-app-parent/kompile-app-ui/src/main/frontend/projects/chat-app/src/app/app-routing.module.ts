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
import { SharedChatViewComponent } from './components/shared-chat-view/shared-chat-view.component';
import { ProjectPageComponent } from './components/project-page/project-page.component';
import { ChatSettingsComponent } from './components/settings/chat-settings.component';
import { InsightsPageComponent } from './components/insights-page/insights-page.component';
import { ProcessesPageComponent } from './components/processes-page/processes-page.component';
import { SourcesPageComponent } from './components/sources-page/sources-page.component';
import { StoragePageComponent } from './components/storage-page/storage-page.component';
import { ChannelsPageComponent } from './components/channels-page/channels-page.component';
import { IntegrationsPageComponent } from './components/integrations-page/integrations-page.component';
import { EvalsPageComponent } from './components/evals-page/evals-page.component';
import { ModelWorkflowsPageComponent } from './components/model-workflows-page/model-workflows-page.component';

/**
 * Chat app routes — agnostic chat workspace, project browsing, insights, processes, sources,
 * storage, and settings.
 *
 * Deliberately absent: /graph, /fact-sheets, /knowledge-graph, /grounding, /graph-simulator
 * (all graph, ontology, reasoning, logic QA, and fact-sheet UIs live in the dedicated
 * Contextual Intelligence app at :8083; when running, Chat links out to it and renders
 * inline reasoning trails with deep-links).
 */
// Exported so app-routing.module.spec.ts asserts the real table rather than a copy of it.
export const routes: Routes = [
  // ── Default ─────────────────────────────────────────────────────────────
  { path: '', redirectTo: 'chat', pathMatch: 'full' },

  // ── Primary nav tabs ────────────────────────────────────────────────────
  { path: 'chat',              component: ChatWorkspaceComponent, canActivate: [productChatRouteGuard], title: 'Kompile Chat' },
  { path: 'chat/:chatId',      component: ChatWorkspaceComponent, canActivate: [productChatRouteGuard], title: 'Kompile Chat' },
  { path: 'c/:chatId',         redirectTo: 'chat/:chatId', pathMatch: 'full' },
  { path: 'share/:shareId',    component: SharedChatViewComponent, canActivate: [productChatRouteGuard], title: 'Shared Chat — Kompile' },
  { path: 'play',              component: ProductChatPageComponent, canActivate: [productChatRouteGuard], title: 'Elthoria Play' },
  { path: 'workspace',         redirectTo: 'chat', pathMatch: 'full' },
  { path: 'single-chat',       component: UnifiedChatComponent, canActivate: [productChatRouteGuard], title: 'Kompile Chat — Single chat' },
  { path: 'single-chat/:chatId', component: UnifiedChatComponent, canActivate: [productChatRouteGuard], title: 'Kompile Chat — Single chat' },
  { path: 'project',     component: ProjectPageComponent,  canActivate: [productChatRouteGuard], title: 'Kompile Chat — Project' },
  { path: 'insights',    component: InsightsPageComponent, canActivate: [productChatRouteGuard], title: 'Kompile Chat — Insights' },
  { path: 'processes',   component: ProcessesPageComponent, canActivate: [productChatRouteGuard], title: 'Kompile Chat — Processes & Subagents' },
  { path: 'logs',        component: ProcessesPageComponent, canActivate: [productChatRouteGuard], data: { initialTab: 'logs' }, title: 'Kompile Chat — Logs' },
  { path: 'sources',      component: SourcesPageComponent,      canActivate: [productChatRouteGuard], title: 'Kompile Chat — Sources & Peers' },
  { path: 'integrations', component: IntegrationsPageComponent, canActivate: [productChatRouteGuard], title: 'Kompile Chat — Integrations' },
  { path: 'channels',     component: ChannelsPageComponent,     canActivate: [productChatRouteGuard], title: 'Kompile Chat — Channels' },
  { path: 'evals',        component: EvalsPageComponent,        canActivate: [productChatRouteGuard], title: 'Kompile Chat — Built-In Evals' },
  { path: 'models',       component: ModelWorkflowsPageComponent, canActivate: [productChatRouteGuard], title: 'Kompile Chat — Models' },
  { path: 'storage',     component: StoragePageComponent,  canActivate: [productChatRouteGuard], title: 'Kompile Chat — Storage & Disk' },
  { path: 'settings',    component: ChatSettingsComponent, canActivate: [productChatRouteGuard], title: 'Kompile Chat — Connections' },

  // ── Wildcard ─────────────────────────────────────────────────────────────
  { path: '**', redirectTo: 'chat' }
];

@NgModule({
  imports: [RouterModule.forRoot(routes, { useHash: true })],
  exports: [RouterModule]
})
export class AppRoutingModule { }

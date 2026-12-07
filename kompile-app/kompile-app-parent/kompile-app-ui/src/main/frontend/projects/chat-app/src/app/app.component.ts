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
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

import { Component, OnDestroy, OnInit, Optional } from '@angular/core';
import { Router } from '@angular/router';
import { firstValueFrom, Subscription } from 'rxjs';
import { ShellNavItem } from '@shared/components/app-shell/app-shell.component';
import { ConfigService } from '@shared/services/config.service';
import { ProductChatContextService } from './components/product-chat/product-chat-context.service';

/**
 * Chat app root. All chrome lives in the shared AppShellComponent; this supplies the tab bar
 * and the legacy-key routes for the chat persona.
 *
 * The settings gear is Chat-owned: it opens the CLI Session Configuration dialog in place
 * (through the chat view, without leaving it — the chat keeps streaming), with a menu entry
 * for the Model Staging connections page in a new tab.
 */
@Component({
  standalone: false,
  selector: 'app-root',
  template: `
    <p *ngIf="checkingProduct" role="status">Checking chat host…</p>
    <p *ngIf="productError" role="alert">{{ productError }}</p>
    <router-outlet *ngIf="!checkingProduct && productMode && !productError"></router-outlet>
    <app-shell *ngIf="!checkingProduct && !productMode && !productError"
      persona="chat"
      [navItems]="visibleNavItems"
      [legacyKeyMap]="legacyKeyMap"
      [settingsRoute]="'/settings'"
      [settingsClick]="onSettingsClick"
      [showProjectExplorer]="!harnessMode">
    </app-shell>
  `
})
export class AppComponent implements OnInit, OnDestroy {
  checkingProduct = true;
  productMode = false;
  productError = '';
  harnessMode = false;
  contextualIntelligenceUrl: string | null = null;
  private configSub?: Subscription;
  constructor(
    private readonly product: ProductChatContextService,
    private readonly router: Router,
    @Optional() private readonly configService?: ConfigService
  ) {}
  async ngOnInit(): Promise<void> {
    if (this.configService) {
      this.configSub = this.configService.config$.subscribe(cfg => {
        this.harnessMode = cfg.mode === 'harness';
        this.contextualIntelligenceUrl = cfg.contextualIntelligenceRunning && cfg.contextualIntelligenceUrl
          ? cfg.contextualIntelligenceUrl
          : null;
      });
    }
    const configReady = this.configService?.configLoaded$
      ? firstValueFrom(this.configService.configLoaded$).then(cfg => {
          this.harnessMode = cfg.mode === 'harness';
          this.contextualIntelligenceUrl = cfg.contextualIntelligenceRunning && cfg.contextualIntelligenceUrl
            ? cfg.contextualIntelligenceUrl
            : null;
        }).catch(() => undefined)
      : Promise.resolve();
    try {
      const [descriptor] = await Promise.all([this.product.load(), configReady]);
      this.productMode = !!descriptor;
      if (this.productMode) await this.router.navigateByUrl('/play', { replaceUrl: true });
    } catch {
      this.productError = 'Cannot establish the managed chat profile. No generic workspace was opened.';
    } finally { this.checkingProduct = false; }
  }
  ngOnDestroy(): void {
    this.configSub?.unsubscribe();
  }

  readonly navItems: ShellNavItem[] = [
    { label: 'Chat',                  shortLabel: 'Chat',      icon: 'chat_bubble_outline', route: '/chat',      exact: true },
    { label: 'Project',               shortLabel: 'Project',   icon: 'folder',              route: '/project' },
    { label: 'Dashboard & Cost',      shortLabel: 'Cost',      icon: 'insights',            route: '/insights' },
    { label: 'Processes & Subagents', shortLabel: 'Processes', icon: 'memory',              route: '/processes' },
    { label: 'Sources & Peers',       shortLabel: 'Sources',   icon: 'devices',             route: '/sources' },
    { label: 'Storage & Disk',        shortLabel: 'Storage',   icon: 'storage',             route: '/storage' }
  ];

  private readonly harnessNavRoutes = new Set(['/chat', '/insights', '/processes', '/sources', '/storage']);

  get visibleNavItems(): ShellNavItem[] {
    const base = this.harnessMode
      ? this.navItems.filter(item => this.harnessNavRoutes.has(item.route))
      : this.navItems;
    if (!this.contextualIntelligenceUrl) {
      return base;
    }
    return [
      ...base,
      {
        label: 'Contextual Intelligence',
        shortLabel: 'Graphs',
        icon: 'hub',
        route: '',
        externalUrl: this.contextualIntelligenceUrl
      }
    ];
  }

  /**
   * Tab keys emitted by IndexStatusBannerComponent and ProjectExplorerComponent, mapped to this
   * app's routes. Admin-only and Contextual-Intelligence-owned keys ('developer', 'kclaw',
   * 'enforcer', 'archiveAssembly', 'sources') are absent on purpose.
   */
  readonly legacyKeyMap: Record<string, string> = {
    unifiedChat: '/chat',
    project:     '/project'
  };

  /**
   * Header gear → the chat view's Session Configuration dialog, in place. The chat view
   * registers its opener under this window key while alive. Falls back to a new tab only
   * when the chat view is not mounted — never an in-place navigation, which would tear
   * down the chat stream.
   */
  readonly onSettingsClick = () => {
    const open = (window as any).__kompileOpenSessionConfig as (() => void) | undefined;
    if (open) {
      open();
      return;
    }
    const base = window.location.origin + window.location.pathname;
    window.open(`${base}#/settings`, '_blank', 'noopener');
  };
}

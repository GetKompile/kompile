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
import { MatSnackBar } from '@angular/material/snack-bar';
import { NavigationEnd, Router } from '@angular/router';
import { firstValueFrom, Subscription } from 'rxjs';
import { ShellNavItem } from '@shared/components/app-shell/app-shell.component';
import { ConfigService } from '@shared/services/config.service';
import { ProductChatContextService, productAllowsRoute } from './components/product-chat/product-chat-context.service';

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
    <div *ngIf="!checkingProduct && (productMode || embedMode || publicShareMode) && !productError" class="embed-chat-root">
      <router-outlet></router-outlet>
    </div>
    <app-shell *ngIf="!checkingProduct && !productMode && !embedMode && !publicShareMode && !productError"
      persona="chat"
      [navItems]="visibleNavItems"
      [legacyKeyMap]="legacyKeyMap"
      [settingsRoute]="'/settings'"
      [settingsClick]="onSettingsClick"
      [showProjectExplorer]="!harnessMode">
    </app-shell>
  `,
  styles: [`
    .embed-chat-root {
      height: 100vh;
      width: 100%;
      display: flex;
      flex-direction: column;
      overflow: hidden;
    }
  `]
})
export class AppComponent implements OnInit, OnDestroy {
  checkingProduct = true;
  productMode = false;
  embedMode = AppComponent.detectEmbedMode();
  publicShareMode = AppComponent.detectPublicShareRoute();
  productError = '';
  harnessMode = false;
  contextualIntelligenceInstalled = false;
  contextualIntelligenceUrl: string | null = null;
  codingToolsInstalled = false;
  codingToolsUrl: string | null = null;
  kourierInstalled = false;
  kourierUrl: string | null = null;
  launchingCi = false;
  launchingCodingTools = false;
  launchingKourier = false;
  private configSub?: Subscription;
  private routerSub?: Subscription;
  constructor(
    private readonly product: ProductChatContextService,
    private readonly router: Router,
    @Optional() private readonly configService?: ConfigService,
    @Optional() private readonly snackBar?: MatSnackBar
  ) {}

  get showStartCiPill(): boolean {
    return this.harnessMode && this.contextualIntelligenceInstalled && !this.contextualIntelligenceUrl;
  }

  get showStartCodingToolsPill(): boolean {
    return this.harnessMode && this.codingToolsInstalled && !this.codingToolsUrl;
  }

  get showStartKourierPill(): boolean {
    return this.harnessMode && this.kourierInstalled && !this.kourierUrl;
  }

  async ngOnInit(): Promise<void> {
    this.embedMode = AppComponent.detectEmbedMode();
    this.publicShareMode = AppComponent.detectPublicShareRoute(this.router?.url);
    if (this.router?.events) {
      this.routerSub = this.router.events.subscribe(evt => {
        if (evt instanceof NavigationEnd) {
          this.publicShareMode = AppComponent.detectPublicShareRoute(evt.urlAfterRedirects || evt.url);
        }
      });
    }
    AppComponent.applyInitialEmbedTheme();
    const applyConfig = (cfg: {
      mode?: string;
      contextualIntelligenceInstalled?: boolean;
      contextualIntelligenceRunning?: boolean;
      contextualIntelligenceUrl?: string;
      codingToolsInstalled?: boolean;
      codingToolsRunning?: boolean;
      codingToolsUrl?: string;
      kourierInstalled?: boolean;
      kourierRunning?: boolean;
      kourierUrl?: string;
    }) => {
      const nextHarness = cfg.mode === 'harness';
      const nextCiInstalled = Boolean(cfg.contextualIntelligenceInstalled);
      const nextCi = cfg.contextualIntelligenceRunning && cfg.contextualIntelligenceUrl
        ? cfg.contextualIntelligenceUrl
        : null;
      const nextCtInstalled = Boolean(cfg.codingToolsInstalled);
      const nextCt = cfg.codingToolsRunning && cfg.codingToolsUrl
        ? cfg.codingToolsUrl
        : null;
      const nextKourierInstalled = Boolean(cfg.kourierInstalled);
      const nextKourier = cfg.kourierRunning && cfg.kourierUrl
        ? cfg.kourierUrl
        : null;
      this.contextualIntelligenceInstalled = nextCiInstalled;
      this.codingToolsInstalled = nextCtInstalled;
      this.kourierInstalled = nextKourierInstalled;
      if (nextHarness !== this.harnessMode
          || nextCi !== this.contextualIntelligenceUrl
          || nextCt !== this.codingToolsUrl
          || nextKourier !== this.kourierUrl) {
        this.harnessMode = nextHarness;
        this.contextualIntelligenceUrl = nextCi;
        this.codingToolsUrl = nextCt;
        this.kourierUrl = nextKourier;
        this.rebuildNavItems();
      }
    };
    if (this.configService) {
      this.configSub = this.configService.config$.subscribe(cfg => applyConfig(cfg));
    }
    const configReady = this.configService?.configLoaded$
      ? firstValueFrom(this.configService.configLoaded$).then(cfg => applyConfig(cfg)).catch(() => undefined)
      : Promise.resolve();
    try {
      const [descriptor] = await Promise.all([this.product.load(), configReady]);
      this.productMode = !!descriptor;
      // A product opens only /play plus generic routes its installed policy enables
      // (for example #/channels in its own tab); every other hash lands on /play.
      const requested = (window.location.hash || '').replace(/^#\/?/, '').split(/[/?]/)[0];
      if (descriptor && !(requested !== 'play' && productAllowsRoute(descriptor, requested))) {
        await this.router.navigateByUrl('/play', { replaceUrl: true });
      }
    } catch {
      this.productError = 'Cannot establish the managed chat profile. No generic workspace was opened.';
    } finally { this.checkingProduct = false; }
  }
  ngOnDestroy(): void {
    this.configSub?.unsubscribe();
    this.routerSub?.unsubscribe();
  }

  private static detectPublicShareRoute(routerUrl?: string): boolean {
    if (routerUrl && /^\/share\//i.test(routerUrl)) {
      return true;
    }
    if (typeof window === 'undefined' || !window.location) {
      return false;
    }
    const hash = (window.location.hash || '').replace(/^#/, '');
    const path = window.location.pathname || '';
    return /^\/share\//i.test(hash) || /^\/share\//i.test(path);
  }

  readonly navItems: ShellNavItem[] = [
    { label: 'Chat',                  shortLabel: 'Chat',      icon: 'chat_bubble_outline', route: '/chat',      exact: true },
    { label: 'Project',               shortLabel: 'Project',   icon: 'folder',              route: '/project' },
    { label: 'Dashboard & Cost',      shortLabel: 'Cost',      icon: 'insights',            route: '/insights',  queryParams: { topic: 'cost' } },
    { label: 'Processes & Subagents', shortLabel: 'Processes', icon: 'memory',              route: '/processes' },
    { label: 'Logs',                  shortLabel: 'Logs',      icon: 'article',             route: '/logs' },
    { label: 'Sources & Peers',       shortLabel: 'Sources',      icon: 'devices',             route: '/sources' },
    { label: 'Integrations',          shortLabel: 'Integrations', icon: 'extension',           route: '/integrations' },
    { label: 'Channels',              shortLabel: 'Channels',     icon: 'forum',               route: '/channels' },
    { label: 'Built-In Evals',        shortLabel: 'Evals',        icon: 'science',             route: '/evals' },
    { label: 'Models',                shortLabel: 'Models',       icon: 'model_training',      route: '/models' },
    { label: 'Storage & Disk',        shortLabel: 'Storage',      icon: 'storage',             route: '/storage' }
  ];

  private readonly harnessNavRoutes = new Set(['/chat', '/insights', '/processes', '/logs', '/sources', '/integrations', '/channels', '/evals', '/models', '/storage']);
  visibleNavItems: ShellNavItem[] = this.navItems;

  private rebuildNavItems(): void {
    const base = this.harnessMode
      ? this.navItems.filter(item => this.harnessNavRoutes.has(item.route))
      : this.navItems;
    const extras: ShellNavItem[] = [];
    if (this.codingToolsUrl) {
      extras.push({
        label: 'Coding Tools',
        shortLabel: 'Code',
        icon: 'difference',
        route: '',
        externalUrl: this.codingToolsUrl
      });
    }
    if (this.contextualIntelligenceUrl) {
      extras.push({
        label: 'Contextual Intelligence',
        shortLabel: 'Graphs',
        icon: 'hub',
        route: '',
        externalUrl: this.contextualIntelligenceUrl
      });
    }
    if (this.kourierUrl) {
      extras.push({
        label: 'Kourier',
        shortLabel: 'Kourier',
        icon: 'inbox',
        route: '',
        externalUrl: this.kourierUrl
      });
    }
    this.visibleNavItems = extras.length ? [...base, ...extras] : base;
  }

  startCompanion(module: 'contextual-intelligence' | 'coding-tools' | 'kourier'): void {
    if (!this.configService) {
      return;
    }
    const isCi = module === 'contextual-intelligence';
    const isKourier = module === 'kourier';
    const label = isCi ? 'Contextual Intelligence' : (isKourier ? 'Kourier' : 'Coding Tools');
    if (isCi) {
      if (this.launchingCi) return;
      this.launchingCi = true;
    } else if (isKourier) {
      if (this.launchingKourier) return;
      this.launchingKourier = true;
    } else {
      if (this.launchingCodingTools) return;
      this.launchingCodingTools = true;
    }
    this.configService.launchCompanion(module).subscribe({
      next: res => {
        if (isCi) this.launchingCi = false;
        else if (isKourier) this.launchingKourier = false;
        else this.launchingCodingTools = false;
        if (res?.ok && res.url) {
          this.snackBar?.open(
            res.started ? `${label} started at ${res.url}` : `${label} is running at ${res.url}`,
            'Open',
            { duration: 4000 }
          );
          if (typeof window !== 'undefined' && typeof window.open === 'function') {
            window.open(res.url, '_blank', 'noopener');
          }
        } else {
          this.snackBar?.open(res?.error || `Could not start ${label}`, 'Dismiss', { duration: 6000 });
        }
      },
      error: err => {
        if (isCi) this.launchingCi = false;
        else if (isKourier) this.launchingKourier = false;
        else this.launchingCodingTools = false;
        const msg = err?.error?.error || err?.message || `Could not start ${label}`;
        this.snackBar?.open(msg, 'Dismiss', { duration: 6000 });
      }
    });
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

  private static readEmbedQueryParams(): URLSearchParams {
    if (typeof window === 'undefined' || !window.location) {
      return new URLSearchParams();
    }
    const merged = new URLSearchParams(window.location.search || '');
    const hash = window.location.hash || '';
    const qIdx = hash.indexOf('?');
    if (qIdx >= 0) {
      const hashParams = new URLSearchParams(hash.slice(qIdx + 1));
      hashParams.forEach((v, k) => merged.set(k, v));
    }
    return merged;
  }

  private static detectEmbedMode(): boolean {
    const raw = AppComponent.readEmbedQueryParams().get('embed');
    return raw === '1' || raw === 'true';
  }

  private static applyInitialEmbedTheme(): void {
    const theme = AppComponent.readEmbedQueryParams().get('theme');
    if (typeof document !== 'undefined' && document.body && (theme === 'dark' || theme === 'light')) {
      document.body.classList.toggle('dark-theme', theme === 'dark');
    }
  }
}

/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

import { Injectable, OnDestroy, Optional } from '@angular/core';
import { HttpClient, HttpContext } from '@angular/common/http';
import { MatSnackBar } from '@angular/material/snack-bar';
import { BehaviorSubject, Observable, of, Subscription } from 'rxjs';
import { catchError, finalize, map, tap } from 'rxjs/operators';
import { environment } from '../../environments/environment';
import { SKIP_ERROR_SNACKBAR } from './http-error.interceptor';
import { AppConfig, ConfigService } from './config.service';
import { siblingUrlForBrowser } from './service-endpoint-routing';

export type KompileAppId =
  | 'chat-harness'
  | 'contextual-intelligence'
  | 'coding-tools'
  | 'kourier'
  | 'crawl-manager'
  | 'model-staging';

export interface AppPeerStatus {
  appId: KompileAppId | string;
  displayName: string;
  shortLabel: string;
  icon: string;
  installed: boolean;
  running: boolean;
  self: boolean;
  launchable: boolean;
  url: string;
  source: string;
  deepLinks: Record<string, string>;
  installHint: string;
}

export interface InteropTopology {
  selfAppId: string;
  harnessMcpAvailable: boolean;
  peers: AppPeerStatus[];
  routes: Record<string, string>;
}

export interface AppLaunchResult {
  ok: boolean;
  started: boolean;
  appId: string;
  url: string;
  deepLinks: Record<string, string>;
  error?: string | null;
}

export interface OpenAppOptions {
  /** Named deep-link key from peer.deepLinks (e.g. 'settings', 'sources', 'fact-sheets', 'diffs'). */
  deepLink?: string;
  /** Explicit hash route path (e.g. '/settings', '/fact-sheets'). Takes precedence over deepLink. */
  route?: string;
  /** Query parameters appended to the hash route. */
  queryParams?: Record<string, string | number | boolean | null | undefined>;
  /** Launch the target app automatically if it is installed but stopped (default: true). */
  autoLaunch?: boolean;
}

/**
 * Unified cross-application interop service shared by the Web Harness and every standalone
 * Kompile SPA.
 *
 * - Fetches `/api/interop/topology` (gracefully falling back to `ConfigService.config$`
 *   against older servers).
 * - Quietly refreshes topology when the browser window regains focus (15s cooldown) so
 *   newly started or stopped companion surfaces appear automatically without reloading.
 * - Provides symmetric `launchApp(...)` and `openApp(...)` with deep-link + query-param
 *   handoff across all Kompile surfaces.
 */
@Injectable({
  providedIn: 'root'
})
export class AppInteropService implements OnDestroy {
  private static readonly FOCUS_REFRESH_COOLDOWN_MS = 15_000;

  private readonly topologySubject = new BehaviorSubject<InteropTopology | null>(null);
  private readonly launchingSubject = new BehaviorSubject<ReadonlySet<string>>(new Set());

  readonly topology$ = this.topologySubject.asObservable();
  readonly launchingApps$ = this.launchingSubject.asObservable();

  private lastFetchAtMs = 0;
  private focusHandler?: () => void;
  private configSub?: Subscription;
  private loadedFromInteropEndpoint = false;

  constructor(
    private readonly http: HttpClient,
    @Optional() private readonly configService?: ConfigService,
    @Optional() private readonly snackBar?: MatSnackBar
  ) {
    if (this.configService) {
      this.configSub = this.configService.config$.subscribe(cfg => {
        if (!this.loadedFromInteropEndpoint && cfg) {
          this.topologySubject.next(AppInteropService.synthesizeFromConfig(cfg));
        }
      });
    }
    this.refreshTopology(true);
    this.installFocusRefresh();
  }

  ngOnDestroy(): void {
    this.configSub?.unsubscribe();
    if (this.focusHandler && typeof window !== 'undefined') {
      window.removeEventListener('focus', this.focusHandler);
    }
  }

  get currentTopology(): InteropTopology | null {
    return this.topologySubject.getValue();
  }

  getPeer(appId: KompileAppId | string): AppPeerStatus | undefined {
    return this.currentTopology?.peers?.find(p => p.appId === appId);
  }

  isLaunching(appId: string): boolean {
    return this.launchingSubject.getValue().has(appId);
  }

  /**
   * Re-fetches `/api/interop/topology` from the hosting backend.
   */
  refreshTopology(force = false): void {
    const now = Date.now();
    if (!force && now - this.lastFetchAtMs < AppInteropService.FOCUS_REFRESH_COOLDOWN_MS) {
      return;
    }
    this.lastFetchAtMs = now;
    this.http
      .get<InteropTopology>(`${environment.apiUrl}/interop/topology`, {
        context: new HttpContext().set(SKIP_ERROR_SNACKBAR, true)
      })
      .pipe(
        catchError(() => of(null))
      )
      .subscribe(topo => {
        if (topo && Array.isArray(topo.peers)) {
          this.loadedFromInteropEndpoint = true;
          this.topologySubject.next({ ...topo, peers: topo.peers.map(p => AppInteropService.linksForBrowser(p)) });
        }
      });
  }

  /**
   * Idempotently starts an installed peer surface via `POST /api/interop/apps/{appId}/launch`
   * and immediately patches `topology$` with its live URL and deep links.
   */
  launchApp(appId: KompileAppId): Observable<AppLaunchResult> {
    this.setLaunching(appId, true);
    return this.http
      .post<AppLaunchResult>(`${environment.apiUrl}/interop/apps/${encodeURIComponent(appId)}/launch`, {}, {
        context: new HttpContext().set(SKIP_ERROR_SNACKBAR, true)
      })
      .pipe(
        map(res => (res?.url ? AppInteropService.linksForBrowser(res) : res)),
        tap(res => {
          if (res?.ok && res.url) {
            this.patchPeerRunning(appId, res.url, res.deepLinks || {});
            this.configService?.loadConfig();
          }
        }),
        catchError(err => {
          const msg = err?.error?.error || err?.message || `Could not start ${appId}`;
          return of<AppLaunchResult>({
            ok: false,
            started: false,
            appId,
            url: '',
            deepLinks: {},
            error: msg
          });
        }),
        finalize(() => this.setLaunching(appId, false))
      );
  }

  /**
   * Opens a peer Kompile application (optionally targeting a specific route/deepLink + queryParams).
   * If the peer is installed but not yet running and `autoLaunch !== false`, launches it first,
   * updates topology immediately, and then opens the target URL in a new tab.
   */
  openApp(appId: KompileAppId, options?: OpenAppOptions): Observable<AppLaunchResult> {
    const peer = this.getPeer(appId);
    const autoLaunch = options?.autoLaunch !== false;

    if (peer?.running && peer.url) {
      const targetUrl = AppInteropService.buildTargetUrl(peer.url, peer.deepLinks, options, appId);
      this.openExternal(targetUrl);
      return of({
        ok: true,
        started: false,
        appId,
        url: targetUrl,
        deepLinks: peer.deepLinks || {}
      });
    }

    if (peer && !peer.installed && !peer.self) {
      const hint = peer.installHint
        ? `${peer.displayName} is not installed. Run: ${peer.installHint}`
        : `${peer.displayName} is not installed.`;
      this.snackBar?.open(hint, 'Dismiss', { duration: 6000 });
      return of({ ok: false, started: false, appId, url: '', deepLinks: {}, error: hint });
    }

    if (!autoLaunch) {
      const msg = `${peer?.displayName || appId} is not currently running.`;
      this.snackBar?.open(msg, 'Dismiss', { duration: 4000 });
      return of({ ok: false, started: false, appId, url: '', deepLinks: {}, error: msg });
    }

    const label = peer?.displayName || appId;
    return this.launchApp(appId).pipe(
      map(res => {
        if (res.ok && res.url) {
          const targetUrl = AppInteropService.buildTargetUrl(res.url, res.deepLinks, options, appId);
          this.openExternal(targetUrl);
          this.snackBar?.open(
            res.started ? `${label} started at ${res.url}` : `${label} is live at ${res.url}`,
            'OK',
            { duration: 3500 }
          );
          return { ...res, url: targetUrl };
        }
        this.snackBar?.open(res.error || `Could not start ${label}`, 'Dismiss', { duration: 6000 });
        return res;
      })
    );
  }

  static buildTargetUrl(
    baseUrl: string,
    deepLinks: Record<string, string> | undefined,
    options?: OpenAppOptions,
    appId?: KompileAppId | string
  ): string {
    const normalized = (baseUrl || '').replace(/\/+$/, '');
    const homeLink = deepLinks?.['home'] || '';
    const usesPathRouting = appId === 'model-staging'
      || (Boolean(homeLink) && !homeLink.includes('/#/'));

    let url = normalized;
    if (options?.route) {
      const cleanRoute = options.route.startsWith('/') ? options.route : `/${options.route}`;
      url = usesPathRouting ? `${normalized}${cleanRoute}` : `${normalized}/#${cleanRoute}`;
    } else if (options?.deepLink && deepLinks?.[options.deepLink]) {
      url = deepLinks[options.deepLink];
    } else if (homeLink) {
      url = homeLink;
    }

    if (options?.queryParams) {
      const params = new URLSearchParams();
      for (const [k, v] of Object.entries(options.queryParams)) {
        if (v !== null && v !== undefined && `${v}` !== '') {
          params.set(k, String(v));
        }
      }
      const qs = params.toString();
      if (qs) {
        url += (url.includes('?') ? '&' : '?') + qs;
      }
    }
    return url;
  }

  /**
   * The backend reports a peer by loopback URL, which only works in a browser on the Kompile
   * host. Address its links by the name this page was opened under.
   */
  private static linksForBrowser<T extends { url: string; deepLinks?: Record<string, string> }>(peer: T): T {
    const next = { ...peer } as { url: string; deepLinks?: Record<string, string> };
    if (peer.url) {
      next.url = siblingUrlForBrowser(peer.url);
    }
    if (peer.deepLinks) {
      const deepLinks: Record<string, string> = {};
      for (const [key, link] of Object.entries(peer.deepLinks)) {
        deepLinks[key] = siblingUrlForBrowser(link);
      }
      next.deepLinks = deepLinks;
    }
    return next as T;
  }

  private openExternal(url: string): void {
    const resolved = url ? siblingUrlForBrowser(url) : '';
    if (resolved && typeof window !== 'undefined' && typeof window.open === 'function') {
      window.open(resolved, '_blank', 'noopener');
    }
  }

  private setLaunching(appId: string, active: boolean): void {
    const next = new Set(this.launchingSubject.getValue());
    if (active) {
      next.add(appId);
    } else {
      next.delete(appId);
    }
    this.launchingSubject.next(next);
  }

  private patchPeerRunning(appId: string, url: string, deepLinks: Record<string, string>): void {
    const current = this.topologySubject.getValue();
    if (!current) {
      return;
    }
    const normalized = url.replace(/\/+$/, '');
    const peers = current.peers.map(p =>
      p.appId === appId
        ? {
            ...p,
            installed: true,
            running: true,
            launchable: false,
            url: normalized,
            deepLinks: Object.keys(deepLinks).length > 0 ? deepLinks : p.deepLinks,
            installHint: ''
          }
        : p
    );
    this.topologySubject.next({ ...current, peers });
  }

  private installFocusRefresh(): void {
    if (typeof window === 'undefined' || typeof window.addEventListener !== 'function') {
      return;
    }
    this.focusHandler = () => this.refreshTopology(false);
    window.addEventListener('focus', this.focusHandler);
  }

  /**
   * Synthesizes an {@link InteropTopology} from legacy `/api/config` fields when connected
   * to a backend that has not yet mounted `/api/interop/topology`.
   */
  private static synthesizeFromConfig(cfg: AppConfig): InteropTopology {
    const mode = cfg.mode || '';
    const selfAppId =
      mode === 'harness'
        ? 'chat-harness'
        : mode === 'contextual-intelligence'
          ? 'contextual-intelligence'
          : mode === 'coding-tools'
            ? 'coding-tools'
            : mode === 'kourier'
              ? 'kourier'
              : 'unknown';

    const peers: AppPeerStatus[] = [
      {
        appId: 'chat-harness',
        displayName: 'Web Harness',
        shortLabel: 'Chat',
        icon: 'chat_bubble_outline',
        installed: selfAppId === 'chat-harness' || Boolean(cfg.chatHarnessInstalled || cfg.chatRunning),
        running: selfAppId === 'chat-harness' || Boolean(cfg.chatRunning && cfg.chatUrl),
        self: selfAppId === 'chat-harness',
        launchable: selfAppId !== 'chat-harness' && Boolean(cfg.chatHarnessInstalled) && !cfg.chatRunning,
        url: selfAppId === 'chat-harness' ? '' : (cfg.chatUrl || ''),
        source: cfg.chatRunning ? 'CONFIG_FALLBACK' : 'NONE',
        deepLinks: cfg.chatRunning && cfg.chatUrl
          ? {
              home: `${cfg.chatUrl}/#/chat`,
              chat: `${cfg.chatUrl}/#/chat`,
              settings: cfg.chatSettingsUrl || `${cfg.chatUrl}/#/settings`,
              sources: cfg.chatSourcesUrl || `${cfg.chatUrl}/#/sources`
            }
          : {},
        installHint: cfg.chatRunning ? '' : 'kompile chat --web'
      },
      {
        appId: 'contextual-intelligence',
        displayName: 'Contextual Intelligence',
        shortLabel: 'Graphs',
        icon: 'hub',
        installed: selfAppId === 'contextual-intelligence' || Boolean(cfg.contextualIntelligenceInstalled),
        running: selfAppId === 'contextual-intelligence' || Boolean(cfg.contextualIntelligenceRunning && cfg.contextualIntelligenceUrl),
        self: selfAppId === 'contextual-intelligence',
        launchable: selfAppId !== 'contextual-intelligence' && Boolean(cfg.contextualIntelligenceInstalled) && !cfg.contextualIntelligenceRunning,
        url: selfAppId === 'contextual-intelligence' ? '' : (cfg.contextualIntelligenceUrl || ''),
        source: cfg.contextualIntelligenceRunning ? 'CONFIG_FALLBACK' : 'NONE',
        deepLinks: cfg.contextualIntelligenceRunning && cfg.contextualIntelligenceUrl
          ? {
              home: `${cfg.contextualIntelligenceUrl}/#/kgraph`,
              kgraph: `${cfg.contextualIntelligenceUrl}/#/kgraph`,
              'fact-sheets': `${cfg.contextualIntelligenceUrl}/#/fact-sheets`,
              ask: `${cfg.contextualIntelligenceUrl}/#/ask`,
              ontology: `${cfg.contextualIntelligenceUrl}/#/ontology`
            }
          : {},
        installHint: cfg.contextualIntelligenceRunning ? '' : 'kompile web --app contextual-intelligence'
      },
      {
        appId: 'coding-tools',
        displayName: 'Coding Tools',
        shortLabel: 'Code',
        icon: 'difference',
        installed: selfAppId === 'coding-tools' || Boolean(cfg.codingToolsInstalled),
        running: selfAppId === 'coding-tools' || Boolean(cfg.codingToolsRunning && cfg.codingToolsUrl),
        self: selfAppId === 'coding-tools',
        launchable: selfAppId !== 'coding-tools' && Boolean(cfg.codingToolsInstalled) && !cfg.codingToolsRunning,
        url: selfAppId === 'coding-tools' ? '' : (cfg.codingToolsUrl || ''),
        source: cfg.codingToolsRunning ? 'CONFIG_FALLBACK' : 'NONE',
        deepLinks: cfg.codingToolsRunning && cfg.codingToolsUrl
          ? {
              home: `${cfg.codingToolsUrl}/#/diffs`,
              diffs: `${cfg.codingToolsUrl}/#/diffs`,
              builds: `${cfg.codingToolsUrl}/#/builds`,
              milestones: `${cfg.codingToolsUrl}/#/milestones`,
              scripts: `${cfg.codingToolsUrl}/#/scripts`
            }
          : {},
        installHint: cfg.codingToolsRunning ? '' : 'kompile web --app coding-tools'
      },
      {
        appId: 'kourier',
        displayName: 'Kourier',
        shortLabel: 'Kourier',
        icon: 'inbox',
        installed: selfAppId === 'kourier' || Boolean(cfg.kourierInstalled),
        running: selfAppId === 'kourier' || Boolean(cfg.kourierRunning && cfg.kourierUrl),
        self: selfAppId === 'kourier',
        launchable: selfAppId !== 'kourier' && Boolean(cfg.kourierInstalled) && !cfg.kourierRunning,
        url: selfAppId === 'kourier' ? '' : (cfg.kourierUrl || ''),
        source: cfg.kourierRunning ? 'CONFIG_FALLBACK' : 'NONE',
        deepLinks: cfg.kourierRunning && cfg.kourierUrl
          ? {
              home: `${cfg.kourierUrl}/#/inbox`,
              inbox: `${cfg.kourierUrl}/#/inbox`,
              calendar: `${cfg.kourierUrl}/#/calendar`,
              schedules: `${cfg.kourierUrl}/#/schedules`
            }
          : {},
        installHint: cfg.kourierRunning ? '' : 'kompile web --app kourier'
      }
    ];

    return {
      selfAppId,
      harnessMcpAvailable: false,
      peers: peers.map(p => AppInteropService.linksForBrowser(p)),
      routes: {}
    };
  }
}

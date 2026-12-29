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
import { HttpClient } from '@angular/common/http';
import { MatSnackBar } from '@angular/material/snack-bar';
import { BehaviorSubject, Observable, of } from 'rxjs';
import { catchError, finalize, map, tap } from 'rxjs/operators';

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
  deepLink?: string;
  route?: string;
  queryParams?: Record<string, string | number | boolean | null | undefined>;
  autoLaunch?: boolean;
}

/**
 * Cross-application interop service for Kompile Model Staging (:8090).
 *
 * Talks to `/api/interop/topology` and `POST /api/interop/apps/{appId}/launch` via
 * Angular `HttpClient` so `StagingSecurityInterceptor` automatically attaches
 * `X-Kompile-Staging-Request: 1` (and `X-Kompile-Staging-Token` in LAN mode).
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

  constructor(
    private readonly http: HttpClient,
    @Optional() private readonly snackBar?: MatSnackBar
  ) {
    this.refreshTopology(true);
    this.installFocusRefresh();
  }

  ngOnDestroy(): void {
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

  refreshTopology(force = false): void {
    const now = Date.now();
    if (!force && now - this.lastFetchAtMs < AppInteropService.FOCUS_REFRESH_COOLDOWN_MS) {
      return;
    }
    this.lastFetchAtMs = now;
    this.http
      .get<InteropTopology>('/api/interop/topology')
      .pipe(catchError(() => of(null)))
      .subscribe(topo => {
        if (topo && Array.isArray(topo.peers)) {
          this.topologySubject.next({
            ...topo,
            peers: topo.peers.map(p => AppInteropService.linksForBrowser(p))
          });
        }
      });
  }

  launchApp(appId: KompileAppId): Observable<AppLaunchResult> {
    this.setLaunching(appId, true);
    return this.http
      .post<AppLaunchResult>(`/api/interop/apps/${encodeURIComponent(appId)}/launch`, {})
      .pipe(
        map(res => (res?.url ? AppInteropService.linksForBrowser(res) : res)),
        tap(res => {
          if (res?.ok && res.url) {
            this.patchPeerRunning(appId, res.url, res.deepLinks || {});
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

  openApp(appId: KompileAppId, options?: OpenAppOptions): Observable<AppLaunchResult> {
    const peer = this.getPeer(appId);
    const autoLaunch = options?.autoLaunch !== false;

    if (peer?.running && peer.url) {
      const targetUrl = AppInteropService.buildTargetUrl(peer.url, peer.deepLinks, options, appId);
      this.openExternal(targetUrl);
      return of({ ok: true, started: false, appId, url: targetUrl, deepLinks: peer.deepLinks || {} });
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

  private static siblingUrlForBrowser(raw: string): string {
    if (!raw || typeof window === 'undefined' || !window.location?.hostname) {
      return raw;
    }
    try {
      const target = new URL(raw);
      const host = target.hostname.toLowerCase().replace(/^\[(.*)\]$/, '$1');
      const isLoopback = host === 'localhost' || host === '::1' || /^127(\.\d{1,3}){3}$/.test(host);
      if (!isLoopback || target.hostname.toLowerCase() === window.location.hostname.toLowerCase()) {
        return raw;
      }
      target.hostname = window.location.hostname;
      if (window.location.protocol === 'https:' && target.protocol === 'http:') {
        const port = target.port || '80';
        target.protocol = 'https:';
        target.port = port;
      }
      return target.href.replace(/\/+$/, '');
    } catch {
      return raw;
    }
  }

  private static linksForBrowser<T extends { url: string; deepLinks?: Record<string, string> }>(peer: T): T {
    const next = { ...peer } as { url: string; deepLinks?: Record<string, string> };
    if (peer.url) {
      next.url = AppInteropService.siblingUrlForBrowser(peer.url);
    }
    if (peer.deepLinks) {
      const deepLinks: Record<string, string> = {};
      for (const [key, link] of Object.entries(peer.deepLinks)) {
        deepLinks[key] = AppInteropService.siblingUrlForBrowser(link);
      }
      next.deepLinks = deepLinks;
    }
    return next as T;
  }

  private openExternal(url: string): void {
    const resolved = url ? AppInteropService.siblingUrlForBrowser(url) : '';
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
}

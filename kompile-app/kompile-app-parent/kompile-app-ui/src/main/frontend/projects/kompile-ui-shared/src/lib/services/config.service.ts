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

import { Injectable } from '@angular/core';
import { HttpClient, HttpContext } from '@angular/common/http';
import { BehaviorSubject, Observable, ReplaySubject, of } from 'rxjs';
import { catchError, map, tap } from 'rxjs/operators';
import { environment } from '../../environments/environment';
import { backendUrl } from './base.service';
import { SKIP_ERROR_SNACKBAR } from './http-error.interceptor';
import { siblingUrlFieldsForBrowser } from './service-endpoint-routing';

/**
 * Fields in which the backend names a sibling app. It reports them by loopback URL, which only
 * works in a browser on the Kompile host, so they are re-addressed to the name this page was
 * opened under before anything links to them.
 */
const SIBLING_URL_FIELDS = [
  'chatUrl', 'chatSettingsUrl', 'chatSourcesUrl', 'contextualIntelligenceUrl', 'codingToolsUrl', 'kourierUrl', 'crawlUrl', 'modelStagingUrl', 'url'
];

export interface AppConfig {
  appTitle: string;
  applicationName: string;
  // White-label branding (optional — a backend that omits these falls back to env defaults).
  logoUrl?: string;
  logoAlt?: string;
  showLogo?: boolean;
  faviconUrl?: string;
  /** Backend runtime mode: 'harness' for slim CLI-backed chat webapp, 'contextual-intelligence' for :8083, undefined/other for full server. */
  mode?: string;
  ragAvailable?: boolean;
  ingestAvailable?: boolean;
  graphAvailable?: boolean;
  chatHarnessInstalled?: boolean;
  chatRunning?: boolean;
  chatUrl?: string;
  chatSettingsUrl?: string;
  chatSourcesUrl?: string;
  contextualIntelligenceInstalled?: boolean;
  contextualIntelligenceRunning?: boolean;
  contextualIntelligenceUrl?: string;
  codingToolsInstalled?: boolean;
  codingToolsRunning?: boolean;
  codingToolsUrl?: string;
  kourierInstalled?: boolean;
  kourierRunning?: boolean;
  kourierUrl?: string;
  crawlManagerInstalled?: boolean;
  crawlManagerRunning?: boolean;
  crawlUrl?: string;
  modelStagingInstalled?: boolean;
  modelStagingRunning?: boolean;
  modelStagingUrl?: string;
  localRuntimeInstalled?: boolean;
  installedModules?: Record<string, boolean>;
  installHint?: string;
}

/**
 * Passive read-only backend mode state populated by {@link ConfigService} when `/api/config`
 * resolves. Leaf components can check this without injecting `ConfigService` (and without
 * triggering `/api/config` in isolated HTTP unit tests).
 */
let _runtimeBackendMode: string | undefined;
let _runtimeIngestAvailable: boolean | undefined;
let _runtimeContextualIntelligenceUrl: string | undefined;
let _runtimeChatUrl: string | undefined;
let _runtimeKourierUrl: string | undefined;

export function isHarnessBackendMode(): boolean {
  return _runtimeBackendMode === 'harness';
}

export function isIngestBackendAvailable(): boolean {
  if (_runtimeIngestAvailable === false) return false;
  if (_runtimeBackendMode === 'harness'
    || _runtimeBackendMode === 'coding-tools'
    || _runtimeBackendMode === 'kourier'
    || _runtimeBackendMode === 'contextual-intelligence') {
    return false;
  }
  return true;
}

export function getRuntimeContextualIntelligenceUrl(): string | undefined {
  return _runtimeContextualIntelligenceUrl;
}

export function getRuntimeChatUrl(): string | undefined {
  return _runtimeChatUrl;
}

export function getRuntimeKourierUrl(): string | undefined {
  return _runtimeKourierUrl;
}

export function setRuntimeBackendModeForTests(mode: string | undefined): void {
  _runtimeBackendMode = mode;
}

export function setRuntimeIngestAvailableForTests(available: boolean | undefined): void {
  _runtimeIngestAvailable = available;
}

export function setRuntimeContextualIntelligenceUrlForTests(url: string | undefined): void {
  _runtimeContextualIntelligenceUrl = url;
}

@Injectable({
  providedIn: 'root'
})
export class ConfigService {
  private configSubject = new BehaviorSubject<AppConfig>({
    appTitle: environment.appTitle,
    applicationName: 'kompile-rag-app',
    logoUrl: environment.branding.logoUrl,
    logoAlt: environment.branding.logoAlt,
    showLogo: environment.branding.showLogo,
    faviconUrl: environment.branding.faviconUrl
  });
  private configLoadedSubject = new ReplaySubject<AppConfig>(1);

  public config$ = this.configSubject.asObservable();
  /** Emits once `/api/config` has resolved (or fallen back), so shell/views can skip unavailable backend probes. */
  public configLoaded$ = this.configLoadedSubject.asObservable();

  constructor(private http: HttpClient) {
    this.loadConfig();
  }

  /**
   * Load application configuration from the backend.
   * Falls back to environment defaults if the API call fails.
   */
  loadConfig(): void {
    this.http.get<AppConfig>(`${environment.apiUrl}/config`, {
      context: new HttpContext().set(SKIP_ERROR_SNACKBAR, true)
    })
      .pipe(
        tap(config => {
          // Merge backend values over the current defaults so a backend that
          // omits branding fields doesn't wipe the bundled white-label defaults.
          const merged = siblingUrlFieldsForBrowser(
            { ...this.configSubject.getValue(), ...config }, SIBLING_URL_FIELDS);
          _runtimeBackendMode = merged.mode;
          _runtimeIngestAvailable = merged.ingestAvailable;
          _runtimeContextualIntelligenceUrl = merged.contextualIntelligenceUrl || undefined;
          _runtimeChatUrl = merged.chatRunning && merged.chatUrl ? merged.chatUrl : undefined;
          _runtimeKourierUrl = merged.kourierRunning && merged.kourierUrl ? merged.kourierUrl : undefined;
          this.configSubject.next(merged);
          this.configLoadedSubject.next(merged);
        }),
        catchError(error => {
          console.warn('Failed to load app config from backend, using defaults:', error);
          const fallback = this.configSubject.getValue();
          this.configLoadedSubject.next(fallback);
          return of(fallback);
        })
      )
      .subscribe();
  }

  isHarnessMode(): boolean {
    return this.configSubject.getValue().mode === 'harness';
  }

  /** Synchronously return the latest merged application configuration snapshot. */
  getCurrentConfig(): AppConfig {
    return this.configSubject.getValue();
  }

  /**
   * Get the current application title.
   */
  getAppTitle(): string {
    return this.configSubject.getValue().appTitle;
  }

  /**
   * Get the current configuration as an observable.
   */
  getConfig(): Observable<AppConfig> {
    return this.config$;
  }

  // ═══════════════════════════════════════════════════════════════════════════
  // K-APP CONFIG (vector store, subprocess, indexing settings)
  // ═══════════════════════════════════════════════════════════════════════════

  getKAppConfig(): Observable<any> {
    return this.http.get<any>(`${backendUrl}/config/k-app`);
  }

  updateKAppConfig(config: any): Observable<any> {
    return this.http.put<any>(`${backendUrl}/config/k-app`, config);
  }

  resetKAppConfig(): Observable<any> {
    return this.http.post<any>(`${backendUrl}/config/k-app/reset`, {});
  }

  // ═══════════════════════════════════════════════════════════════════════════
  // SYSTEM HEALTH & INFO
  // ═══════════════════════════════════════════════════════════════════════════

  getSystemHealth(): Observable<any> {
    return this.http.get<any>(`${backendUrl}/system/health`);
  }

  getSystemInfo(): Observable<any> {
    return this.http.get<any>(`${backendUrl}/system/info`);
  }

  getSystemComponents(): Observable<any[]> {
    return this.http.get<any[]>(`${backendUrl}/system/components`);
  }

  /**
   * Ensure a Kompile Web Harness instance is running (launches one via the local CLI if needed)
   * and immediately updates {@link config$} with the live URLs.
   */
  launchWebHarness(): Observable<{
    ok: boolean;
    started: boolean;
    chatRunning: boolean;
    chatUrl: string;
    chatSettingsUrl: string;
    chatSourcesUrl: string;
    error?: string;
  }> {
    return this.http.post<{
      ok: boolean;
      started: boolean;
      chatRunning: boolean;
      chatUrl: string;
      chatSettingsUrl: string;
      chatSourcesUrl: string;
      error?: string;
    }>(`${environment.apiUrl}/config/launch-web-harness`, {}).pipe(
      map(res => siblingUrlFieldsForBrowser(res, SIBLING_URL_FIELDS)),
      tap(res => {
        if (res?.ok && res.chatUrl) {
          const merged: AppConfig = {
            ...this.configSubject.getValue(),
            chatHarnessInstalled: true,
            chatRunning: true,
            chatUrl: res.chatUrl,
            chatSettingsUrl: res.chatSettingsUrl || `${res.chatUrl}/#/settings`,
            chatSourcesUrl: res.chatSourcesUrl || `${res.chatUrl}/#/sources`
          };
          _runtimeChatUrl = merged.chatUrl;
          this.configSubject.next(merged);
        }
      })
    );
  }

  /**
   * Ensure an installed companion module ('contextual-intelligence', 'coding-tools', or 'kourier')
   * is running from the Web Harness and immediately update {@link config$} with its active URL.
   */
  launchCompanion(module: 'contextual-intelligence' | 'coding-tools' | 'kourier'): Observable<{
    ok: boolean;
    started: boolean;
    module: string;
    url: string;
    contextualIntelligenceRunning?: boolean;
    contextualIntelligenceUrl?: string;
    codingToolsRunning?: boolean;
    codingToolsUrl?: string;
    kourierRunning?: boolean;
    kourierUrl?: string;
    error?: string;
  }> {
    return this.http.post<{
      ok: boolean;
      started: boolean;
      module: string;
      url: string;
      contextualIntelligenceRunning?: boolean;
      contextualIntelligenceUrl?: string;
      codingToolsRunning?: boolean;
      codingToolsUrl?: string;
      kourierRunning?: boolean;
      kourierUrl?: string;
      error?: string;
    }>(`${environment.apiUrl}/config/launch-companion/${encodeURIComponent(module)}`, {}).pipe(
      map(res => siblingUrlFieldsForBrowser(res, SIBLING_URL_FIELDS)),
      tap(res => {
        if (res?.ok && res.url) {
          const current = this.configSubject.getValue();
          if (module === 'contextual-intelligence') {
            const merged: AppConfig = {
              ...current,
              graphAvailable: true,
              contextualIntelligenceInstalled: true,
              contextualIntelligenceRunning: true,
              contextualIntelligenceUrl: res.url,
              installHint: ''
            };
            _runtimeContextualIntelligenceUrl = res.url;
            this.configSubject.next(merged);
          } else if (module === 'kourier') {
            const merged: AppConfig = {
              ...current,
              kourierInstalled: true,
              kourierRunning: true,
              kourierUrl: res.url
            };
            _runtimeKourierUrl = res.url;
            this.configSubject.next(merged);
          } else {
            const merged: AppConfig = {
              ...current,
              codingToolsInstalled: true,
              codingToolsRunning: true,
              codingToolsUrl: res.url
            };
            this.configSubject.next(merged);
          }
        }
      })
    );
  }
}

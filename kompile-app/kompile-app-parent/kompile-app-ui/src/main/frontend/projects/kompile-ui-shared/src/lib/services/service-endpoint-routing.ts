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

import { APP_INITIALIZER, Inject, Injectable, InjectionToken, NgModule, Optional } from '@angular/core';
import {
  HTTP_INTERCEPTORS,
  HttpClient,
  HttpEvent,
  HttpHandler,
  HttpInterceptor,
  HttpRequest
} from '@angular/common/http';
import { Observable, firstValueFrom } from 'rxjs';

export interface ManagedServiceEndpoints {
  adminUrl: string;
  chatUrl: string;
  crawlUrl: string;
  contextualIntelligenceUrl?: string;
  codingToolsUrl?: string;
  kourierUrl?: string;
  stagingUrl: string;
  servingUrl: string;
  routes: Record<string, string>;
}

export type RoutedPersona = 'admin' | 'chat' | 'crawl' | 'contextual-intelligence' | 'coding-tools' | 'kourier';

const KOURIER_LOCAL_PREFIXES = [
  '/api/kourier'
];

const CODING_TOOLS_LOCAL_PREFIXES = [
  '/api/diff-index',
  '/api/drafts',
  '/api/code-reviews',
  '/api/coding/builds',
  '/api/coding/milestones',
  '/api/coding/conversations',
  '/api/coding/code-index',
  '/api/coding/scripts',
  '/api/git'
];

const CONTEXTUAL_INTELLIGENCE_LOCAL_PREFIXES = [
  '/api/graph',
  '/api/graph-rag',
  '/api/graph-extraction',
  '/api/graph-eval',
  '/api/graph-health',
  '/api/graph-maintenance',
  '/api/graph-ontology',
  '/api/graph-sim',
  '/api/kb-config',
  '/api/kb/verify',
  '/api/kb/weights',
  '/api/process/ontology',
  '/api/explain',
  '/api/grounding',
  '/api/kb-grounding',
  '/api/attribution',
  '/api/entity-resolution',
  '/api/events/observation'
];

/** The hosting UI's persona; omitted by embeddings that need topology-only routing. */
export const CURRENT_SERVICE_PERSONA = new InjectionToken<RoutedPersona>('CURRENT_SERVICE_PERSONA');

export interface ManagedDependencyStatus {
  dependency: string;
  configured: boolean;
  endpointUrl: string;
  reachable: boolean;
  statusCode: number;
  error?: string;
}

/**
 * The managed topology defaults to loopback URLs, which only name the Kompile host from a
 * browser running on that same host. When the UI was opened under another name (Tailscale,
 * LAN IP, 127.0.0.1 vs localhost) the sibling persona is addressed by that same name and its
 * configured port. A page served over HTTPS (e.g. `tailscale serve`) reaches siblings over
 * HTTPS on that port too, since browsers block http:// calls from it. Explicitly configured
 * non-loopback URLs are untouched.
 */
export function reachableFromBrowser(
  raw: string,
  page: Pick<Location, 'hostname' | 'protocol'>
): string {
  if (!page?.hostname) {
    return raw;
  }
  try {
    const target = new URL(raw);
    if (!isLoopbackHost(target.hostname)
        || target.hostname.toLowerCase() === page.hostname.toLowerCase()) {
      return raw;
    }
    target.hostname = page.hostname;
    if (page.protocol === 'https:' && target.protocol === 'http:') {
      const port = target.port || '80';
      target.protocol = 'https:';
      target.port = port;
    }
    return target.href;
  } catch {
    return raw;
  }
}

/**
 * Rewrites a loopback sibling-app navigation link (`http://localhost:8085`, `http://localhost:8081/#/chat`)
 * to the hostname the browser opened this page under, preserving the sibling's own `http://` scheme
 * so opening Kourier / Coding Tools / Contextual Intelligence / Web Harness in a new tab never
 * force-upgrades direct LAN/Tailscale ports to `https://`. Trailing slashes are stripped so callers
 * can cleanly append `/#/route`.
 */
export function siblingUrlForBrowser(
  raw: string,
  page: Pick<Location, 'hostname' | 'protocol'> | null =
    typeof window !== 'undefined' ? window.location : null
): string {
  if (!raw || !page?.hostname) {
    return raw;
  }
  try {
    const target = new URL(raw);
    if (!isLoopbackHost(target.hostname)
        || target.hostname.toLowerCase() === page.hostname.toLowerCase()) {
      return raw;
    }
    target.hostname = page.hostname;
    return target.href.replace(/\/+$/, '');
  } catch {
    return raw;
  }
}

/** Applies {@link siblingUrlForBrowser} to the named string fields of a backend payload. */
export function siblingUrlFieldsForBrowser<T extends object>(
  payload: T,
  fields: readonly string[],
  page?: Pick<Location, 'hostname' | 'protocol'> | null
): T {
  if (!payload) {
    return payload;
  }
  const next = { ...payload } as Record<string, unknown>;
  for (const field of fields) {
    const raw = next[field];
    if (typeof raw === 'string') {
      next[field] = siblingUrlForBrowser(raw, page);
    }
  }
  return next as T;
}

function isLoopbackHost(hostname: string): boolean {
  const host = hostname.toLowerCase().replace(/^\[(.*)\]$/, '$1');
  return host === 'localhost' || host === '::1' || /^127(\.\d{1,3}){3}$/.test(host);
}

/**
 * Browser-side companion to the CLI's managed service endpoint router.
 *
 * Each split UI obtains the same service-endpoints.json view from its own
 * /api/service-endpoints controller before Angular starts. Requests explicitly
 * owned by another persona are then sent to that configured base URL. Shared
 * contracts remain same-origin, preserving standalone component operation.
 */
@Injectable({ providedIn: 'root' })
export class ServiceEndpointRouter {
  private endpoints: ManagedServiceEndpoints | null = null;
  private dependencies: Partial<Record<RoutedPersona, ManagedDependencyStatus>> = {};

  constructor(
    private readonly http: HttpClient,
    @Optional() @Inject(CURRENT_SERVICE_PERSONA) private readonly currentPersona: RoutedPersona | null = null
  ) {}

  async load(): Promise<void> {
    try {
      const endpoints = await firstValueFrom(
        this.http.get<ManagedServiceEndpoints>('/api/service-endpoints')
      );
      if (endpoints && typeof endpoints === 'object') {
        this.endpoints = {
          ...endpoints,
          routes: endpoints.routes && typeof endpoints.routes === 'object'
            ? endpoints.routes
            : {}
        };
        this.dependencies = {};
        await this.loadPersonaDependencies();
      }
    } catch (error) {
      // Development servers and deliberately minimal embeddings may not expose
      // managed routing. In that case the historical same-origin behavior is
      // still the safest fallback.
      console.warn('Managed service endpoint routing is unavailable; using same-origin APIs.', error);
    }
  }

  /** Unknown health stays permissive for minimal/dev embeddings; an explicit offline probe gates it. */
  isReachable(persona: RoutedPersona): boolean {
    return this.dependencies[persona]?.reachable !== false;
  }

  /**
   * True when the persona owning {@code path} is local to this UI, unknown (dev/test), or
   * explicitly probed reachable. False when a cross-persona owner was probed offline so
   * standalone apps (e.g. :8083 without :8080/:8082) can skip doomed cross-origin calls.
   */
  isPathReachable(path: string): boolean {
    if (!this.endpoints || !path) {
      return true;
    }
    const clean = path.split('?')[0].split('#')[0];
    if (this.currentPersona === 'contextual-intelligence'
        && CONTEXTUAL_INTELLIGENCE_LOCAL_PREFIXES.some(p => clean === p || clean.startsWith(`${p}/`))) {
      return true;
    }
    if (this.currentPersona === 'coding-tools'
        && CODING_TOOLS_LOCAL_PREFIXES.some(p => clean === p || clean.startsWith(`${p}/`))) {
      return true;
    }
    if (this.currentPersona === 'kourier'
        && KOURIER_LOCAL_PREFIXES.some(p => clean === p || clean.startsWith(`${p}/`))) {
      return true;
    }
    const target = this.ownerForPath(clean);
    if (!target || target === this.currentPersona) {
      return true;
    }
    return this.isReachable(target);
  }

  dependencyStatus(persona: RoutedPersona): ManagedDependencyStatus | null {
    return this.dependencies[persona] ?? null;
  }

  private async loadPersonaDependencies(): Promise<void> {
    const personas: RoutedPersona[] = ['admin', 'chat', 'crawl'];
    if (this.endpoints?.contextualIntelligenceUrl) {
      personas.push('contextual-intelligence');
    }
    if (this.endpoints?.codingToolsUrl) {
      personas.push('coding-tools');
    }
    if (this.endpoints?.kourierUrl) {
      personas.push('kourier');
    }
    await Promise.all(personas.map(async persona => {
      try {
        const status = await firstValueFrom(
          this.http.get<ManagedDependencyStatus>(`/api/service-endpoints/dependencies/${persona}`)
        );
        if (status && typeof status === 'object') {
          this.dependencies[persona] = status;
        }
      } catch (error) {
        // Older/minimal embeddings may not expose health probes. Preserve their historical
        // same-origin behavior instead of declaring a dependency offline without evidence.
        console.warn(`Managed ${persona} dependency health is unavailable.`, error);
      }
    }));
  }

  resolve(requestUrl: string): string {
    if (!this.endpoints || typeof window === 'undefined' || !window.location) {
      return requestUrl;
    }

    const currentOrigin = window.location.origin;
    let url: URL;
    try {
      url = new URL(requestUrl, currentOrigin);
    } catch {
      return requestUrl;
    }

    if (url.origin !== currentOrigin
        || !url.pathname.startsWith('/api/')
        || url.pathname === '/api/service-endpoints'
        || url.pathname.startsWith('/api/service-endpoints/')
        || url.pathname === '/api/channel-integrations/browser-sessions/exchange') {
      return requestUrl;
    }

    if (this.currentPersona === 'contextual-intelligence'
        && CONTEXTUAL_INTELLIGENCE_LOCAL_PREFIXES.some(p => url.pathname === p || url.pathname.startsWith(`${p}/`))) {
      return requestUrl;
    }

    if (this.currentPersona === 'coding-tools'
        && CODING_TOOLS_LOCAL_PREFIXES.some(p => url.pathname === p || url.pathname.startsWith(`${p}/`))) {
      return requestUrl;
    }

    if (this.currentPersona === 'kourier'
        && KOURIER_LOCAL_PREFIXES.some(p => url.pathname === p || url.pathname.startsWith(`${p}/`))) {
      return requestUrl;
    }

    const target = this.ownerForPath(url.pathname);
    // The browser origin is authoritative for this UI, including LAN hosts and
    // dynamically assigned ports that differ from the managed topology defaults.
    if (!target || target === this.currentPersona) {
      return requestUrl;
    }

    const targetBase = this.baseUrl(target);
    if (!targetBase) {
      return requestUrl;
    }

    return `${targetBase}${url.pathname}${url.search}${url.hash}`;
  }

  private ownerForPath(path: string): RoutedPersona | null {
    let owner: RoutedPersona | null = null;
    let longestPrefix = -1;

    for (const [rawPrefix, rawOwner] of Object.entries(this.endpoints?.routes ?? {})) {
      const prefix = this.normalizePrefix(rawPrefix);
      const candidate = this.asPersona(rawOwner);
      if (!prefix || !candidate || prefix.length <= longestPrefix) {
        continue;
      }
      if (path === prefix || path.startsWith(`${prefix}/`)) {
        owner = candidate;
        longestPrefix = prefix.length;
      }
    }

    return owner;
  }

  private baseUrl(persona: RoutedPersona): string | null {
    const raw = persona === 'admin'
      ? this.endpoints?.adminUrl
      : persona === 'chat'
        ? this.endpoints?.chatUrl
        : persona === 'contextual-intelligence'
          ? this.endpoints?.contextualIntelligenceUrl
          : persona === 'coding-tools'
            ? this.endpoints?.codingToolsUrl
            : persona === 'kourier'
              ? this.endpoints?.kourierUrl
              : this.endpoints?.crawlUrl;
    if (!raw || typeof raw !== 'string') {
      return null;
    }
    const page = typeof window !== 'undefined' ? window.location : undefined;
    return (page ? reachableFromBrowser(raw, page) : raw).replace(/\/+$/, '');
  }

  private normalizePrefix(prefix: string): string | null {
    if (!prefix || typeof prefix !== 'string') {
      return null;
    }
    const normalized = prefix.trim().replace(/\/+$/, '');
    return normalized.startsWith('/api/') ? normalized : null;
  }

  private asPersona(value: string): RoutedPersona | null {
    return value === 'admin' || value === 'chat' || value === 'crawl'
      || value === 'contextual-intelligence' || value === 'coding-tools' || value === 'kourier'
      ? value
      : null;
  }
}

@Injectable()
export class ServiceEndpointRoutingInterceptor implements HttpInterceptor {
  constructor(private readonly router: ServiceEndpointRouter) {}

  intercept(request: HttpRequest<unknown>, next: HttpHandler): Observable<HttpEvent<unknown>> {
    const routedUrl = this.router.resolve(request.url);
    const path = this.requestPath(routedUrl);
    if (!this.requiresIntegrationSession(path, request.method)) {
      return next.handle(routedUrl === request.url ? request : request.clone({ url: routedUrl }));
    }

    let headers = request.headers;
    if (this.isMutation(request.method) && !this.usesExternalAuthentication(path)) {
      headers = headers.set('X-Kompile-Channel-Request', '1');
      if (typeof sessionStorage !== 'undefined') {
        const csrf = sessionStorage.getItem('kompile.channel.csrf');
        if (csrf) headers = headers.set('X-Kompile-Channel-CSRF', csrf);
      }
    }
    return next.handle(request.clone({
      url: routedUrl,
      headers,
      withCredentials: true
    }));
  }

  private requestPath(url: string): string {
    try {
      const origin = typeof window !== 'undefined' && window.location
        ? window.location.origin : 'http://localhost';
      return new URL(url, origin).pathname;
    } catch {
      return url;
    }
  }

  private requiresIntegrationSession(path: string, method: string): boolean {
    const integrationPath = [
      '/api/channel-integrations', '/api/kclaw', '/api/sync', '/api/oauth',
      '/api/source-providers'
    ].some(prefix => path === prefix || path.startsWith(`${prefix}/`));
    const sourceMutation = this.isMutation(method) && [
      '/api/unified-crawl', '/api/documents'
    ].some(prefix => path === prefix || path.startsWith(`${prefix}/`));
    return integrationPath || sourceMutation;
  }

  private usesExternalAuthentication(path: string): boolean {
    return path === '/api/channel-integrations/browser-sessions/exchange'
      || /^\/api\/oauth\/[^/]+\/callback$/.test(path)
      || path === '/api/sync/webhook/notion'
      || path === '/api/sync/webhook/notion/verify'
      || path === '/api/kclaw/channels/webhook/whatsapp';
  }

  private isMutation(method: string): boolean {
    return ['POST', 'PUT', 'PATCH', 'DELETE'].includes(method.toUpperCase());
  }
}

export function initializeServiceEndpointRouting(
  router: ServiceEndpointRouter
): () => Promise<void> {
  return () => router.load();
}

/**
 * Imported once by each persona app. APP_INITIALIZER prevents shared chrome
 * from racing its first API calls ahead of the managed topology.
 */
@NgModule({
  providers: [
    {
      provide: APP_INITIALIZER,
      useFactory: initializeServiceEndpointRouting,
      deps: [ServiceEndpointRouter],
      multi: true
    },
    {
      provide: HTTP_INTERCEPTORS,
      useClass: ServiceEndpointRoutingInterceptor,
      multi: true
    }
  ]
})
export class ServiceEndpointRoutingModule {}

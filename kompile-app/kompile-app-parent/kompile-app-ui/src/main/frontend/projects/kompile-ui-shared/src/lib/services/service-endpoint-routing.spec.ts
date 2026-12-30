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

import { TestBed } from '@angular/core/testing';
import {
  HTTP_INTERCEPTORS,
  HttpClient
} from '@angular/common/http';
import {
  HttpClientTestingModule,
  HttpTestingController
} from '@angular/common/http/testing';

import {
  ManagedServiceEndpoints,
  reachableFromBrowser,
  ServiceEndpointRouter,
  ServiceEndpointRoutingInterceptor,
  siblingUrlFieldsForBrowser,
  siblingUrlForBrowser
} from './service-endpoint-routing';

describe('reachableFromBrowser', () => {
  const tailscaleServe = { hostname: 'kompile-box.tail1234.ts.net', protocol: 'https:' };

  it('reaches loopback personas over HTTPS on their port from a tailscale-serve page', () => {
    expect(reachableFromBrowser('http://localhost:8080', tailscaleServe))
      .toBe('https://kompile-box.tail1234.ts.net:8080/');
    expect(reachableFromBrowser('http://127.0.0.1:8082/', tailscaleServe))
      .toBe('https://kompile-box.tail1234.ts.net:8082/');
  });

  it('keeps the configured scheme for a plain-HTTP tailnet page', () => {
    expect(reachableFromBrowser('http://localhost:8080', { hostname: '100.101.102.103', protocol: 'http:' }))
      .toBe('http://100.101.102.103:8080/');
  });

  it('leaves same-host and explicitly configured endpoints alone', () => {
    expect(reachableFromBrowser('http://localhost:8080', { hostname: 'localhost', protocol: 'http:' }))
      .toBe('http://localhost:8080');
    expect(reachableFromBrowser('https://admin.example.com', tailscaleServe))
      .toBe('https://admin.example.com');
  });
});

describe('siblingUrlForBrowser', () => {
  const server = { hostname: 'kompile.example.com', protocol: 'http:' };

  it('addresses a loopback sibling by the name the page was opened under', () => {
    expect(siblingUrlForBrowser('http://localhost:8083', server)).toBe('http://kompile.example.com:8083');
    expect(siblingUrlForBrowser('http://localhost:8081/#/chat', server))
      .toBe('http://kompile.example.com:8081/#/chat');
  });

  it('preserves http:// on sibling navigation links even when opened from an https:// host', () => {
    const httpsHost = { hostname: 'fedora.tail883e56.ts.net', protocol: 'https:' };
    expect(siblingUrlForBrowser('http://localhost:8085', httpsHost))
      .toBe('http://fedora.tail883e56.ts.net:8085');
    expect(siblingUrlForBrowser('http://localhost:8081/#/chat', httpsHost))
      .toBe('http://fedora.tail883e56.ts.net:8081/#/chat');
  });

  it('leaves a sibling alone when the page itself is on the Kompile host', () => {
    expect(siblingUrlForBrowser('http://localhost:8083/', { hostname: 'localhost', protocol: 'http:' }))
      .toBe('http://localhost:8083/');
    expect(siblingUrlForBrowser('', server)).toBe('');
  });

  it('rewrites only the named string fields of a backend payload', () => {
    const config = {
      mode: 'harness',
      contextualIntelligenceRunning: true,
      contextualIntelligenceUrl: 'http://localhost:8083',
      codingToolsUrl: '',
      installHint: 'http://localhost:8083'
    };
    expect(siblingUrlFieldsForBrowser(config, ['contextualIntelligenceUrl', 'codingToolsUrl', 'chatUrl'], server))
      .toEqual({
        mode: 'harness',
        contextualIntelligenceRunning: true,
        contextualIntelligenceUrl: 'http://kompile.example.com:8083',
        codingToolsUrl: '',
        installHint: 'http://localhost:8083'
      });
  });
});

describe('ServiceEndpointRouter', () => {
  let client: HttpClient;
  let http: HttpTestingController;
  let router: ServiceEndpointRouter;

  const endpoints: ManagedServiceEndpoints = {
    adminUrl: 'http://localhost:9380',
    chatUrl: 'http://localhost:9381',
    crawlUrl: 'http://localhost:9382',
    stagingUrl: 'http://localhost:9390',
    servingUrl: 'http://127.0.0.1:8091',
    routes: {
      '/api/staging-config': 'admin',
      '/api/embedding-restart': 'admin',
      '/api/models/active-context': 'admin',
      '/api/chat': 'chat',
      '/api/cross-index': 'crawl',
      '/api/unified-crawl': 'crawl'
    }
  };

  beforeEach(() => {
    TestBed.configureTestingModule({
      imports: [HttpClientTestingModule],
      providers: [
        ServiceEndpointRouter,
        {
          provide: HTTP_INTERCEPTORS,
          useClass: ServiceEndpointRoutingInterceptor,
          multi: true
        }
      ]
    });

    client = TestBed.inject(HttpClient);
    http = TestBed.inject(HttpTestingController);
    router = TestBed.inject(ServiceEndpointRouter);
  });

  afterEach(() => {
    http.verify();
    sessionStorage.removeItem('kompile.channel.csrf');
  });

  async function load(
    config: ManagedServiceEndpoints = endpoints,
    reachability: Partial<Record<'admin' | 'chat' | 'crawl', boolean>> = {}
  ): Promise<void> {
    const pending = router.load();
    http.expectOne('/api/service-endpoints').flush(config);
    await Promise.resolve();
    for (const persona of ['admin', 'chat', 'crawl'] as const) {
      const reachable = reachability[persona] ?? true;
      http.expectOne(`/api/service-endpoints/dependencies/${persona}`).flush({
        dependency: persona,
        configured: true,
        endpointUrl: config[`${persona}Url`],
        reachable,
        statusCode: reachable ? 200 : 0
      });
    }
    await pending;
  }

  it('loads managed endpoints without routing bootstrap or dependency-health requests', async () => {
    await load();

    expect(router.resolve('/api/service-endpoints')).toBe('/api/service-endpoints');
    expect(router.resolve('/api/service-endpoints/dependencies/admin'))
      .toBe('/api/service-endpoints/dependencies/admin');
  });

  it('records explicit managed dependency reachability for optional feature gating', async () => {
    await load(endpoints, { admin: false, crawl: false });

    expect(router.isReachable('admin')).toBeFalse();
    expect(router.isReachable('chat')).toBeTrue();
    expect(router.isReachable('crawl')).toBeFalse();
    expect(router.dependencyStatus('admin')?.endpointUrl).toBe(endpoints.adminUrl);
  });

  it('routes explicitly owned APIs to configured custom ports', async () => {
    await load();

    expect(router.resolve('/api/staging-config/configs/active'))
      .toBe('http://localhost:9380/api/staging-config/configs/active');
    expect(router.resolve('/api/chat/sessions?limit=5'))
      .toBe('http://localhost:9381/api/chat/sessions?limit=5');
    expect(router.resolve('/api/cross-index/status/1'))
      .toBe('http://localhost:9382/api/cross-index/status/1');
  });

  it('keeps chat APIs same-origin on a random-port LAN deployment despite localhost defaults', async () => {
    router = new ServiceEndpointRouter(client, 'chat');
    await load({
      ...endpoints,
      chatUrl: 'http://localhost:8081',
      routes: { ...endpoints.routes, '/api/agents': 'chat' }
    });

    const path = '/api/agents/chat/capabilities?refresh=true#details';
    expect(router.resolve(path)).toBe(path);
    // A preserved relative URL follows whichever LAN host/port served the UI.
    const lanOrigin = 'http://192.168.1.25:49173';
    expect(new URL(router.resolve(path), lanOrigin).href).toBe(`${lanOrigin}${path}`);
    const absoluteSameOrigin = `${window.location.origin}${path}`;
    expect(router.resolve(absoluteSameOrigin)).toBe(absoluteSameOrigin);
    expect(router.resolve('/api/chat/sessions')).toBe('/api/chat/sessions');
  });

  it('addresses loopback personas by the host the browser used (Tailscale/LAN/alias)', async () => {
    router = new ServiceEndpointRouter(client, 'chat');
    await load({
      ...endpoints,
      adminUrl: 'http://127.0.0.1:9380',
      crawlUrl: 'http://kompile.internal:9382/'
    });

    // A remote browser cannot reach the Kompile host's loopback; keep scheme + port, swap host.
    expect(router.resolve('/api/staging-config/configs/active'))
      .toBe(`http://${window.location.hostname}:9380/api/staging-config/configs/active`);
    // Explicitly configured non-loopback endpoints are authoritative.
    expect(router.resolve('/api/cross-index/status/1'))
      .toBe('http://kompile.internal:9382/api/cross-index/status/1');
  });

  it('still routes other personas and longest-prefix overrides from the chat UI', async () => {
    router = new ServiceEndpointRouter(client, 'chat');
    await load({
      ...endpoints,
      routes: {
        ...endpoints.routes,
        '/api/models': 'chat',
        '/api/models/active-context': 'admin'
      }
    });

    expect(router.resolve('/api/models/catalog')).toBe('/api/models/catalog');
    expect(router.resolve('/api/models/active-context?refresh=true'))
      .toBe('http://localhost:9380/api/models/active-context?refresh=true');
    expect(router.resolve('/api/cross-index/status/1'))
      .toBe('http://localhost:9382/api/cross-index/status/1');
    expect(router.resolve('https://example.com/api/chat/sessions'))
      .toBe('https://example.com/api/chat/sessions');
    expect(router.resolve('https://example.com/api/cross-index/status/1'))
      .toBe('https://example.com/api/cross-index/status/1');
  });

  it('uses longest-prefix ownership and preserves shared same-origin APIs', async () => {
    await load({
      ...endpoints,
      routes: {
        '/api/models': 'chat',
        '/api/models/active-context': 'admin'
      }
    });

    expect(router.resolve('/api/models/active-context'))
      .toBe('http://localhost:9380/api/models/active-context');
    expect(router.resolve('/api/models/catalog'))
      .toBe('http://localhost:9381/api/models/catalog');
    expect(router.resolve('/api/fact-sheets')).toBe('/api/fact-sheets');
  });

  it('does not rewrite external or non-API URLs', async () => {
    await load();

    expect(router.resolve('https://example.com/api/chat')).toBe('https://example.com/api/chat');
    expect(router.resolve('/assets/branding/kompile-logo.svg'))
      .toBe('/assets/branding/kompile-logo.svg');
    expect(router.resolve('/api/channel-integrations/browser-sessions/exchange'))
      .toBe('/api/channel-integrations/browser-sessions/exchange');
  });

  it('intercepts HttpClient requests after topology initialization', async () => {
    await load();

    client.get('/api/staging-config/configs/active').subscribe();
    const routed = http.expectOne('http://localhost:9380/api/staging-config/configs/active');
    expect(routed.request.url).toBe('http://localhost:9380/api/staging-config/configs/active');
    routed.flush(null);

    client.get('/api/fact-sheets').subscribe();
    const sameOrigin = http.expectOne('/api/fact-sheets');
    expect(sameOrigin.request.url).toBe('/api/fact-sheets');
    sameOrigin.flush([]);
  });

  it('carries the integration session and CSRF proof to remote crawl mutations', async () => {
    await load();
    sessionStorage.setItem('kompile.channel.csrf', 'crawl-csrf');

    client.post('/api/unified-crawl/start', {}).subscribe();
    const request = http.expectOne('http://localhost:9382/api/unified-crawl/start');
    expect(request.request.withCredentials).toBeTrue();
    expect(request.request.headers.get('X-Kompile-Channel-Request')).toBe('1');
    expect(request.request.headers.get('X-Kompile-Channel-CSRF')).toBe('crawl-csrf');
    request.flush({ jobId: 'job-1' });
  });

  it('falls back to same-origin requests when topology loading fails', async () => {
    const pending = router.load();
    http.expectOne('/api/service-endpoints').flush(
      { error: 'unavailable' },
      { status: 503, statusText: 'Unavailable' }
    );
    await pending;

    expect(router.resolve('/api/staging-config/configs/active'))
      .toBe('/api/staging-config/configs/active');
    expect(router.isReachable('admin')).toBeTrue();
  });
});

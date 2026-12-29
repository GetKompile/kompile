import { inject, Injectable } from '@angular/core';
import { HttpClient, HttpContext, HttpErrorResponse } from '@angular/common/http';
import { CanActivateFn, Router } from '@angular/router';
import { firstValueFrom, timeout } from 'rxjs';
import { backendUrl } from '@shared/services/base.service';
import { SKIP_ERROR_SNACKBAR } from '@shared/services/http-error.interceptor';
import { ChatHostContext, snapshotChatHostContext } from '../unified-chat/chat-host-context';

export interface ProductScopeField {
  readonly key: string;
  readonly label: string;
  readonly type: 'text' | 'number';
}

export interface ProductUiConfig {
  readonly subtitle?: string;
  readonly panelProtocol?: string;
  readonly panelTitle?: string;
  readonly sessionLabel?: string;
  readonly approvalsLabel?: string;
  readonly scopeFields?: readonly ProductScopeField[];
}

/** Installed-policy opt-in to the harness's central channel management (the Channels page). */
export interface ProductChannelsConfig {
  readonly defaultAgent?: string;
}

export interface ProductActiveRoute {
  readonly provider?: string;
  readonly model?: string;
  readonly local: boolean;
  readonly browserWebGpu?: boolean;
}

export interface ProductChatDescriptor extends ChatHostContext {
  readonly panelsUrl: string;
  readonly domainBaseUrl: string;
  readonly status: string;
  readonly ui?: ProductUiConfig;
  readonly channels?: ProductChannelsConfig;
  readonly activeRoute?: ProductActiveRoute;
}

/** Generic routes a product may open beside /play, each gated by its installed policy. */
export function productAllowsRoute(product: ProductChatDescriptor, path: string | undefined): boolean {
  if (path === 'play') return true;
  return path === 'channels' && !!product.channels;
}
const PRODUCT_PATH = '/api/agents/chat/product';
function object(value: unknown): Record<string, unknown> {
  if (!value || typeof value !== 'object' || Array.isArray(value)) throw new TypeError('Invalid product descriptor');
  return value as Record<string, unknown>;
}
function text(value: unknown, limit = 1024): string {
  if (typeof value !== 'string' || !value.trim() || value.length > limit || /[\u0000-\u001f]/.test(value)) {
    throw new TypeError('Invalid product descriptor text');
  }
  return value;
}
/** Host paths are closed constants, not arbitrary profile-provided script or API URLs. */
export function productPath(value: unknown, expected: string, origin: string): string {
  const raw = text(value);
  if (raw !== expected && raw !== origin + expected) throw new TypeError('Unexpected product resource URL');
  const url = new URL(raw, origin);
  if (url.origin !== origin || url.username || url.password || url.pathname !== expected || url.search || url.hash) {
    throw new TypeError('Product resources must share the browser origin');
  }
  return expected;
}
export function readProductChatDescriptor(value: unknown, origin: string): ProductChatDescriptor | null {
  const source = object(value);
  if (source['enabled'] === false) return null;
  if (source['enabled'] !== true) throw new TypeError('Product readiness is missing');
  const chat = object(source['chat']);
  const agentName = text(source['agentName'], 128);
  if (!/^role:[A-Za-z0-9][A-Za-z0-9_-]{0,95}$/.test(agentName)) throw new TypeError('A managed role is required');
  const identity = snapshotChatHostContext({ productId: text(source['productId'], 128),
    title: text(source['title'], 256), workingDirectory: text(source['workingDirectory'], 4096),
    agentName, chat: { id: text(chat['id'], 128), name: text(chat['name'], 256) } });
  let ui: ProductUiConfig | undefined;
  if (source['ui'] !== undefined && source['ui'] !== null) {
    const rawUi = object(source['ui']);
    const fields: ProductScopeField[] = [];
    if (Array.isArray(rawUi['scopeFields'])) {
      for (const item of rawUi['scopeFields']) {
        const f = object(item);
        const fType = text(f['type'] ?? 'text', 16);
        if (fType !== 'text' && fType !== 'number') throw new TypeError('Invalid UI scope field type');
        fields.push(Object.freeze({ key: text(f['key'], 64), label: text(f['label'], 128), type: fType }));
      }
    }
    ui = Object.freeze({
      subtitle: rawUi['subtitle'] !== undefined ? text(rawUi['subtitle'], 256) : undefined,
      panelProtocol: rawUi['panelProtocol'] !== undefined ? text(rawUi['panelProtocol'], 128) : undefined,
      panelTitle: rawUi['panelTitle'] !== undefined ? text(rawUi['panelTitle'], 256) : undefined,
      sessionLabel: rawUi['sessionLabel'] !== undefined ? text(rawUi['sessionLabel'], 64) : undefined,
      approvalsLabel: rawUi['approvalsLabel'] !== undefined ? text(rawUi['approvalsLabel'], 128) : undefined,
      scopeFields: fields.length ? Object.freeze(fields) : undefined,
    });
  }
  let channels: ProductChannelsConfig | undefined;
  if (source['channels'] !== undefined && source['channels'] !== null) {
    const rawChannels = object(source['channels']);
    const defaultAgent = rawChannels['defaultAgent'] !== undefined ? text(rawChannels['defaultAgent'], 128) : undefined;
    if (defaultAgent !== undefined && !/^[A-Za-z][A-Za-z0-9_-]{0,127}$/.test(defaultAgent)) {
      throw new TypeError('Invalid channel default agent');
    }
    channels = Object.freeze(defaultAgent ? { defaultAgent } : {});
  }
  let activeRoute: ProductActiveRoute | undefined;
  if (source['activeRoute'] !== undefined && source['activeRoute'] !== null) {
    const rawRoute = object(source['activeRoute']);
    const provider = rawRoute['provider'] !== undefined ? text(rawRoute['provider'], 128) : undefined;
    const model = rawRoute['model'] !== undefined ? text(rawRoute['model'], 256) : undefined;
    activeRoute = Object.freeze({
      ...(provider ? { provider } : {}),
      ...(model ? { model } : {}),
      local: rawRoute['local'] === true || provider === 'kompile-local',
      browserWebGpu: rawRoute['browserWebGpu'] === true || provider === 'browser-webgpu'
    });
  }
  return Object.freeze({ ...identity,
    panelsUrl: productPath(source['panelsUrl'], PRODUCT_PATH + '/assets/index.html', origin),
    domainBaseUrl: productPath(source['domainBaseUrl'], PRODUCT_PATH + '/domain', origin),
    status: text(source['status'] ?? 'STOPPED', 64),
    ...(ui ? { ui } : {}),
    ...(channels ? { channels } : {}),
    ...(activeRoute ? { activeRoute } : {}) });
}

/** Resolve before creating generic chat chrome or any product view. No eager constructor I/O. */
@Injectable({ providedIn: 'root' })
export class ProductChatContextService {
  private pending?: Promise<ProductChatDescriptor | null>;
  constructor(private readonly http: HttpClient) {}
  load(): Promise<ProductChatDescriptor | null> {
    if (!this.pending) this.pending = firstValueFrom(this.http.get<unknown>(`${backendUrl}/agents/chat/product`, {
      context: new HttpContext().set(SKIP_ERROR_SNACKBAR, true)
    })
      .pipe(timeout(10000))).then(value => readProductChatDescriptor(value, window.location.origin))
      .catch((error: unknown) => {
        // Older/non-product chat backends have no descriptor route. Other failures fail closed.
        if (error instanceof HttpErrorResponse && error.status === 404) return null;
        throw error;
      });
    return this.pending;
  }
}

/** Browsing to a generic hash route cannot mount its eager product-management services. */
export const productChatRouteGuard: CanActivateFn = async route => {
  const context = inject(ProductChatContextService);
  const router = inject(Router);
  try {
    const product = await context.load();
    if (product && !productAllowsRoute(product, route.routeConfig?.path)) return router.createUrlTree(['/play']);
    if (!product && route.routeConfig?.path === 'play') return router.createUrlTree(['/chat']);
    return true;
  } catch { return false; }
};

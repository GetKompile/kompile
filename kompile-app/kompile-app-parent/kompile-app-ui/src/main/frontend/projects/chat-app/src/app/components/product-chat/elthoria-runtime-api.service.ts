import { Injectable } from '@angular/core';
import { backendUrl } from '@shared/services/base.service';

/**
 * Dynamic same-origin API base URL holder for @elthoria/map-ui services
 * (HexGridService, GridService) when mounted natively inside Kompile Product Chat.
 */
@Injectable({ providedIn: 'root' })
export class ElthoriaRuntimeApiService {
  private domainBaseUrl = `${backendUrl}/agents/chat/product/domain`;
  private runtimeId: string | null = null;

  configure(domainBaseUrl: string | null | undefined, runtimeId: string | null | undefined): void {
    if (domainBaseUrl && domainBaseUrl.trim()) {
      this.domainBaseUrl = domainBaseUrl.trim().replace(/\/+$/, '');
    }
    this.runtimeId = runtimeId && runtimeId.trim() ? runtimeId.trim() : null;
  }

  getRuntimeId(): string | null {
    return this.runtimeId;
  }

  resolveApiBaseUrl(): string {
    if (!this.runtimeId) {
      return '/api';
    }
    return `${this.domainBaseUrl}/${encodeURIComponent(this.runtimeId)}/api`;
  }
}

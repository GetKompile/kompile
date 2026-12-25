import { Injectable } from '@angular/core';
import { HttpClient, HttpContext, HttpParams } from '@angular/common/http';
import { Observable } from 'rxjs';
import { SKIP_ERROR_SNACKBAR } from '@shared/services/http-error.interceptor';

export type ComputerPermissionLevel = 'ask' | 'allow' | 'deny';

export interface ComputerPermissionResponse {
  ok: boolean;
  sessionId?: string;
  workspace?: string;
  level: ComputerPermissionLevel;
  defaultLevel?: ComputerPermissionLevel;
  persisted?: boolean;
  managed?: boolean;
  error?: string;
}

export interface ComputerPeerOption {
  name: string;
  hostname?: string;
  address?: string;
  platform?: string;
}

export interface ComputerPeerListResponse {
  ok: boolean;
  localHostname?: string;
  peers?: Array<{
    name?: string;
    peer?: string;
    remoteHostname?: string;
    address?: string;
    remoteAddress?: string;
    remotePlatform?: string;
    selfPeer?: boolean;
    inboundOnly?: boolean;
    invalidReason?: string;
  }>;
}

export interface RemoteComputerImage {
  mimeType: string;
  dataUrl: string;
  width?: number;
  height?: number;
  path?: string;
}

export interface RemoteComputerResponse {
  ok: boolean;
  target?: string;
  action?: string;
  backend?: string;
  available?: boolean;
  sandboxed?: boolean;
  screenWidth?: number;
  screenHeight?: number;
  detail?: string;
  output?: string;
  error?: string;
  image?: RemoteComputerImage;
}

export interface RemoteComputerActionRequest {
  action: 'click' | 'double_click' | 'right_click' | 'move' | 'drag' | 'type' | 'key' | 'scroll' | 'wait' | 'zoom';
  x?: number;
  y?: number;
  endX?: number;
  endY?: number;
  width?: number;
  height?: number;
  button?: string;
  text?: string;
  key?: string;
  deltaX?: number;
  deltaY?: number;
  ms?: number;
  coordMode?: 'pixel' | 'normalized-1000';
  peer?: string;
  record?: string;
  confirm: boolean;
  withScreenshot?: boolean;
}

export interface ReplayMeta {
  recordingId: string;
  schemaVersion?: number;
  surface?: 'desktop' | 'browser' | 'phone' | string;
  surfaces?: string[];
  sessionId?: string;
  provider?: string;
  model?: string;
  target?: string;
  backend?: string;
  createdAt?: string;
  updatedAt?: string;
  eventCount?: number;
  uniqueFrames?: number;
}

export interface ReplayEvent {
  schemaVersion?: number;
  seq: number;
  tsMs: number;
  surface?: 'desktop' | 'browser' | 'phone' | string;
  source?: string;
  action: string;
  x?: number;
  y?: number;
  endX?: number;
  endY?: number;
  coordMode?: string;
  ref?: string;
  urlOrApp?: string;
  text?: string;
  key?: string;
  latencyMs?: number;
  isError?: boolean;
  redacted?: boolean;
  flagSecure?: boolean;
  output?: string;
  frameFile?: string;
  mimeType?: string;
  width?: number;
  height?: number;
}

export interface ReplayExportResponse {
  ok: boolean;
  recordingId?: string;
  format?: string;
  exportedCount?: number;
  content?: string;
  error?: string;
}

export interface ReplayListResponse {
  ok: boolean;
  recordings?: ReplayMeta[];
  error?: string;
}

export interface ReplayDetailResponse {
  ok: boolean;
  meta?: ReplayMeta;
  events?: ReplayEvent[];
  error?: string;
}

@Injectable({ providedIn: 'root' })
export class HarnessComputerService {
  private readonly baseUrl = '/api/agents/chat/computer';

  constructor(private http: HttpClient) {}

  status(peer?: string, silent = false): Observable<RemoteComputerResponse> {
    let params = new HttpParams();
    if (peer && peer.trim()) {
      params = params.set('peer', peer.trim());
    }
    const opts = silent
      ? { params, context: new HttpContext().set(SKIP_ERROR_SNACKBAR, true) }
      : { params };
    return this.http.get<RemoteComputerResponse>(`${this.baseUrl}/status`, opts);
  }

  getPermission(sessionId?: string, workspace?: string): Observable<ComputerPermissionResponse> {
    let params = new HttpParams();
    if (sessionId && sessionId.trim()) params = params.set('sessionId', sessionId.trim());
    if (workspace && workspace.trim()) params = params.set('workspace', workspace.trim());
    return this.http.get<ComputerPermissionResponse>(`${this.baseUrl}/permission`, {
      params,
      context: new HttpContext().set(SKIP_ERROR_SNACKBAR, true)
    });
  }

  setPermission(
    sessionId: string,
    level: ComputerPermissionLevel,
    workspace?: string
  ): Observable<ComputerPermissionResponse> {
    return this.http.post<ComputerPermissionResponse>(`${this.baseUrl}/permission`, {
      sessionId: sessionId.trim(),
      workspace: workspace && workspace.trim() ? workspace.trim() : undefined,
      level,
      confirm: true
    });
  }

  listPeers(): Observable<ComputerPeerListResponse> {
    return this.http.get<ComputerPeerListResponse>('/api/agents/chat/sources/peers', {
      context: new HttpContext().set(SKIP_ERROR_SNACKBAR, true)
    });
  }

  screenshot(peer?: string, record?: string): Observable<RemoteComputerResponse> {
    const body: Record<string, string> = {};
    if (peer && peer.trim()) body['peer'] = peer.trim();
    if (record && record.trim()) body['record'] = record.trim();
    return this.http.post<RemoteComputerResponse>(`${this.baseUrl}/screenshot`, body);
  }

  action(request: RemoteComputerActionRequest): Observable<RemoteComputerResponse> {
    return this.http.post<RemoteComputerResponse>(`${this.baseUrl}/action`, request);
  }

  streamUrl(opts?: { fps?: number; peer?: string; record?: string; nonce?: number }): string {
    const params = new URLSearchParams();
    params.set('fps', String(Math.max(1, Math.min(10, opts?.fps ?? 4))));
    if (opts?.peer && opts.peer.trim()) params.set('peer', opts.peer.trim());
    if (opts?.record && opts.record.trim()) params.set('record', opts.record.trim());
    if (opts?.nonce != null) params.set('_t', String(opts.nonce));
    return `${this.baseUrl}/stream?${params.toString()}`;
  }

  listReplays(surface?: string): Observable<ReplayListResponse> {
    let params = new HttpParams();
    if (surface && surface.trim() && surface !== 'all') {
      params = params.set('surface', surface.trim());
    }
    return this.http.get<ReplayListResponse>(`${this.baseUrl}/replays`, { params });
  }

  getReplay(recordingId: string): Observable<ReplayDetailResponse> {
    return this.http.get<ReplayDetailResponse>(`${this.baseUrl}/replays/${encodeURIComponent(recordingId)}`);
  }

  exportReplay(recordingId: string, format: 'jsonl' | 'grounding' = 'jsonl'): Observable<ReplayExportResponse> {
    const params = new HttpParams().set('format', format);
    return this.http.get<ReplayExportResponse>(`${this.baseUrl}/replays/${encodeURIComponent(recordingId)}/export`, { params });
  }

  deleteReplay(recordingId: string): Observable<{ ok: boolean; deleted?: boolean }> {
    return this.http.delete<{ ok: boolean; deleted?: boolean }>(`${this.baseUrl}/replays/${encodeURIComponent(recordingId)}`);
  }

  replayFrameUrl(recordingId: string, frameFile: string): string {
    return `${this.baseUrl}/replays/${encodeURIComponent(recordingId)}/frames/${encodeURIComponent(frameFile)}`;
  }
}

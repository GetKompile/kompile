/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
import { Injectable } from '@angular/core';
import { HttpClient } from '@angular/common/http';
import { Observable } from 'rxjs';
import { BaseService } from './base.service';

export type ManagedSourceKind = 'FILE_UPLOAD' | 'INLINE_TEXT' | 'LOCAL_PATH' | 'URL' | 'CONNECTOR';
export type ManagedSourceStatus = 'PENDING' | 'CRAWLING' | 'INDEXED' | 'FAILED';
export type CrawlTargetMode = 'MERGE' | 'REBUILD' | 'FORK_NEW_SHEET';

export interface ConnectorDescriptor {
  sourceType: string;
  provider: string;
  name: string;
  category: 'knowledge' | 'community' | 'email' | 'erp' | string;
  description: string;
  connected: boolean;
  publicAccess: boolean;
  requiresAuth: boolean;
  statusLabel: string;
  activeAccount: string | null;
  locatorLabel: string;
  locatorPlaceholder: string;
  locatorHelp: string;
  cliCommand: string;
}

export interface ObsidianVaultSummary {
  name: string;
  vaultPath: string;
  enabled: boolean;
  hasRestToken: boolean;
}

export interface ErpConnectionSummary {
  name: string;
  sourceType: string;
  serviceUrl: string;
}

export interface IntegrationsOverviewResponse {
  harnessAvailable: boolean;
  discoverySource: string;
  webHarnessUrl: string | null;
  webHarnessConnectionsUrl: string | null;
  webHarnessSourcesUrl: string | null;
  connectors: ConnectorDescriptor[];
  obsidianVaults: ObsidianVaultSummary[];
  erpConnections: ErpConnectionSummary[];
  warning: string | null;
}

export interface ConnectorSourceRequest {
  sourceType: string;
  locator?: string;
  label?: string;
  maxDocuments?: number;
  properties?: Record<string, unknown>;
  preferredPipelineId?: string | null;
}

export interface GraphLinkInfo {
  factSheetId: number;
  factSheetName: string;
  backingKind: 'MANAGED' | 'EXTERNAL_KGRAPH' | 'EMPTY';
  externalKgraphPath: string | null;
  managedKgraphPath: string | null;
  activeKgraphPath: string | null;
  entityCount: number;
  relationCount: number;
  defaultTargetMode: CrawlTargetMode;
  canExport: boolean;
}

export interface ForkKgraphResponse {
  factSheetId: number;
  factSheetName: string;
  managedKgraphPath: string | null;
  copiedSources: number;
  activation: KgraphActivationSummary | null;
}

export interface ManagedSource {
  id: string;
  factSheetId: number;
  label: string;
  kind: ManagedSourceKind;
  sourceType: string;
  location: string;
  mimeType: string;
  sizeBytes: number;
  maxDepth: number | null;
  maxDocuments: number | null;
  preferredPipelineId: string | null;
  status: ManagedSourceStatus;
  lastJobId: string | null;
  lastError: string | null;
  createdAt: string;
  lastCrawledAt: string | null;
  properties?: Record<string, unknown> | null;
}

export interface PipelineOption {
  id: string;
  name: string;
  category: string;
  description: string;
  recommended: boolean;
}

export interface StepOption {
  id: string;
  label: string;
  description: string;
  defaultEnabled: boolean;
}

export interface CrawlCapabilitiesResponse {
  harnessAvailable: boolean;
  harnessBinary: string | null;
  discoverySource: string;
  pipelines: PipelineOption[];
  steps: StepOption[];
  sourceTypes: string[];
  rawDiscovery: unknown;
  warning: string | null;
}

export interface CrawlRunRecord {
  jobId: string;
  factSheetId: number;
  sourceIds: string[];
  sourceLabels: string[];
  pipelineId: string | null;
  steps: string[];
  deriveOntology: boolean;
  state: string;
  terminal: boolean;
  currentStep: string | null;
  progress: number | null;
  pollAfterMs: number | null;
  error: string | null;
  startedAt: string;
  updatedAt: string;
  kgraphSynced: boolean;
  syncedKgraphPath: string | null;
  syncedNodes: number | null;
  syncedEdges: number | null;
  syncedAtoms: number | null;
}

export interface CrawlRequestPayload {
  sourceIds?: string[];
  dryRun?: boolean;
  pipelineId?: string | null;
  steps?: string[];
  deriveOntology?: boolean;
  provider?: string | null;
  model?: string | null;
  targetMode?: CrawlTargetMode;
  targetSheetName?: string | null;
  seedFromCurrentGraph?: boolean;
}

export interface CrawlLaunchResponse {
  dryRun: boolean;
  ok: boolean;
  jobId: string | null;
  state: string | null;
  pollAfterMs: number | null;
  run: CrawlRunRecord | null;
  preview: unknown;
  rawText: string | null;
  error: string | null;
  targetFactSheetId?: number | null;
  targetFactSheetName?: string | null;
  resolvedTargetMode?: CrawlTargetMode | null;
}

export interface KgraphActivationSummary {
  factSheetId: number;
  factSheetName: string;
  path: string;
  name: string;
  nodes: number;
  edges: number;
  embeddings: number;
  atoms: number;
  imported: boolean;
  lastModified: string;
}

export interface CrawlStatusResponse {
  run: CrawlRunRecord | null;
  rawStatus: unknown;
  kgraphActivation: KgraphActivationSummary | null;
  error: string | null;
}

export interface CrawlResultResponse {
  run: CrawlRunRecord | null;
  result: unknown;
  rawText: string | null;
  kgraphActivation: KgraphActivationSummary | null;
  error: string | null;
}

/**
 * HTTP client for per-Fact-Sheet managed sources and harness-backed MCP crawls
 * (/api/fact-sheets/{factSheetId}/sources).
 */
@Injectable({ providedIn: 'root' })
export class FactSheetSourcesService extends BaseService {
  constructor(private http: HttpClient) {
    super();
  }

  private base(factSheetId: number): string {
    return `${this.backendUrl}/fact-sheets/${factSheetId}/sources`;
  }

  listSources(factSheetId: number): Observable<ManagedSource[]> {
    return this.http.get<ManagedSource[]>(this.base(factSheetId));
  }

  uploadFiles(
    factSheetId: number,
    files: File[],
    preferredPipelineId?: string | null
  ): Observable<ManagedSource[]> {
    const form = new FormData();
    for (const file of files) {
      form.append('files', file, file.name);
    }
    if (preferredPipelineId) {
      form.append('preferredPipelineId', preferredPipelineId);
    }
    return this.http.post<ManagedSource[]>(`${this.base(factSheetId)}/upload`, form);
  }

  addInlineText(
    factSheetId: number,
    payload: { title: string; content: string; format: 'md' | 'txt'; preferredPipelineId?: string | null }
  ): Observable<ManagedSource> {
    return this.http.post<ManagedSource>(`${this.base(factSheetId)}/text`, payload);
  }

  addLocalPath(
    factSheetId: number,
    payload: { path: string; label?: string; sourceType?: string | null; preferredPipelineId?: string | null }
  ): Observable<ManagedSource> {
    return this.http.post<ManagedSource>(`${this.base(factSheetId)}/path`, payload);
  }

  addUrl(
    factSheetId: number,
    payload: {
      url: string;
      label?: string;
      sourceType?: 'URL' | 'WEB_CRAWL';
      maxDepth?: number;
      maxDocuments?: number;
      preferredPipelineId?: string | null;
    }
  ): Observable<ManagedSource> {
    return this.http.post<ManagedSource>(`${this.base(factSheetId)}/url`, payload);
  }

  deleteSource(factSheetId: number, sourceId: string): Observable<{ deleted: boolean; id: string }> {
    return this.http.delete<{ deleted: boolean; id: string }>(`${this.base(factSheetId)}/${encodeURIComponent(sourceId)}`);
  }

  discoverCapabilities(factSheetId: number): Observable<CrawlCapabilitiesResponse> {
    return this.http.get<CrawlCapabilitiesResponse>(`${this.base(factSheetId)}/capabilities`);
  }

  startCrawl(factSheetId: number, payload: CrawlRequestPayload): Observable<CrawlLaunchResponse> {
    return this.http.post<CrawlLaunchResponse>(`${this.base(factSheetId)}/crawl`, payload);
  }

  listCrawls(factSheetId: number): Observable<CrawlRunRecord[]> {
    return this.http.get<CrawlRunRecord[]>(`${this.base(factSheetId)}/crawls`);
  }

  getCrawlStatus(factSheetId: number, jobId: string): Observable<CrawlStatusResponse> {
    return this.http.get<CrawlStatusResponse>(`${this.base(factSheetId)}/crawls/${encodeURIComponent(jobId)}`);
  }

  cancelCrawl(factSheetId: number, jobId: string): Observable<CrawlStatusResponse> {
    return this.http.post<CrawlStatusResponse>(`${this.base(factSheetId)}/crawls/${encodeURIComponent(jobId)}/cancel`, {});
  }

  getCrawlResult(factSheetId: number, jobId: string): Observable<CrawlResultResponse> {
    return this.http.get<CrawlResultResponse>(`${this.base(factSheetId)}/crawls/${encodeURIComponent(jobId)}/result`);
  }

  getGraphLink(factSheetId: number): Observable<GraphLinkInfo> {
    return this.http.get<GraphLinkInfo>(`${this.base(factSheetId)}/graph-link`);
  }

  attachKgraph(factSheetId: number, archivePath: string): Observable<KgraphActivationSummary> {
    return this.http.post<KgraphActivationSummary>(`${this.base(factSheetId)}/kgraph/attach`, { archivePath });
  }

  forkKgraph(
    factSheetId: number,
    payload: { archivePath?: string | null; newSheetName?: string | null; copySources?: boolean }
  ): Observable<ForkKgraphResponse> {
    return this.http.post<ForkKgraphResponse>(`${this.base(factSheetId)}/kgraph/fork`, payload);
  }

  exportKgraphUrl(factSheetId: number): string {
    return `${this.base(factSheetId)}/kgraph/export`;
  }

  getIntegrationsOverview(factSheetId: number): Observable<IntegrationsOverviewResponse> {
    return this.http.get<IntegrationsOverviewResponse>(`${this.base(factSheetId)}/integrations`);
  }

  addConnector(factSheetId: number, payload: ConnectorSourceRequest): Observable<ManagedSource> {
    return this.http.post<ManagedSource>(`${this.base(factSheetId)}/connector`, payload);
  }

  testConnector(factSheetId: number, payload: ConnectorSourceRequest): Observable<CrawlLaunchResponse> {
    return this.http.post<CrawlLaunchResponse>(`${this.base(factSheetId)}/connector/test`, payload);
  }
}

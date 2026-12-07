/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
import { HttpClient, HttpParams } from '@angular/common/http';
import { Injectable } from '@angular/core';
import { Observable } from 'rxjs';

export interface FilesystemStatsDto {
  available: boolean;
  name?: string;
  type?: string;
  totalBytes: number;
  totalFormatted: string;
  usableBytes: number;
  usableFormatted: string;
  usedBytes: number;
  usedFormatted: string;
  usedPercent: number;
}

export interface AspectTopEntryDto {
  name: string;
  relativePath: string;
  type: 'dir' | 'file';
  sizeBytes: number;
  sizeFormatted: string;
  gcTargetId?: string;
}

export interface StorageCategoryDto {
  id: string;
  label: string;
  color: string;
  bytes: number;
  formatted: string;
  percentOfTotal: number;
  entryCount: number;
  topEntries: AspectTopEntryDto[];
  targets: string[];
  nestedSessionScratchBytes?: number;
  nestedSessionScratchFormatted?: string;
}

export interface TopDirectoryDto {
  name: string;
  relativePath: string;
  type: 'dir' | 'file';
  sizeBytes: number;
  sizeFormatted: string;
  percentOfTotal: number;
  categoryId: string;
  gcTargetId?: string;
}

export interface CacheChildEntryDto {
  name: string;
  subpath: string;
  type: 'dir' | 'file';
  sizeBytes: number;
  sizeFormatted: string;
  percentOfParent: number;
}

export interface CacheBreakdownEntryDto {
  name: string;
  cacheId?: string;
  relativePath: string;
  type: 'dir' | 'file';
  sizeBytes: number;
  sizeFormatted: string;
  percentOfCache: number;
  children?: CacheChildEntryDto[];
}

export interface ManagedCacheEntryDto {
  id: string;
  scope: 'kompile-cache' | 'external' | 'project';
  name: string;
  label: string;
  description: string;
  path: string;
  browseRoot: string;
  browsePath: string;
  type: 'dir' | 'file';
  sizeBytes: number;
  sizeFormatted: string;
  itemCount: number;
  lastModified: string;
  cleanable: boolean;
  regenerable: boolean;
  children: CacheChildEntryDto[];
}

export interface SystemTmpEntryDto {
  name: string;
  path: string;
  type: 'dir' | 'file';
  sizeBytes: number;
  sizeFormatted: string;
  lastModified: string;
}

export interface TmpSummaryDto {
  totalBytes: number;
  totalFormatted: string;
  sharedTmpPath: string;
  sharedTmpBytes: number;
  sharedTmpFormatted: string;
  sharedTmpItems: number;
  sessionScratchBytes: number;
  sessionScratchFormatted: string;
  sessionScratchCount: number;
  truncatedOutputsPath: string;
  truncatedOutputsBytes: number;
  truncatedOutputsFormatted: string;
  truncatedOutputsItems: number;
  runStagingPath: string;
  runStagingBytes: number;
  runStagingFormatted: string;
  runStagingItems: number;
  systemTmpDir: string;
  systemTmpBytes: number;
  systemTmpFormatted: string;
  systemTmpEntries: SystemTmpEntryDto[];
}

export interface ClearCacheResponse {
  ok: boolean;
  cacheId: string;
  subpath?: string;
  label: string;
  path: string;
  reclaimedBytes: number;
  reclaimedFormatted: string;
  items: number;
  failures: string[];
  filesystem: FilesystemStatsDto;
}

export interface ClearSystemTmpResponse {
  ok: boolean;
  tmpDir: string;
  reclaimedBytes: number;
  reclaimedFormatted: string;
  items: number;
  failures: string[];
  filesystem: FilesystemStatsDto;
}

export interface GcTargetResultDto {
  id: string;
  description: string;
  category: string;
  reversible: boolean;
  defaultSelected: boolean;
  reportOnly: boolean;
  purgeTarget: boolean;
  cliDelegated: boolean;
  dryRun: boolean;
  scannedBytes: number;
  scannedFormatted: string;
  reclaimedBytes: number;
  reclaimedFormatted: string;
  items: number;
  failed: boolean;
  notes: string[];
  failures: string[];
}

export interface GcConfigDto {
  configPath: string;
  exists: boolean;
  chatMaxAgeDays: number;
  chatMaxTotalMb: number;
  chatMaxPerSource: number;
  trashGraceDays: number;
  sessionTmpMaxIdleDays: number;
  processOutputMaxIdleDays: number;
  auxMaxAgeDays: number;
  memoryBackupsKeep: number;
  libBackupsKeep: number;
  autoArchiveAtStartup: boolean;
}

export interface LogRetentionConfigDto {
  configPath: string;
  exists: boolean;
  maxAgeDays: number;
  maxTotalMb: number;
  maxFilesPerAgent: number;
  archiveEnabled: boolean;
  coldRetentionDays: number;
}

export interface HotSessionEntryDto {
  sessionId: string;
  title?: string;
  sizeBytes: number;
  sizeFormatted: string;
  scratchBytes: number;
  scratchFormatted: string;
  lastModified: string;
  pinned: boolean;
  protected: boolean;
}

export interface SessionScratchEntryDto {
  sessionId: string;
  sizeBytes: number;
  sizeFormatted: string;
  lastModified: string;
  protected: boolean;
}

export interface ArchivedSessionEntryDto {
  sessionId: string;
  sizeBytes: number;
  sizeFormatted: string;
  archiveCount: number;
  packed: boolean;
  pinned: boolean;
  latestArchivedAt: string;
}

export interface StorageOverviewResponse {
  ok: boolean;
  kompileHome: string;
  workingDirectory?: string;
  generatedAt: string;
  filesystem: FilesystemStatsDto;
  kompileHomeBytes: number;
  kompileHomeFormatted: string;
  projectKompileBytes: number;
  projectKompileFormatted: string;
  managedCachesTotalBytes?: number;
  managedCachesTotalFormatted?: string;
  externalCachesTotalBytes?: number;
  externalCachesTotalFormatted?: string;
  totalScannedBytes: number;
  totalScannedFormatted: string;
  totalReclaimableBytes: number;
  totalReclaimableFormatted: string;
  hasFailures: boolean;
  categories: StorageCategoryDto[];
  topDirectories: TopDirectoryDto[];
  cacheBreakdown: CacheBreakdownEntryDto[];
  managedCaches?: ManagedCacheEntryDto[];
  tmpSummary?: TmpSummaryDto;
  targets: GcTargetResultDto[];
  config: GcConfigDto;
  logRetention: LogRetentionConfigDto;
  hotSessions: HotSessionEntryDto[];
  sessionScratch: SessionScratchEntryDto[];
  archivedSessions: ArchivedSessionEntryDto[];
}

export interface BrowseBreadcrumbDto {
  label: string;
  path: string;
}

export interface BrowseEntryDto {
  name: string;
  relativePath: string;
  type: 'dir' | 'file';
  sizeBytes: number;
  sizeFormatted: string;
  percentOfParent: number;
  itemCount: number;
  lastModified: string;
  gcTargetId?: string;
  sessionId?: string;
  pinned?: boolean;
  canClearScratch: boolean;
  canRestore: boolean;
}

export type StorageBrowseRoot = 'kompile-home' | 'project-kompile' | 'project' | string;

export interface StorageBrowseResponse {
  ok: boolean;
  root: StorageBrowseRoot;
  rootPath: string;
  relativePath: string;
  exists: boolean;
  breadcrumbs: BrowseBreadcrumbDto[];
  totalBytes: number;
  totalFormatted: string;
  entryCount: number;
  truncated: boolean;
  entries: BrowseEntryDto[];
}

export type GcActionKind = 'report' | 'run' | 'purge' | 'chats' | 'compress' | 'memory' | 'drafts';

export interface GcExecuteRequestDto {
  action: GcActionKind;
  targets?: string[];
  apply: boolean;
  confirmIrreversible?: boolean;
  olderThanDays?: number | null;
  graceDays?: number | null;
  sessionId?: string | null;
  workingDirectory?: string | null;
}

export interface GcExecuteResponse {
  ok: boolean;
  action: string;
  cliCommand: string;
  dryRun: boolean;
  applied: boolean;
  totalScannedBytes: number;
  totalScannedFormatted: string;
  totalReclaimedBytes: number;
  totalReclaimedFormatted: string;
  hasFailures: boolean;
  renderedText: string;
  results: GcTargetResultDto[];
  filesystem: FilesystemStatsDto;
}

export interface StorageConfigResponse {
  ok: boolean;
  config: GcConfigDto;
  logRetention?: LogRetentionConfigDto;
}

export interface LogRetentionResponse {
  ok: boolean;
  logRetention: LogRetentionConfigDto;
}

export interface SessionActionResponse {
  ok: boolean;
  sessionId: string;
  pinned?: boolean;
  restored?: boolean;
  reclaimedBytes?: number;
  reclaimedFormatted?: string;
  items?: number;
  notes?: string[];
  failures?: string[];
}

@Injectable({ providedIn: 'root' })
export class HarnessStorageService {
  private readonly baseUrl = '/api/agents/chat/storage';

  constructor(private readonly http: HttpClient) {}

  getOverview(workingDirectory?: string): Observable<StorageOverviewResponse> {
    let params = new HttpParams();
    if (workingDirectory?.trim()) {
      params = params.set('workingDirectory', workingDirectory.trim());
    }
    return this.http.get<StorageOverviewResponse>(this.baseUrl, { params });
  }

  browse(root: StorageBrowseRoot, path?: string, workingDirectory?: string): Observable<StorageBrowseResponse> {
    let params = new HttpParams().set('root', root);
    if (path?.trim()) {
      params = params.set('path', path.trim());
    }
    if (workingDirectory?.trim()) {
      params = params.set('workingDirectory', workingDirectory.trim());
    }
    return this.http.get<StorageBrowseResponse>(`${this.baseUrl}/browse`, { params });
  }

  executeGc(request: GcExecuteRequestDto): Observable<GcExecuteResponse> {
    return this.http.post<GcExecuteResponse>(`${this.baseUrl}/gc`, request);
  }

  getConfig(): Observable<StorageConfigResponse> {
    return this.http.get<StorageConfigResponse>(`${this.baseUrl}/config`);
  }

  updateGcConfig(payload: Partial<GcConfigDto> & { resetDefaults?: boolean }): Observable<StorageConfigResponse> {
    return this.http.put<StorageConfigResponse>(`${this.baseUrl}/config`, payload);
  }

  updateLogRetention(payload: Partial<LogRetentionConfigDto> & { resetDefaults?: boolean }): Observable<LogRetentionResponse> {
    return this.http.put<LogRetentionResponse>(`${this.baseUrl}/log-retention`, payload);
  }

  pinSession(sessionId: string, pinned: boolean): Observable<SessionActionResponse> {
    return this.http.post<SessionActionResponse>(
      `${this.baseUrl}/sessions/${encodeURIComponent(sessionId)}/pin`,
      { pinned }
    );
  }

  restoreSession(sessionId: string): Observable<SessionActionResponse> {
    return this.http.post<SessionActionResponse>(
      `${this.baseUrl}/sessions/${encodeURIComponent(sessionId)}/restore`,
      {}
    );
  }

  cleanSessionTmp(sessionId: string): Observable<SessionActionResponse> {
    return this.http.delete<SessionActionResponse>(
      `${this.baseUrl}/sessions/${encodeURIComponent(sessionId)}/tmp`
    );
  }

  clearCache(
    cacheId: string,
    subpath: string | null,
    confirmIrreversible: boolean,
    workingDirectory?: string
  ): Observable<ClearCacheResponse> {
    return this.http.post<ClearCacheResponse>(`${this.baseUrl}/caches/clear`, {
      cacheId,
      subpath: subpath || null,
      confirmIrreversible,
      workingDirectory: workingDirectory?.trim() || null
    });
  }

  clearSystemTmp(confirmIrreversible: boolean): Observable<ClearSystemTmpResponse> {
    return this.http.post<ClearSystemTmpResponse>(`${this.baseUrl}/tmp/system/clear`, {
      confirmIrreversible
    });
  }
}

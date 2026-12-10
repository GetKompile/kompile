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
import { HttpClient, HttpParams } from '@angular/common/http';
import { Observable } from 'rxjs';
import { backendUrl } from './base.service';

export interface DiffIndexEntry {
  id: string;
  agent: string;
  source: string;
  sessionId: string;
  sessionFingerprint: string;
  projectDirectory: string;
  filePath: string;
  toolName: string;
  diffType: string;
  oldString: string | null;
  newString: string | null;
  unifiedDiff: string | null;
  timestamp: string;
  linesAdded: number;
  linesRemoved: number;
  /** Model that produced the change, when known (always recorded for drafts). */
  model?: string | null;
  /** Version-controlled draft (diffType draft, draft-apply, draft-revert). */
  draftId?: string | null;
  /** Draft-store commit of the revision, apply or revert. */
  commitId?: string | null;
  /** Human-readable title of the conversation/session that produced this edit, when known. */
  conversationTitle?: string | null;
}

export interface DiffProject {
  projectDirectory: string;
  projectName: string;
  entryCount: number;
  agents: string[];
  sources: string[];
  fileCount: number;
  totalLinesAdded: number;
  totalLinesRemoved: number;
}

export interface DiffAgent {
  agent: string;
  entryCount: number;
  fileCount: number;
  projects: string[];
  projectCount: number;
  totalLinesAdded: number;
  totalLinesRemoved: number;
}

export interface DiffSession {
  sessionId: string;
  conversationTitle?: string | null;
  title?: string | null;
  sessionFingerprint?: string;
  entryCount: number;
  agents: string[];
  /** The agent that produced the most recent edit in the session. */
  agent: string | null;
  sources: string[];
  projects: string[];
  fileCount: number;
  totalLinesAdded: number;
  totalLinesRemoved: number;
  firstTimestamp: string | null;
  lastTimestamp: string | null;
}

export interface DiffIndexStats {
  totalEntries: number;
  indexing: boolean;
  totalLinesAdded: number;
  totalLinesRemoved: number;
  uniqueFiles: number;
  uniqueProjects: number;
  byAgent: Record<string, number>;
  bySource: Record<string, number>;
  byDiffType: Record<string, number>;
  indexMessage?: string;
  indexedCount?: number;
  sessionsScanned?: number;
  sourcesScanned?: number;
  indexErrors?: number;
  indexError?: string;
}

export interface DiffSearchParams {
  agent?: string;
  projectDirectory?: string;
  filePath?: string;
  contentQuery?: string;
  source?: string;
  sessionId?: string;
  /** Matches conversation title substring or conversation UUID substring (case-insensitive). */
  conversation?: string;
  model?: string;
  draftId?: string;
  diffType?: string;
  /** ISO instant or datetime-local lower bound (inclusive). */
  since?: string;
  /** ISO instant or datetime-local upper bound (inclusive). */
  until?: string;
  sortBy?: string;
  sortDir?: 'asc' | 'desc';
  offset?: number;
  limit?: number;
  /** When false, returns metadata-only rows without unifiedDiff/oldString/newString bodies. */
  includeContent?: boolean;
}

export interface DiffModelSummary {
  model: string;
  entryCount: number;
  fileCount: number;
  totalLinesAdded: number;
  totalLinesRemoved: number;
}

export interface DiffFileSummary {
  filePath: string;
  entryCount: number;
  sessionCount: number;
  agents: string[];
  totalLinesAdded: number;
  totalLinesRemoved: number;
  lastTimestamp: string | null;
}

export interface TranscriptContextTurn {
  index: number;
  role: string;
  content: string;
  timestamp: string | null;
  anchor: boolean;
  precedingPrompt: boolean;
  truncated: boolean;
  relatedEntryIds: string[];
  touchedFiles: string[];
}

export interface TranscriptContextResponse {
  available: boolean;
  unavailableReason: string | null;
  sessionId: string | null;
  transcriptId: string | null;
  conversationTitle: string | null;
  source: string | null;
  anchorEntryId: string | null;
  anchorFilePath: string | null;
  anchorTimestamp: string | null;
  totalTurns: number;
  windowStart: number;
  windowEnd: number;
  anchorTurnIndex: number;
  precedingPromptIndex: number;
  anchorReason: string | null;
  hasEarlier: boolean;
  hasLater: boolean;
  turns: TranscriptContextTurn[];
}

export interface TranscriptContextParams {
  entryId?: string | null;
  timestamp?: string | null;
  filePath?: string | null;
  source?: string | null;
  before?: number;
  after?: number;
  startIndex?: number;
  count?: number;
}

@Injectable({ providedIn: 'root' })
export class DiffIndexService {

  private readonly apiUrl = `${backendUrl}/diff-index`;

  constructor(private http: HttpClient) {}

  search(params: DiffSearchParams): Observable<DiffIndexEntry[]> {
    let httpParams = new HttpParams();
    if (params.agent) httpParams = httpParams.set('agent', params.agent);
    if (params.projectDirectory) httpParams = httpParams.set('projectDirectory', params.projectDirectory);
    if (params.filePath) httpParams = httpParams.set('filePath', params.filePath);
    if (params.contentQuery) httpParams = httpParams.set('contentQuery', params.contentQuery);
    if (params.source) httpParams = httpParams.set('source', params.source);
    if (params.sessionId) httpParams = httpParams.set('sessionId', params.sessionId);
    if (params.conversation) httpParams = httpParams.set('conversation', params.conversation);
    if (params.model) httpParams = httpParams.set('model', params.model);
    if (params.draftId) httpParams = httpParams.set('draftId', params.draftId);
    if (params.diffType) httpParams = httpParams.set('diffType', params.diffType);
    if (params.since) httpParams = httpParams.set('since', params.since);
    if (params.until) httpParams = httpParams.set('until', params.until);
    if (params.sortBy) httpParams = httpParams.set('sortBy', params.sortBy);
    if (params.sortDir) httpParams = httpParams.set('sortDir', params.sortDir);
    if (params.offset != null) httpParams = httpParams.set('offset', params.offset.toString());
    if (params.limit) httpParams = httpParams.set('limit', params.limit.toString());
    if (params.includeContent !== undefined) {
      httpParams = httpParams.set('includeContent', String(params.includeContent));
    }
    return this.http.get<DiffIndexEntry[]>(`${this.apiUrl}/search`, { params: httpParams });
  }

  getEntry(id: string, opts?: { diffOnly?: boolean }): Observable<DiffIndexEntry> {
    let httpParams = new HttpParams();
    if (opts?.diffOnly) {
      httpParams = httpParams.set('diffOnly', 'true');
    }
    return this.http.get<DiffIndexEntry>(`${this.apiUrl}/entries/${encodeURIComponent(id)}`, { params: httpParams });
  }

  /**
   * Surrounding conversation transcript anchored to a specific diff entry, supporting
   * progressive browsing earlier and later in the transcript.
   */
  getEntryTranscriptContext(
    entryId: string,
    opts?: Pick<TranscriptContextParams, 'before' | 'after' | 'startIndex' | 'count'>
  ): Observable<TranscriptContextResponse> {
    let httpParams = new HttpParams();
    if (opts?.before != null) httpParams = httpParams.set('before', opts.before.toString());
    if (opts?.after != null) httpParams = httpParams.set('after', opts.after.toString());
    if (opts?.startIndex != null) httpParams = httpParams.set('startIndex', opts.startIndex.toString());
    if (opts?.count != null) httpParams = httpParams.set('count', opts.count.toString());
    return this.http.get<TranscriptContextResponse>(
      `${this.apiUrl}/entries/${encodeURIComponent(entryId)}/transcript-context`,
      { params: httpParams }
    );
  }

  /**
   * Surrounding conversation transcript for a session, optionally anchored by entryId,
   * timestamp, and/or filePath.
   */
  getSessionTranscriptContext(
    sessionId: string,
    opts?: TranscriptContextParams
  ): Observable<TranscriptContextResponse> {
    let httpParams = new HttpParams();
    if (opts?.entryId) httpParams = httpParams.set('entryId', opts.entryId);
    if (opts?.timestamp) httpParams = httpParams.set('timestamp', opts.timestamp);
    if (opts?.filePath) httpParams = httpParams.set('filePath', opts.filePath);
    if (opts?.source) httpParams = httpParams.set('source', opts.source);
    if (opts?.before != null) httpParams = httpParams.set('before', opts.before.toString());
    if (opts?.after != null) httpParams = httpParams.set('after', opts.after.toString());
    if (opts?.startIndex != null) httpParams = httpParams.set('startIndex', opts.startIndex.toString());
    if (opts?.count != null) httpParams = httpParams.set('count', opts.count.toString());
    return this.http.get<TranscriptContextResponse>(
      `${this.apiUrl}/sessions/${encodeURIComponent(sessionId)}/transcript-context`,
      { params: httpParams }
    );
  }

  listProjects(): Observable<DiffProject[]> {
    return this.http.get<DiffProject[]>(`${this.apiUrl}/projects`);
  }

  listAgents(): Observable<DiffAgent[]> {
    return this.http.get<DiffAgent[]>(`${this.apiUrl}/agents`);
  }

  listModels(): Observable<DiffModelSummary[]> {
    return this.http.get<DiffModelSummary[]>(`${this.apiUrl}/models`);
  }

  listFiles(projectDirectory?: string): Observable<DiffFileSummary[]> {
    let httpParams = new HttpParams();
    if (projectDirectory) httpParams = httpParams.set('projectDirectory', projectDirectory);
    return this.http.get<DiffFileSummary[]>(`${this.apiUrl}/files`, { params: httpParams });
  }

  /** Per-session aggregates for browsing mined diffs across transcript sessions. */
  listSessions(query?: string): Observable<DiffSession[]> {
    let httpParams = new HttpParams();
    if (query) httpParams = httpParams.set('query', query);
    return this.http.get<DiffSession[]>(`${this.apiUrl}/sessions`, { params: httpParams });
  }

  /** All diff entries for a single transcript session. */
  sessionEntries(sessionId: string): Observable<DiffIndexEntry[]> {
    return this.http.get<DiffIndexEntry[]>(`${this.apiUrl}/sessions/${encodeURIComponent(sessionId)}`);
  }

  getStats(): Observable<DiffIndexStats> {
    return this.http.get<DiffIndexStats>(`${this.apiUrl}/stats`);
  }

  reindex(): Observable<Record<string, string>> {
    return this.http.post<Record<string, string>>(`${this.apiUrl}/reindex`, {});
  }
}

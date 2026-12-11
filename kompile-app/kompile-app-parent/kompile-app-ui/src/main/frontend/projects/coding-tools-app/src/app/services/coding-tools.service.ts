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
import { HttpClient, HttpParams } from '@angular/common/http';
import { Observable } from 'rxjs';
import { backendUrl } from '@shared/services/base.service';
import { DiffIndexEntry } from '@shared/services/diff-index.service';

export type ReviewStatus = 'OPEN' | 'APPROVED' | 'CHANGES_REQUESTED' | 'COMMENTED';
export type ReviewTargetType = 'session' | 'draft' | 'diff' | 'github-pr';
export type GitHubReviewEvent = 'APPROVE' | 'REQUEST_CHANGES' | 'COMMENT';

export interface CommentReply {
  id: string;
  author: string;
  body: string;
  createdAt: string;
}

export interface ReviewComment {
  id: string;
  filePath?: string | null;
  side?: string | null;
  lineNumber?: number | null;
  hunkHeader?: string | null;
  entryId?: string | null;
  author: string;
  body: string;
  resolved: boolean;
  createdAt: string;
  updatedAt: string;
  replies: CommentReply[];
  /** 'github' for a comment imported from the pull request (read-only here apart from resolving). */
  origin?: string | null;
  remoteId?: number | null;
  remoteUrl?: string | null;
}

export interface ReviewEvent {
  id: string;
  type: string;
  status?: string | null;
  author: string;
  filePath?: string | null;
  lineNumber?: number | null;
  body?: string | null;
  timestamp: string;
}

export interface CodeReview {
  targetType: ReviewTargetType;
  targetId: string;
  projectDirectory?: string | null;
  status: ReviewStatus;
  summary?: string | null;
  reviewer?: string | null;
  createdAt?: string | null;
  updatedAt?: string | null;
  viewedFiles: Record<string, boolean>;
  comments: ReviewComment[];
  events: ReviewEvent[];
  /** Set on github-pr reviews: the linked pull request and what was published to it. */
  github?: GitHubLink | null;
}

export interface GitHubLink {
  repo: string;
  number: number;
  title?: string | null;
  htmlUrl?: string | null;
  state?: string | null;
  author?: string | null;
  baseRef?: string | null;
  headRef?: string | null;
  baseSha?: string | null;
  headSha?: string | null;
  credential?: string | null;
  importedAt?: string | null;
  lastPublishedReviewId?: number | null;
  lastPublishedAt?: string | null;
  lastPublishedUrl?: string | null;
  lastPublishedEvent?: string | null;
  publishedCommentIds?: string[];
}

/** One changed file of an imported pull request ({@code patch} is GitHub's unified hunk text). */
export interface GitHubPullFile {
  path: string;
  previousPath?: string | null;
  status: string;
  additions: number;
  deletions: number;
  patch?: string | null;
  patchAvailable: boolean;
}

export interface GitHubPullSnapshot {
  repo: string;
  number: number;
  title: string;
  body?: string | null;
  state: string;
  draft?: boolean;
  merged?: boolean;
  author?: string | null;
  htmlUrl: string;
  baseRef: string;
  headRef: string;
  additions?: number;
  deletions?: number;
  changedFiles?: number;
  files: GitHubPullFile[];
  filesTruncated?: boolean;
  authenticated?: boolean;
  tokenSource?: string | null;
}

/** A github-pr review with its imported snapshot (null before the first import). */
export interface GitHubPullResult {
  ok: boolean;
  targetId: string;
  review: CodeReview;
  pullRequest: GitHubPullSnapshot | null;
  published?: { reviewId: number; htmlUrl: string; event: string; commentCount?: number };
}

export interface ConversationReviewSummary {
  sessionId: string;
  title: string;
  source?: string | null;
  agent?: string | null;
  agents: string[];
  sources: string[];
  models: string[];
  projects: string[];
  diffCount: number;
  draftCount: number;
  openDraftCount: number;
  fileCount: number;
  linesAdded: number;
  linesRemoved: number;
  firstTimestamp?: string | null;
  lastTimestamp?: string | null;
  reviewStatus: ReviewStatus;
  commentCount: number;
  unresolvedCommentCount: number;
  viewedFileCount: number;
  messageCount: number;
  buildCount?: number;
  failedBuildCount?: number;
  scriptRunCount?: number;
  failedScriptRunCount?: number;
  milestoneCount?: number;
  failedMilestoneCount?: number;
}

export interface ConversationFileDiff {
  filePath: string;
  combinedUnifiedDiff: string;
  entries: DiffIndexEntry[];
  combinedTruncated?: boolean;
}

export interface ConversationFileGroup {
  filePath: string;
  displayPath: string;
  changeType: string;
  linesAdded: number;
  linesRemoved: number;
  editCount: number;
  agents: string[];
  models: string[];
  draftIds: string[];
  combinedUnifiedDiff: string;
  entries: DiffIndexEntry[];
  viewed: boolean;
  commentCount: number;
  unresolvedCommentCount: number;
  relatedTurnIndices?: number[];
}

export interface TranscriptTurnView {
  index: number;
  role: string;
  content: string;
  timestamp?: string | null;
  source: string;
  touchedFiles?: string[];
  relatedEntryIds?: string[];
}

export interface DraftCard {
  draftId: string;
  title: string;
  status: string;
  revision: number;
  headCommit: string;
  shortCommit: string;
  projectDirectory: string;
  projectName: string;
  sessionId?: string | null;
  conversationTitle?: string | null;
  agent?: string | null;
  model?: string | null;
  updatedAt?: string | null;
  paths: string[];
  fileCount: number;
  linesAdded: number;
  linesRemoved: number;
  appliesCount: number;
  reviewStatus: ReviewStatus;
  commentCount: number;
  unresolvedCommentCount: number;
  viewedFileCount: number;
}

export interface DraftFileView {
  path: string;
  absolutePath: string;
  changeType: string;
  baseContent?: string | null;
  workContent?: string | null;
  unifiedDiff: string;
  linesAdded: number;
  linesRemoved: number;
}

export interface DraftRevisionSummary {
  commitId: string;
  shortCommit: string;
  revision: number;
  title: string;
  note?: string | null;
  status: string;
  sessionId?: string | null;
  agent?: string | null;
  model?: string | null;
  timestamp?: string | null;
  paths: string[];
}

export interface ApplyRecordView {
  applyId: string;
  commitId: string;
  shortCommit: string;
  draftId: string;
  draftCommit: string;
  revision: number;
  sessionId?: string | null;
  agent?: string | null;
  model?: string | null;
  timestamp?: string | null;
  reverted: boolean;
  revertCommit?: string | null;
  paths: string[];
}

export interface DraftDetail {
  draftId: string;
  title: string;
  status: string;
  revision: number;
  headCommit: string;
  shortCommit: string;
  note?: string | null;
  projectDirectory: string;
  projectName: string;
  sessionId?: string | null;
  conversationTitle?: string | null;
  agent?: string | null;
  model?: string | null;
  updatedAt?: string | null;
  linesAdded: number;
  linesRemoved: number;
  files: DraftFileView[];
  revisions: DraftRevisionSummary[];
  applies: ApplyRecordView[];
  review: CodeReview;
  diffIndexEntries: DiffIndexEntry[];
}

export interface ConversationReviewDetail {
  summary: ConversationReviewSummary;
  files: ConversationFileGroup[];
  entries: DiffIndexEntry[];
  drafts: DraftCard[];
  turns: TranscriptTurnView[];
  review: CodeReview;
  webChatUrl: string;
  builds?: BuildRecordView[];
  scriptRuns?: ScriptRunView[];
  testMilestones?: TestMilestoneView[];
}

// ── Builds, Test Milestones & Script Runs ────────────────────────────────────

export interface TestMilestoneView {
  id: string;
  kind: string;
  projectDirectory: string;
  projectName: string;
  timestamp?: string | null;
  startedAt?: string | null;
  outcome: string;
  conclusive: boolean;
  source: string;
  module?: string | null;
  framework?: string | null;
  countUnit: string;
  totalTests: number;
  passed: number;
  failed: number;
  errors: number;
  skipped: number;
  durationMs: number;
  exitCode?: number | null;
  branch?: string | null;
  commit?: string | null;
  commitShort?: string | null;
  commitMessage?: string | null;
  commitAuthor?: string | null;
  command?: string | null;
  notes?: string | null;
  tags: string[];
  sessionId?: string | null;
  conversationTitle?: string | null;
  hasDiffSession: boolean;
  executionId?: string | null;
  basis?: string | null;
  revisionBasis?: string | null;
  logReference?: string | null;
  failingTests: string[];
}

export interface TestMilestoneDetailView {
  milestone: TestMilestoneView;
  logPreview?: string | null;
  logSource: string;
  logTruncated: boolean;
  rawFields?: Record<string, any> | null;
}

export interface MilestoneSummary {
  total: number;
  passed: number;
  failed: number;
  inconclusive: number;
  passRatePct: number;
  totalTestsExecuted: number;
  totalTestsPassed: number;
  totalTestsFailed: number;
  totalTestsSkipped: number;
  avgDurationMs: number;
  uniqueConversations: number;
  uniqueModules: number;
}

export interface MilestoneFacets {
  projects: ProjectFacet[];
  outcomes: ValueFacet[];
  modules: ValueFacet[];
  sources: ValueFacet[];
  frameworks: ValueFacet[];
  branches: ValueFacet[];
  kinds: ValueFacet[];
}

export interface MilestoneListResponse {
  milestones: TestMilestoneView[];
  totalMatching: number;
  summary: MilestoneSummary;
  facets: MilestoneFacets;
}

export interface MilestoneQueryParams {
  projectDirectory?: string;
  sessionId?: string;
  module?: string;
  outcome?: string;
  source?: string;
  framework?: string;
  branch?: string;
  commit?: string;
  kind?: string;
  tag?: string;
  query?: string;
  sortBy?: string;
  sortDir?: 'asc' | 'desc';
  limit?: number;
}

export interface ProjectFacet {
  projectDirectory: string;
  projectName: string;
  count: number;
}

export interface ValueFacet {
  value: string;
  count: number;
}

export interface BuildRecordView {
  id: string;
  timestamp?: string | null;
  description?: string | null;
  sessionId?: string | null;
  conversationTitle?: string | null;
  hasConversationDiffs: boolean;
  projectDirectory: string;
  projectName: string;
  command?: string | null;
  buildTool?: string | null;
  source?: string | null;
  commit?: string | null;
  commitShort?: string | null;
  branch?: string | null;
  exitCode?: number | null;
  durationMs: number;
  status: string;
  outputChars: number;
  outputTruncated: boolean;
  hasOutputPreview: boolean;
  outputs: string[];
}

export interface BuildSummary {
  total: number;
  passed: number;
  failed: number;
  timedOut: number;
  aborted: number;
  totalDurationMs: number;
  avgDurationMs: number;
  uniqueConversations: number;
  uniqueProjects: number;
}

export interface BuildFacets {
  projects: ProjectFacet[];
  buildTools: ValueFacet[];
  statuses: ValueFacet[];
  branches: ValueFacet[];
}

export interface BuildListResponse {
  builds: BuildRecordView[];
  total: number;
  summary: BuildSummary;
  facets: BuildFacets;
}

export interface BuildDetailView {
  build: BuildRecordView;
  output?: string | null;
  outputSource: string;
  invocationId?: string | null;
  outputs: string[];
}

export interface BuildQueryParams {
  projectDirectory?: string;
  sessionId?: string;
  buildTool?: string;
  status?: string;
  branch?: string;
  commit?: string;
  query?: string;
  sortBy?: string;
  sortDir?: 'asc' | 'desc';
  limit?: number;
}

export interface ScriptRunView {
  id: string;
  timestamp?: string | null;
  scriptName: string;
  interpreter?: string | null;
  scope?: string | null;
  scriptFile?: string | null;
  args: string[];
  description?: string | null;
  sessionId?: string | null;
  conversationTitle?: string | null;
  hasConversationDiffs: boolean;
  projectDirectory?: string | null;
  projectName?: string | null;
  source?: string | null;
  commit?: string | null;
  commitShort?: string | null;
  branch?: string | null;
  exitCode?: number | null;
  durationMs: number;
  status: string;
  cached: boolean;
  priorRuns?: number | null;
  outputChars: number;
  outputTruncated: boolean;
  hasOutput: boolean;
  invocationId?: string | null;
}

export interface ScriptRunSummary {
  total: number;
  passed: number;
  failed: number;
  cached: number;
  timedOut: number;
  aborted: number;
  totalDurationMs: number;
  uniqueScripts: number;
  uniqueConversations: number;
  registeredScriptsCount: number;
}

export interface ScriptRunFacets {
  projects: ProjectFacet[];
  scripts: ValueFacet[];
  interpreters: ValueFacet[];
  statuses: ValueFacet[];
}

export interface ScriptRunListResponse {
  runs: ScriptRunView[];
  total: number;
  summary: ScriptRunSummary;
  facets: ScriptRunFacets;
}

export interface RegisteredScriptView {
  name: string;
  description?: string | null;
  interpreter?: string | null;
  timeoutSeconds: number;
  cacheResults: boolean;
  scope: 'project' | 'user' | string;
  projectDirectory?: string | null;
  projectName?: string | null;
  scriptFile?: string | null;
  sourceCode?: string | null;
  runCount: number;
  passedCount: number;
  failedCount: number;
  cachedCount: number;
  lastRunAt?: string | null;
  lastStatus?: string | null;
}

export interface ScriptRunDetailView {
  run: ScriptRunView;
  output?: string | null;
  outputSource: string;
  registeredScript?: RegisteredScriptView | null;
}

export interface ScriptRunQueryParams {
  projectDirectory?: string;
  sessionId?: string;
  scriptName?: string;
  interpreter?: string;
  status?: string;
  cached?: boolean;
  source?: string;
  query?: string;
  sortBy?: string;
  sortDir?: 'asc' | 'desc';
  limit?: number;
}

export interface CodeIndexStatus {
  projectId: string;
  projectDirectory: string;
  indexed: boolean;
  availableProjects: string[];
  fileCount: number;
  entityCount: number;
  entityCountsByType?: Record<string, number>;
  languageCounts?: Record<string, number>;
  indexTimestamp?: string;
  message?: string;
  error?: string;
}

export interface FileImpact {
  changedFile: string;
  directDependents: string[];
  transitiveDependents: string[];
  affectedTests: string[];
  affectedRoutes: string[];
  totalImpact: number;
}

export interface ImpactReportResponse {
  projectId: string;
  indexed: boolean;
  totalUniqueImpact: number;
  allImpacted: string[];
  allAffectedTests: string[];
  allAffectedRoutes: string[];
  fileImpacts: FileImpact[];
  error?: string;
}

export interface FileContextNote {
  id: string;
  content: string;
  author: string;
  sessionId: string;
  conversationTitle?: string | null;
  createdAt: string;
}

export interface FileContextSymbol {
  type: string;
  name: string;
  fullyQualifiedName: string;
  signature: string;
  line?: number | null;
  endLine?: number | null;
}

export interface FileContextRelation {
  type: string;
  source: string;
  target: string;
  sourceFile: string;
  targetFile: string;
  direction: 'outgoing' | 'incoming' | string;
  origin: string;
}

export interface FileContextIncident {
  id: string;
  title: string;
  status: string;
  verification: string;
  severity: string;
  invariant: string;
  guidance: string;
}

export interface FileContextRecentEdit {
  entryId: string;
  sessionId?: string | null;
  conversationTitle?: string | null;
  agent?: string | null;
  source?: string | null;
  model?: string | null;
  diffType?: string | null;
  draftId?: string | null;
  linesAdded: number;
  linesRemoved: number;
  timestamp?: string | null;
}

export interface FileContextResponse {
  available: boolean;
  fileExists: boolean;
  fileSizeBytes: number;
  absolutePath: string;
  projectRoot: string;
  codeProjectId: string;
  filePath: string;
  indexStatus: string;
  indexGeneration?: string | null;
  graphStatus: string;
  graphPath?: string | null;
  indexedEntityCount: number;
  indexedRelationCount: number;
  notes: FileContextNote[];
  symbols: FileContextSymbol[];
  outgoingRelations: FileContextRelation[];
  incomingRelations: FileContextRelation[];
  impactedFiles: string[];
  affectedTests: string[];
  affectedRoutes: string[];
  incidents: FileContextIncident[];
  recentEdits: FileContextRecentEdit[];
  warnings: string[];
  rendered: string;
}

export interface FileNoteMutationResponse {
  noteId: string;
  context: FileContextResponse;
}

export interface ConversationQueryParams {
  projectDirectory?: string;
  agent?: string;
  source?: string;
  model?: string;
  reviewStatus?: string;
  hasDrafts?: boolean;
  query?: string;
  sessionId?: string;
  sortBy?: string;
  sortDir?: 'asc' | 'desc';
  limit?: number;
}

export interface DraftQueryParams {
  projectDirectory?: string;
  status?: string;
  sessionId?: string;
  agent?: string;
  model?: string;
  query?: string;
  sortBy?: string;
  sortDir?: 'asc' | 'desc';
  limit?: number;
  offset?: number;
}

@Injectable({ providedIn: 'root' })
export class CodingToolsService {

  constructor(private readonly http: HttpClient) {}

  // ── Conversations / Pull Requests ──────────────────────────────────────────

  listConversations(params: ConversationQueryParams = {}): Observable<ConversationReviewSummary[]> {
    let p = new HttpParams();
    if (params.projectDirectory) p = p.set('projectDirectory', params.projectDirectory);
    if (params.agent) p = p.set('agent', params.agent);
    if (params.source) p = p.set('source', params.source);
    if (params.model) p = p.set('model', params.model);
    if (params.reviewStatus) p = p.set('reviewStatus', params.reviewStatus);
    if (params.hasDrafts) p = p.set('hasDrafts', 'true');
    if (params.query) p = p.set('query', params.query);
    if (params.sessionId) p = p.set('sessionId', params.sessionId);
    if (params.sortBy) p = p.set('sortBy', params.sortBy);
    if (params.sortDir) p = p.set('sortDir', params.sortDir);
    if (params.limit) p = p.set('limit', String(params.limit));
    return this.http.get<ConversationReviewSummary[]>(`${backendUrl}/coding/conversations`, { params: p });
  }

  getConversation(
    sessionId: string,
    opts?: { includeContent?: boolean; compact?: boolean }
  ): Observable<ConversationReviewDetail> {
    let p = new HttpParams();
    if (opts?.includeContent !== undefined) {
      p = p.set('includeContent', String(opts.includeContent));
    }
    if (opts?.compact !== undefined) {
      p = p.set('compact', String(opts.compact));
    }
    return this.http.get<ConversationReviewDetail>(
      `${backendUrl}/coding/conversations/${encodeURIComponent(sessionId)}`,
      { params: p }
    );
  }

  getConversationFileDiff(
    sessionId: string,
    filePath: string,
    opts?: { includeEntryDiffs?: boolean }
  ): Observable<ConversationFileDiff> {
    let p = new HttpParams().set('filePath', filePath);
    if (opts?.includeEntryDiffs !== undefined) {
      p = p.set('includeEntryDiffs', String(opts.includeEntryDiffs));
    }
    return this.http.get<ConversationFileDiff>(
      `${backendUrl}/coding/conversations/${encodeURIComponent(sessionId)}/file-diff`,
      { params: p }
    );
  }

  // ── Drafts ─────────────────────────────────────────────────────────────────

  listDrafts(params: DraftQueryParams = {}): Observable<DraftCard[]> {
    let p = new HttpParams();
    if (params.projectDirectory) p = p.set('projectDirectory', params.projectDirectory);
    if (params.status) p = p.set('status', params.status);
    if (params.sessionId) p = p.set('sessionId', params.sessionId);
    if (params.agent) p = p.set('agent', params.agent);
    if (params.model) p = p.set('model', params.model);
    if (params.query) p = p.set('query', params.query);
    if (params.sortBy) p = p.set('sortBy', params.sortBy);
    if (params.sortDir) p = p.set('sortDir', params.sortDir);
    if (params.limit != null) p = p.set('limit', String(params.limit));
    if (params.offset != null) p = p.set('offset', String(params.offset));
    return this.http.get<DraftCard[]>(`${backendUrl}/drafts`, { params: p });
  }

  getDraft(
    draftId: string,
    projectDirectory?: string,
    commitId?: string,
    opts?: { includeFullFiles?: boolean }
  ): Observable<DraftDetail> {
    let p = new HttpParams();
    if (projectDirectory) p = p.set('projectDirectory', projectDirectory);
    if (commitId) p = p.set('commitId', commitId);
    if (opts?.includeFullFiles !== undefined) {
      p = p.set('includeFullFiles', String(opts.includeFullFiles));
    }
    return this.http.get<DraftDetail>(`${backendUrl}/drafts/${encodeURIComponent(draftId)}`, { params: p });
  }

  applyDraft(draftId: string, projectDirectory?: string, commitId?: string): Observable<Record<string, any>> {
    return this.http.post<Record<string, any>>(
      `${backendUrl}/drafts/${encodeURIComponent(draftId)}/apply`,
      { projectDirectory, commitId }
    );
  }

  revertDraftApply(draftId: string, applyId: string, projectDirectory?: string, note?: string): Observable<Record<string, any>> {
    return this.http.post<Record<string, any>>(
      `${backendUrl}/drafts/${encodeURIComponent(draftId)}/revert`,
      { applyId, projectDirectory, note }
    );
  }

  rebaseDraft(draftId: string, projectDirectory?: string, note?: string): Observable<Record<string, any>> {
    return this.http.post<Record<string, any>>(
      `${backendUrl}/drafts/${encodeURIComponent(draftId)}/rebase`,
      { projectDirectory, note }
    );
  }

  discardDraft(draftId: string, projectDirectory?: string, note?: string): Observable<Record<string, any>> {
    return this.http.post<Record<string, any>>(
      `${backendUrl}/drafts/${encodeURIComponent(draftId)}/discard`,
      { projectDirectory, note }
    );
  }

  // ── Code Reviews & Inline Comments ─────────────────────────────────────────
  // Reviews are stored per project in <project>/.kompile/code-reviews, so every call names the
  // project (sent as the projectDirectory query parameter; the server answers 400 without it).

  private reviewParams(projectDirectory: string): HttpParams {
    return new HttpParams().set('projectDirectory', projectDirectory);
  }

  getReview(targetType: ReviewTargetType, targetId: string, projectDirectory: string): Observable<CodeReview> {
    return this.http.get<CodeReview>(
      `${backendUrl}/code-reviews/${targetType}/${encodeURIComponent(targetId)}`,
      { params: this.reviewParams(projectDirectory) }
    );
  }

  submitDecision(
    targetType: ReviewTargetType,
    targetId: string,
    status: ReviewStatus,
    summary: string,
    projectDirectory: string
  ): Observable<CodeReview> {
    return this.http.put<CodeReview>(
      `${backendUrl}/code-reviews/${targetType}/${encodeURIComponent(targetId)}/decision`,
      { status, summary, projectDirectory },
      { params: this.reviewParams(projectDirectory) }
    );
  }

  setFileViewed(
    targetType: ReviewTargetType,
    targetId: string,
    filePath: string,
    viewed: boolean,
    projectDirectory: string
  ): Observable<CodeReview> {
    return this.http.put<CodeReview>(
      `${backendUrl}/code-reviews/${targetType}/${encodeURIComponent(targetId)}/files/viewed`,
      { filePath, viewed, projectDirectory },
      { params: this.reviewParams(projectDirectory) }
    );
  }

  addComment(
    targetType: ReviewTargetType,
    targetId: string,
    payload: {
      filePath?: string;
      side?: string;
      lineNumber?: number;
      hunkHeader?: string;
      entryId?: string;
      body: string;
      projectDirectory: string;
    }
  ): Observable<CodeReview> {
    return this.http.post<CodeReview>(
      `${backendUrl}/code-reviews/${targetType}/${encodeURIComponent(targetId)}/comments`,
      payload,
      { params: this.reviewParams(payload.projectDirectory) }
    );
  }

  updateComment(
    targetType: ReviewTargetType,
    targetId: string,
    commentId: string,
    payload: { body?: string; resolved?: boolean; replyBody?: string },
    projectDirectory: string
  ): Observable<CodeReview> {
    return this.http.patch<CodeReview>(
      `${backendUrl}/code-reviews/${targetType}/${encodeURIComponent(targetId)}/comments/${encodeURIComponent(commentId)}`,
      payload,
      { params: this.reviewParams(projectDirectory) }
    );
  }

  deleteComment(
    targetType: ReviewTargetType,
    targetId: string,
    commentId: string,
    projectDirectory: string
  ): Observable<CodeReview> {
    return this.http.delete<CodeReview>(
      `${backendUrl}/code-reviews/${targetType}/${encodeURIComponent(targetId)}/comments/${encodeURIComponent(commentId)}`,
      { params: this.reviewParams(projectDirectory) }
    );
  }

  // ── GitHub Pull Requests ───────────────────────────────────────────────────
  // Import a PR into the project's reviews and publish the local review back. The server runs
  // `kompile github pr ...`, which reads the named github credential from ~/.kompile/auth.json;
  // only the credential NAME ever crosses this API. Inline comments, decisions and viewed files
  // use the generic review endpoints with targetType 'github-pr' and targetId 'owner:repo:number'.

  listGitHubPulls(projectDirectory: string): Observable<{ reviews: CodeReview[] }> {
    return this.http.get<{ reviews: CodeReview[] }>(
      `${backendUrl}/code-reviews/github`, { params: this.reviewParams(projectDirectory) });
  }

  getGitHubPull(projectDirectory: string, targetId: string): Observable<GitHubPullResult> {
    return this.http.get<GitHubPullResult>(
      `${backendUrl}/code-reviews/github/pull`,
      { params: this.reviewParams(projectDirectory).set('targetId', targetId) });
  }

  importGitHubPull(projectDirectory: string, ref: string, credential?: string): Observable<GitHubPullResult> {
    return this.http.post<GitHubPullResult>(
      `${backendUrl}/code-reviews/github/import`,
      { projectDirectory, ref, credential: credential || null });
  }

  publishGitHubReview(
    projectDirectory: string,
    targetId: string,
    event?: GitHubReviewEvent | null,
    body?: string | null
  ): Observable<GitHubPullResult> {
    return this.http.post<GitHubPullResult>(
      `${backendUrl}/code-reviews/github/publish`,
      { projectDirectory, targetId, event: event || null, body: body || null });
  }

  // ── Structural Code Index ──────────────────────────────────────────────────

  getCodeIndexStatus(projectDirectory?: string, projectId?: string): Observable<CodeIndexStatus> {
    let p = new HttpParams();
    if (projectDirectory) p = p.set('projectDirectory', projectDirectory);
    if (projectId) p = p.set('projectId', projectId);
    return this.http.get<CodeIndexStatus>(`${backendUrl}/coding/code-index/status`, { params: p });
  }

  searchCodeIndex(query: string, entityType?: string, projectDirectory?: string, projectId?: string, limit = 50): Observable<{ projectId: string; indexed: boolean; results: Record<string, any>[]; error?: string }> {
    let p = new HttpParams().set('query', query).set('limit', String(limit));
    if (entityType) p = p.set('entityType', entityType);
    if (projectDirectory) p = p.set('projectDirectory', projectDirectory);
    if (projectId) p = p.set('projectId', projectId);
    return this.http.get<any>(`${backendUrl}/coding/code-index/search`, { params: p });
  }

  getCodeIndexFile(filePath: string, projectDirectory?: string, projectId?: string): Observable<any> {
    let p = new HttpParams().set('filePath', filePath);
    if (projectDirectory) p = p.set('projectDirectory', projectDirectory);
    if (projectId) p = p.set('projectId', projectId);
    return this.http.get<any>(`${backendUrl}/coding/code-index/file`, { params: p });
  }

  getImpact(filePaths: string[], projectDirectory?: string, projectId?: string): Observable<ImpactReportResponse> {
    let p = new HttpParams();
    for (const f of filePaths) {
      p = p.append('filePaths', f);
    }
    if (projectDirectory) p = p.set('projectDirectory', projectDirectory);
    if (projectId) p = p.set('projectId', projectId);
    return this.http.get<ImpactReportResponse>(`${backendUrl}/coding/code-index/impact`, { params: p });
  }

  // ── File Context (file_context / file_note MCP parity) ─────────────────────

  getFileContext(filePath: string, projectDirectory?: string, projectId?: string): Observable<FileContextResponse> {
    let p = new HttpParams().set('filePath', filePath);
    if (projectDirectory) p = p.set('projectDirectory', projectDirectory);
    if (projectId) p = p.set('projectId', projectId);
    return this.http.get<FileContextResponse>(`${backendUrl}/coding/code-index/file-context`, { params: p });
  }

  addFileNote(payload: {
    filePath: string;
    content: string;
    author?: string;
    sessionId?: string;
    projectDirectory?: string;
    projectId?: string;
  }): Observable<FileNoteMutationResponse> {
    return this.http.post<FileNoteMutationResponse>(`${backendUrl}/coding/code-index/file-context/notes`, payload);
  }

  deleteFileNote(
    noteId: string,
    filePath: string,
    projectDirectory?: string,
    projectId?: string
  ): Observable<FileNoteMutationResponse> {
    let p = new HttpParams().set('filePath', filePath);
    if (projectDirectory) p = p.set('projectDirectory', projectDirectory);
    if (projectId) p = p.set('projectId', projectId);
    return this.http.delete<FileNoteMutationResponse>(
      `${backendUrl}/coding/code-index/file-context/notes/${encodeURIComponent(noteId)}`,
      { params: p }
    );
  }

  // ── Build Browser (Build Provenance) ───────────────────────────────────────

  listBuilds(params: BuildQueryParams = {}): Observable<BuildListResponse> {
    let p = new HttpParams();
    if (params.projectDirectory) p = p.set('projectDirectory', params.projectDirectory);
    if (params.sessionId) p = p.set('sessionId', params.sessionId);
    if (params.buildTool) p = p.set('buildTool', params.buildTool);
    if (params.status) p = p.set('status', params.status);
    if (params.branch) p = p.set('branch', params.branch);
    if (params.commit) p = p.set('commit', params.commit);
    if (params.query) p = p.set('query', params.query);
    if (params.sortBy) p = p.set('sortBy', params.sortBy);
    if (params.sortDir) p = p.set('sortDir', params.sortDir);
    if (params.limit) p = p.set('limit', String(params.limit));
    return this.http.get<BuildListResponse>(`${backendUrl}/coding/builds`, { params: p });
  }

  getBuildDetail(id: string, projectDirectory?: string): Observable<BuildDetailView> {
    let p = new HttpParams();
    if (projectDirectory) p = p.set('projectDirectory', projectDirectory);
    return this.http.get<BuildDetailView>(`${backendUrl}/coding/builds/${encodeURIComponent(id)}`, { params: p });
  }

  // ── Test Milestones Browser ────────────────────────────────────────────────

  listMilestones(params: MilestoneQueryParams = {}): Observable<MilestoneListResponse> {
    let p = new HttpParams();
    if (params.projectDirectory) p = p.set('projectDirectory', params.projectDirectory);
    if (params.sessionId) p = p.set('sessionId', params.sessionId);
    if (params.module) p = p.set('module', params.module);
    if (params.outcome) p = p.set('outcome', params.outcome);
    if (params.source) p = p.set('source', params.source);
    if (params.framework) p = p.set('framework', params.framework);
    if (params.branch) p = p.set('branch', params.branch);
    if (params.commit) p = p.set('commit', params.commit);
    if (params.kind) p = p.set('kind', params.kind);
    if (params.tag) p = p.set('tag', params.tag);
    if (params.query) p = p.set('query', params.query);
    if (params.sortBy) p = p.set('sortBy', params.sortBy);
    if (params.sortDir) p = p.set('sortDir', params.sortDir);
    if (params.limit) p = p.set('limit', String(params.limit));
    return this.http.get<MilestoneListResponse>(`${backendUrl}/coding/milestones`, { params: p });
  }

  getMilestoneDetail(id: string, projectDirectory?: string): Observable<TestMilestoneDetailView> {
    let p = new HttpParams();
    if (projectDirectory) p = p.set('projectDirectory', projectDirectory);
    return this.http.get<TestMilestoneDetailView>(
      `${backendUrl}/coding/milestones/${encodeURIComponent(id)}`,
      { params: p }
    );
  }

  listMilestonesForSession(sessionId: string): Observable<TestMilestoneView[]> {
    return this.http.get<TestMilestoneView[]>(
      `${backendUrl}/coding/milestones/sessions/${encodeURIComponent(sessionId)}`
    );
  }

  // ── Script Run Browser & Script Registry ───────────────────────────────────

  listScriptRuns(params: ScriptRunQueryParams = {}): Observable<ScriptRunListResponse> {
    let p = new HttpParams();
    if (params.projectDirectory) p = p.set('projectDirectory', params.projectDirectory);
    if (params.sessionId) p = p.set('sessionId', params.sessionId);
    if (params.scriptName) p = p.set('scriptName', params.scriptName);
    if (params.interpreter) p = p.set('interpreter', params.interpreter);
    if (params.status) p = p.set('status', params.status);
    if (params.cached !== undefined) p = p.set('cached', String(params.cached));
    if (params.source) p = p.set('source', params.source);
    if (params.query) p = p.set('query', params.query);
    if (params.sortBy) p = p.set('sortBy', params.sortBy);
    if (params.sortDir) p = p.set('sortDir', params.sortDir);
    if (params.limit) p = p.set('limit', String(params.limit));
    return this.http.get<ScriptRunListResponse>(`${backendUrl}/coding/scripts/runs`, { params: p });
  }

  getScriptRunDetail(id: string, projectDirectory?: string): Observable<ScriptRunDetailView> {
    let p = new HttpParams();
    if (projectDirectory) p = p.set('projectDirectory', projectDirectory);
    return this.http.get<ScriptRunDetailView>(
      `${backendUrl}/coding/scripts/runs/${encodeURIComponent(id)}`,
      { params: p }
    );
  }

  listRegisteredScripts(projectDirectory?: string): Observable<RegisteredScriptView[]> {
    let p = new HttpParams();
    if (projectDirectory) p = p.set('projectDirectory', projectDirectory);
    return this.http.get<RegisteredScriptView[]>(`${backendUrl}/coding/scripts/registry`, { params: p });
  }
}

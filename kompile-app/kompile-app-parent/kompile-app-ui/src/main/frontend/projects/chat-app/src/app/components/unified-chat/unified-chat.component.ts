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

import { Component, OnInit, OnDestroy, OnChanges, Input, Output, EventEmitter, ViewChild, ElementRef, AfterViewChecked, AfterViewInit, ChangeDetectionStrategy, ChangeDetectorRef, NgZone, HostListener, Optional, Inject, TemplateRef } from '@angular/core';
import { ActivatedRoute, Router } from '@angular/router';
import { DomSanitizer, SafeHtml } from '@angular/platform-browser';
import { HttpClient, HttpContext } from '@angular/common/http';
import { SKIP_ERROR_SNACKBAR } from '@shared/services/http-error.interceptor';
import { MatDialog } from '@angular/material/dialog';
import { MatSnackBar } from '@angular/material/snack-bar';
import { Subject, Subscription, fromEvent, firstValueFrom } from 'rxjs';
import { throttleTime, takeUntil, filter } from 'rxjs/operators';
import { ConfirmDialogComponent, ConfirmDialogData } from '@shared/components/confirm-dialog/confirm-dialog.component';
import { CommandConfigDialogComponent, CommandConfigDialogData } from '../command-config-dialog/command-config-dialog.component';
import { CliAuthDialogComponent, CliAuthDialogData, CliAuthDialogResult, CliAuthDialogTab } from '../cli-auth-dialog/cli-auth-dialog.component';
import { ChatModelSelectorComponent, ChatSessionMetadata } from '../chat-model-selector/chat-model-selector.component';
import { LocalModelServerInfo, LocalModelsStatusResponse } from '../sources-page/sources-page.service';
import { isCostCommand } from '../cost-report/cost-report.component';
import { isDashboardCommand } from '../dashboard-report/dashboard-report.component';
import { ChatActivity, chatActivity, IDLE_CHAT_ACTIVITY, runStatusShortLabel } from '../chat-activity-indicator/chat-activity-indicator.component';
import { groupHarnessProcesses, HarnessProcessGroup, HarnessProcessView, harnessAgentIdentity, harnessAgentUsage, harnessAgentDetails, isHarnessAgent } from './harness-processes';
import { ChatHostContext, ChatHostEvent, ChatHostEventDetail, snapshotChatHostContext } from './chat-host-context';
import { progressReportPosted } from './progress-report-notice';
import { StickyBottomScrollDirective } from './sticky-bottom-scroll.directive';
export type { ChatHostContext, ChatHostEvent } from './chat-host-context';

// Services
import { isHarnessBackendMode } from '@shared/services/config.service';
import { ServiceEndpointRouter, siblingUrlForBrowser } from '@shared/services/service-endpoint-routing';
import { ConversationalRagService } from '@shared/services/conversational-rag.service';
import { LocalAgentChatService, projectProductToolPresentations, ChatLeaseState, ContextBudget, CompactChatResponse, HarnessActivity, HarnessControlAction, HarnessControlReply, HarnessPromptContext, HarnessRunClosedError, HarnessRunStatus, WorkflowTeam } from '@shared/services/local-agent-chat.service';
import { AgentService, HarnessSlashSubcommand, UsageRegressionAlarm } from '@shared/services/agent.service';
import { BrowserWebGpuChatMessage, BrowserWebGpuChatService, BrowserWebGpuState } from '../../services/browser-webgpu-chat.service';
import { ChatStorageService } from '@shared/services/chat-storage.service';
import { ChatHistoryService, ChatMessageDto } from '@shared/services/chat-history.service';
import {
  DEFAULT_VOICE_PLAYBACK_SETTINGS,
  RealTimeAudioStreamService,
  VoiceExecutionMode,
  VoiceModelOption,
  VoicePeerOption,
  VoicePlaybackEngine,
  VoicePlaybackSettings,
  VoicePlaybackStatus,
} from '../../services/real-time-audio-stream.service';
import {
  ComputerPermissionLevel,
  HarnessComputerService,
  RemoteComputerResponse
} from '../../services/harness-computer.service';
import { CliTranscriptService, CliSessionSummary, CliTranscriptDetail, CliSourceInfo, ChatSyncStatus } from '@shared/services/cli-transcript.service';
import { FolderService } from '@shared/services/folder.service';
import { ModelContextService } from '@shared/services/model-context.service';
import { WebSocketService } from '@shared/services/websocket.service';
import { SystemPromptService } from '@shared/services/system-prompt.service';
import { SystemPrompt } from '@shared/models/system-prompt.models';
import { MarkdownRendererService, MessageSegment, ToolCallView, ToolPresentationRegistration } from '@shared/services/markdown-renderer.service';
import { MonitorEvent } from '@shared/models/monitor-models';

// Models
import {
  ConversationalRagOptions,
  ProductDisplayTurn,
  ToolPresentation,
  RetrievedDocument,
  Citation,
  SearchType,
  DEFAULT_RAG_OPTIONS,
  RerankerConfig,
  RerankerType,
  DEFAULT_RERANKER_CONFIG,
  RERANKER_TYPES,
  RerankerTypeInfo,
  AgentProvider,
  ApiAgentConfigRequest,
  ChatErrorDiagnostics,
  ErrorLogReference,
  LocalAgentSession,
  CommandMessageMetadata,
  CommandEventData,
  CommandOutcome,
  RagServiceStatus,
  ChatFolder,
  ActiveModelContext,
  MessageAttachment,
  ToolUseEvent,
  TokenMetrics
} from '@shared/models/api-models';
import { ReasoningTrailDto } from '@shared/services/kb-grounding.service';

// Unit conversions and display scales.
const MILLISECONDS_PER_SECOND = 1_000;
const SECONDS_PER_MINUTE = 60;
const MINUTES_PER_HOUR = 60;
const HOURS_PER_DAY = 24;
const MILLISECONDS_PER_DAY = MILLISECONDS_PER_SECOND * SECONDS_PER_MINUTE * MINUTES_PER_HOUR * HOURS_PER_DAY;
const DAYS_PER_WEEK = 7;
const THOUSAND = 1_000;
const MILLION = 1_000_000;
const BYTES_PER_MIB = 1024 * 1024;

// UI timing (milliseconds). Keep unrelated timings separate even when values match.
const COPY_FEEDBACK_DURATION_MS = 2_000;
const SOURCE_HIGHLIGHT_DURATION_MS = 2_000;
const SYNC_POLL_INTERVAL_MS = 2_000;
const SYNC_COMPLETE_DURATION_MS = 5_000;
const SCROLL_THROTTLE_MS = 100;
const INITIAL_VIEWPORT_CHECK_DELAY_MS = 100;
const FOLLOW_UP_VIEWPORT_CHECK_DELAY_MS = 500;
const STREAMING_UPDATE_INTERVAL_MS = 300;
const SESSION_NAME_FOCUS_DELAY_MS = 50;
const INFO_SNACKBAR_DURATION_MS = 3_000;
const ERROR_SNACKBAR_DURATION_MS = 4_000;
const IMPORT_ERROR_SNACKBAR_DURATION_MS = 5_000;

// Chat defaults and limits.
const DEFAULT_API_AGENT_TEMPERATURE = 0.7;
const DEFAULT_API_AGENT_MAX_TOKENS = 4_096;
const DEFAULT_TIMEOUT_SECONDS = 0;
const ESTIMATED_CHARS_PER_TOKEN = 4;
const DEFAULT_COMPACT_TRIGGER_RATIO = 0.8;
const VIEWPORT_FILL_TOLERANCE_PX = 50;
const SESSION_PREVIEW_MAX_CHARS = 50;
const MAX_RENDER_CACHE_ENTRIES = 500;
const MAX_RENDER_CACHE_CEILING = 4_000;
const INITIAL_WORKSPACE_TRANSCRIPT_PAGE_SIZE = 15;
const OLDER_WORKSPACE_TRANSCRIPT_PAGE_SIZE = 25;
const MAX_CLIENT_TRANSCRIPT_CACHE_ENTRIES = 24;

interface CachedWorkspaceTranscriptPage {
  fingerprint: string;
  messages: UnifiedMessage[];
  startIndex: number;
  totalTurns: number;
  hasMore: boolean;
  metadata: any;
  liveCliAcceptingInput: boolean;
  liveQueuedMessages: string[];
  externallyActive: boolean;
  activeReason: string | null;
}
const MAX_ATTACHMENTS_PER_TURN = 8;
const MAX_ATTACHMENT_MIB = 5;
const MAX_TOTAL_ATTACHMENT_MIB = 20;
const MAX_ATTACHMENT_BYTES = MAX_ATTACHMENT_MIB * BYTES_PER_MIB;
const MAX_TOTAL_ATTACHMENT_BYTES = MAX_TOTAL_ATTACHMENT_MIB * BYTES_PER_MIB;

// Unified message interface
interface UnifiedMessage extends CommandMessageMetadata {
  id: string;                      // Client-side ID for React-style tracking
  dbId?: number;                   // Database ID for backend operations (0 or undefined = not saved)
  role: 'user' | 'assistant' | 'system';
  content: string;
  timestamp: Date;
  isStreaming?: boolean;
  /** True when the model hit its per-turn output limit and still has more output to generate. */
  hasMoreOutput?: boolean;
  error?: boolean;
  errorDiagnostics?: ChatErrorDiagnostics;
  diagnosticsExpanded?: boolean;
  activeErrorLogIndex?: number;
  liveErrorLogOutput?: string;
  liveErrorLogPath?: string;
  liveErrorLogMeta?: string;
  liveErrorLogLoading?: boolean;
  liveErrorLogError?: string;
  liveErrorLogTail?: number;

  // System-message flavor: monitor wake-ups keep their "Monitor" label, compaction
  // notices render as an in-flow divider banner instead of a chat bubble.
  kind?: 'monitor' | 'compaction' | 'notice';
  compaction?: {
    tokensBefore: number;
    tokensAfter: number;
    contextWindow: number;
    model?: string;
    summary?: string;
    usedFallback?: boolean;
  };

  // RAG-specific fields
  documents?: RetrievedDocument[];
  documentsExpanded?: boolean;
  metrics?: {
    totalMs: number;
    retrievalMs: number;
    generationMs: number;
    documentsRetrieved: number;
  };
  ragMetrics?: {
    retrievalMs: number;
    documentsRetrieved: number;
  };
  queryInfo?: {
    originalQuery: string;
    rewrittenQuery: string;
    wasRewritten: boolean;
    intent?: string;
    expanded?: boolean;
  };

  // Agent-specific fields
  agent?: AgentProvider;
  sources?: any[];
  _sourcesExpanded?: boolean;
  reasoningTrails?: ReasoningTrailDto[];
  /** Kompile harness tool calls in run order; each renders as the CLI's row where it ran. */
  toolUses?: ToolUseEvent[];
  latencyMs?: number;
  tokenCount?: number;
  attachments?: MessageAttachment[];
  /** True when the user cancelled streaming before the response completed */
  stopped?: boolean;
  tokenMetrics?: TokenMetrics;
  promptContext?: HarnessPromptContext & { expanded?: boolean };
}

// Session for persistence
interface ChatSession {
  id: string;
  name: string;
  autoTitle?: boolean;
  titleManuallySet?: boolean;
  messages: UnifiedMessage[];
  createdAt: string;
  updatedAt: string;
  archived?: boolean;
  agentName?: string;
  conversationId?: string; // For RAG conversation tracking
  source?: string; // Source badge: kompile, claude-code, opencode, codex, qwen
  synced?: boolean; // True if loaded from backend (not localStorage)
  messageCount?: number; // Message count from backend (avoids loading full messages)
  harnessRunStartIndex?: number; // replay replaces only this run's messages
}

@Component({
  standalone: false,
  selector: 'app-unified-chat',
  templateUrl: './unified-chat.component.html',
  styleUrls: ['./unified-chat.component.css', './unified-chat.component.scss'],
  changeDetection: ChangeDetectionStrategy.OnPush
})
export class UnifiedChatComponent implements OnInit, OnDestroy, OnChanges, AfterViewChecked, AfterViewInit {
  @Input() workingDirectory?: string;
  @Input() workspaceChat?: {
    id: string;
    name: string;
    nativeSource?: string | null;
    framework?: string | null;
    model?: string | null;
    route?: string | null;
  };
  /** Angular template owned by the host. Markdown never supplies templates/components. */
  @Input() toolPresentationTemplate?: TemplateRef<{ $implicit: ToolPresentation; toolCall?: ToolCallView }>;
  private presentationRegistrations: readonly ToolPresentationRegistration[] = [];
  @Input() set toolPresentationRegistrations(value: readonly ToolPresentationRegistration[]) {
    this.presentationRegistrations = value || [];
    this.segmentCache.clear(); this.toolCallViews = new WeakMap();
  }
  private mounted = false;
  private managedContext?: ChatHostContext;
  /** Fixed for this view's lifetime. A host must remount to select a different chat. */
  @Input() set hostContext(value: ChatHostContext | undefined) {
    const snapshot = value === undefined ? undefined : snapshotChatHostContext(value);
    if (this.mounted && JSON.stringify(snapshot) !== JSON.stringify(this.managedContext)) {
      throw new Error('ChatHostContext cannot change while mounted; remount the chat view');
    }
    if (JSON.stringify(snapshot) !== JSON.stringify(this.managedContext)) {
      this.segmentCache.clear(); this.toolCallViews = new WeakMap();
    }
    this.managedContext = snapshot;
  }
  get hostContext(): ChatHostContext | undefined { return this.managedContext; }
  get managedEmbedding(): boolean { return !!this.managedContext; }
  private get sessionChat(): { readonly id: string; readonly name: string } | undefined {
    return this.hostContext?.chat || this.workspaceChat;
  }
  @Output() hostEvent = new EventEmitter<ChatHostEvent>();
  @Output() browserWebGpuStateChange = new EventEmitter<BrowserWebGpuState>();
  @Output() browserWebGpuExited = new EventEmitter<void>();
  private pendingBrowserWebGpuModel: string | null = null;
  @Input() set browserWebGpuModel(value: string | null | undefined) {
    const trimmed = (value || '').trim();
    if (!trimmed) {
      this.pendingBrowserWebGpuModel = null;
      if (this.browserWebGpuModelId) {
        this.exitBrowserWebGpuMode(true);
      }
      return;
    }
    if (!this.mounted) {
      this.pendingBrowserWebGpuModel = trimmed;
      return;
    }
    this.pendingBrowserWebGpuModel = null;
    this.activateBrowserWebGpuModel(trimmed);
  }
  private hostRunId?: string;
  // Replay can repeat terminal cards. Bound the view-local dedupe ledger; host event IDs remain stable.
  private readonly hostEventKeys = new Set<string>();

  private pinHostAgent(): void {
    const context = this.hostContext;
    if (!context) return;
    // Only the name is a request selector. Availability/capabilities are enforced by the server,
    // not discovered through the generic persona/provider catalog in a managed product.
    this.selectedAgent = { name: context.agentName, displayName: context.agentName,
      agentType: 'HARNESS', command: '', skipPermissionsFlag: '', skipPermissions: false,
      args: [], environment: {}, available: true, isDefault: false, description: '' };
    this.agents = [this.selectedAgent];
    this.skipPermissions = false;
  }

  private emitHostEvent(detail: ChatHostEventDetail): void {
    const context = this.hostContext;
    if (!context || this.harnessViewDestroyed || this.currentSession?.id !== context.chat.id) return;
    const key = detail.type === 'tool' ? `tool:${detail.runId}:${detail.callId}` : JSON.stringify(detail);
    if (detail.type !== 'readiness' && this.hostEventKeys.has(key)) return;
    if (detail.type !== 'readiness') this.hostEventKeys.add(key);
    if (this.hostEventKeys.size > 1024) this.hostEventKeys.delete(this.hostEventKeys.values().next().value!);
    this.hostEvent.emit({ ...detail, productId: context.productId, sessionId: context.chat.id,
      agentName: context.agentName });
  }

  private observeHostRun(): void {
    if (!this.managedEmbedding) return;
    const bookmark = this.reconnectBookmark;
    if (bookmark?.runId) {
      this.hostRunId = bookmark.runId;
      this.emitHostEvent({ type: 'run', runId: bookmark.runId, status: 'attached' });
    }
  }

  /** Call ids already announced, so card updates and the final message never repeat a notice. */
  private readonly announcedProgressReports = new Set<string>();

  /**
   * A progress report the agent posts mid-run is announced as it lands; View puts
   * /progress-reports in the input instead of sending it, so a running turn is not interrupted.
   */
  private announceProgressReports(calls: ToolUseEvent[]): void {
    if (this.managedEmbedding) return;
    for (const call of calls) {
      if (!call.callId || this.announcedProgressReports.has(call.callId)) continue;
      const label = progressReportPosted(call);
      if (label === null) continue;
      this.announcedProgressReports.add(call.callId);
      if (this.announcedProgressReports.size > 256) {
        this.announcedProgressReports.delete(this.announcedProgressReports.values().next().value!);
      }
      this.snackBar.open(`Progress report posted: ${label}`, 'View', { duration: INFO_SNACKBAR_DURATION_MS })
        .onAction().subscribe(() => this.selectSlashCommand('/progress-reports'));
    }
  }

  private emitHostToolCompletions(calls: ToolUseEvent[]): void {
    if (!this.managedEmbedding) return;
    this.observeHostRun();
    if (!this.hostRunId) return;
    for (const call of calls) {
      if (call.status !== 'completed' || !call.callId || typeof call.ok !== 'boolean') continue;
      this.emitHostEvent({ type: 'tool', runId: this.hostRunId, callId: call.callId,
        toolName: call.toolName || call.tool, status: 'completed', ok: call.ok });
    }
  }
  @Output() workspaceNewChat = new EventEmitter<void>();
  @Output() cliAuthRequested = new EventEmitter<string>();
  @Input() viewActive = true;
  private readonly sessionConfigOpener = () => this.openCommandConfig();

  /** Re-run live model catalog discovery (for example after completing `kompile auth login`). */
  refreshModelCatalog(): void {
    this.modelSelector?.refreshModels();
  }

  /** Open the CLI-backed Provider Accounts & Sign-In dialog and refresh models/capabilities if credentials or paths changed. */
  openCliAuth(provider?: string, tab?: CliAuthDialogTab): void {
    if (!this.dialog) {
      this.cliAuthRequested.emit(provider || '');
      return;
    }
    this.dialog.open<CliAuthDialogComponent, CliAuthDialogData, CliAuthDialogResult>(CliAuthDialogComponent, {
      data: { provider: provider?.trim() || undefined, tab },
      width: '780px',
      maxWidth: '95vw'
    }).afterClosed().subscribe(result => {
      if (result?.changed) {
        this.refreshModelCatalog();
        this.refreshAgents();
      }
    });
  }

  get isSetupRequiredError(): boolean {
    const msg = (this.agentsError || '').toLowerCase();
    return msg.includes('chat --setup')
      || msg.includes('no standard chat configuration')
      || msg.includes('no chat provider configured')
      || msg.includes('provider/model is incomplete');
  }

  transcriptMetadata: ChatSessionMetadata | null = null;
  selectedRouteState: {
    vendor?: string;
    vendorDisplay?: string;
    model?: string;
    thinking?: string;
  } | null = null;
  private userExplicitlyPickedModel = false;

  get isThirdPartyWorkspaceChat(): boolean {
    return Boolean(this.workspaceChat?.nativeSource);
  }

  get sessionMetadataRows(): Array<{ label: string; value: string }> {
    const meta = this.transcriptMetadata;
    const picked = this.selectedRouteState;
    const isNativeChat = this.isThirdPartyWorkspaceChat;
    const rows: Array<{ label: string; value: string }> = [];
    const add = (label: string, value: string | null | undefined): void => {
      const trimmed = (value || '').trim();
      if (trimmed) rows.push({ label, value: trimmed });
    };

    const sourceDisplay = (meta?.sourceDisplayName || this.externalNativeSourceLabel || '').trim();
    const sourceId = (meta?.source || this.workspaceChat?.nativeSource || '').trim();
    if (sourceDisplay && sourceId && sourceDisplay.toLowerCase() !== sourceId.toLowerCase()) {
      add('Source', `${sourceDisplay} (${sourceId})`);
    } else {
      add('Source', sourceDisplay || sourceId);
    }

    const model = this.userExplicitlyPickedModel
      ? (picked?.model || meta?.model || this.workspaceChat?.model)
      : (isNativeChat
        ? (meta?.model || picked?.model || this.workspaceChat?.model)
        : (picked?.model || meta?.model || this.workspaceChat?.model));
    add('Model', model);

    const provider = this.userExplicitlyPickedModel
      ? (picked?.vendorDisplay || picked?.vendor || meta?.provider)
      : (isNativeChat
        ? (meta?.provider || picked?.vendorDisplay || picked?.vendor)
        : (picked?.vendorDisplay || picked?.vendor || meta?.provider));
    add('Provider', provider);

    const thinking = this.userExplicitlyPickedModel
      ? (picked?.thinking || meta?.thinkingLevel)
      : (isNativeChat
        ? (meta?.thinkingLevel || picked?.thinking)
        : (picked?.thinking || meta?.thinkingLevel));
    add('Thinking', thinking);

    add('Framework', meta?.framework || this.workspaceChat?.framework);
    add('Route', meta?.route || this.workspaceChat?.route);
    add('Git branch', meta?.gitBranch);
    add('Session ID', this.currentSession?.id || this.workspaceChat?.id);
    add('Directory', this.workingDirectory);
    return rows;
  }

  activeLocalServers: LocalModelServerInfo[] = [];
  activeLocalServersLoading = false;
  unloadingLocalModelId = '';
  private localServersSub?: Subscription;

  // In-browser WebGPU + WebAssembly local chat mode (?provider=browser-webgpu&model=<id>)
  browserWebGpuModelId: string | null = null;
  browserWebGpuState: BrowserWebGpuState | null = null;

  private isKompileLocalRoute(vendor?: string | null): boolean {
    const normalized = (vendor || '').trim().toLowerCase();
    return normalized === 'kompile-local' || normalized === 'local' || normalized === 'local-serving';
  }

  isSelectedLocalModel(modelId: string): boolean {
    if (!modelId || !this.isKompileLocalRoute(this.selectedRouteState?.vendor)) return false;
    return (this.selectedRouteState?.model || '').trim().toLowerCase() === modelId.trim().toLowerCase();
  }

  refreshActiveLocalServers(): void {
    if (this.managedEmbedding || this.harnessViewDestroyed) return;
    this.localServersSub?.unsubscribe();
    this.activeLocalServersLoading = true;
    const url = `${this.agentChatService.backendUrl}/agents/chat/sources/local-models/status`;
    this.localServersSub = this.http.get<LocalModelsStatusResponse>(url, {
      context: new HttpContext().set(SKIP_ERROR_SNACKBAR, true)
    }).subscribe({
      next: status => {
        this.activeLocalServersLoading = false;
        this.activeLocalServers = (status?.runningServers || []).filter(s => !!s?.modelId);
        this.cdr.markForCheck();
      },
      error: () => {
        this.activeLocalServersLoading = false;
        this.cdr.markForCheck();
      }
    });
  }

  unloadActiveLocalModel(modelId: string): void {
    const target = (modelId || '').trim();
    if (!target || this.unloadingLocalModelId) return;
    this.unloadingLocalModelId = target;
    this.cdr.markForCheck();
    const url = `${this.agentChatService.backendUrl}/agents/chat/sources/local-models/stop`;
    this.http.post<{ ok?: boolean; error?: string }>(url, { modelId: target }).subscribe({
      next: res => {
        this.unloadingLocalModelId = '';
        if (res?.ok === false) {
          this.snackBar?.open(res.error || `Failed to unload ${target}`, 'Dismiss', { duration: 4000 });
        } else {
          this.activeLocalServers = this.activeLocalServers.filter(
            s => (s.modelId || '').trim().toLowerCase() !== target.toLowerCase()
          );
          this.snackBar?.open(`Unloaded local model ${target}`, 'OK', { duration: 3000 });
          this.refreshActiveLocalServers();
        }
        this.cdr.markForCheck();
      },
      error: err => {
        this.unloadingLocalModelId = '';
        this.snackBar?.open(err?.error?.error || err?.message || `Failed to unload ${target}`, 'Dismiss', { duration: 4000 });
        this.cdr.markForCheck();
      }
    });
  }

  useActiveLocalModel(modelId: string): void {
    const target = (modelId || '').trim();
    if (!target) return;
    this.selectModel(`kompile-local:${target}`);
  }

  private initBrowserWebGpuFromQuery(): void {
    if (this.browserWebGpuChat) {
      this.subscriptions.push(
        this.browserWebGpuChat.state$.subscribe(state => {
          this.browserWebGpuState = state;
          this.browserWebGpuStateChange.emit(state);
          this.cdr.markForCheck();
        })
      );
    }
    const applyParams = (provider: string | null, model: string | null) => {
      if ((provider || '').trim().toLowerCase() === 'browser-webgpu' && model && model.trim()) {
        this.activateBrowserWebGpuModel(model.trim());
      }
    };
    const initial = this.readCurrentQueryParams();
    applyParams(initial.get('provider'), initial.get('model'));
    if (this.pendingBrowserWebGpuModel) {
      const pending = this.pendingBrowserWebGpuModel;
      this.pendingBrowserWebGpuModel = null;
      this.activateBrowserWebGpuModel(pending);
    }
    if (this.route?.queryParamMap) {
      this.subscriptions.push(
        this.route.queryParamMap.subscribe(qpm => {
          applyParams(qpm.get('provider'), qpm.get('model'));
        })
      );
    }
  }

  activateBrowserWebGpuModel(modelId: string, forceRetry = false): void {
    const target = (modelId || '').trim();
    if (!target) return;
    const status = this.browserWebGpuState?.status;
    const alreadyActive = !forceRetry
      && this.browserWebGpuModelId === target
      && (status === 'compiling'
        || status === 'loading'
        || status === 'ready'
        || status === 'generating'
        || status === 'error');
    this.browserWebGpuModelId = target;
    this.selectedRouteState = {
      vendor: 'browser-webgpu',
      vendorDisplay: 'Browser WebGPU',
      model: target,
      thinking: 'default'
    };
    this.cdr.markForCheck();
    if (!alreadyActive && this.browserWebGpuChat) {
      void this.browserWebGpuChat.loadModel(target).catch(err => {
        const msg = err instanceof Error ? err.message : String(err);
        this.snackBar?.open(`Browser WebGPU load failed: ${msg}`, 'Dismiss', { duration: 5000 });
        this.cdr.markForCheck();
      });
    }
  }

  exitBrowserWebGpuMode(unload = true): void {
    const wasActive = !!this.browserWebGpuModelId;
    this.browserWebGpuModelId = null;
    if (unload) {
      this.browserWebGpuChat?.unloadModel();
    }
    if (wasActive) {
      this.browserWebGpuExited.emit();
    }
    this.cdr.markForCheck();
  }

  async clearBrowserWebGpuCache(): Promise<void> {
    const target = this.browserWebGpuState?.resolvedModelId || this.browserWebGpuModelId || undefined;
    const removed = await this.browserWebGpuChat?.clearCachedModel(target);
    this.snackBar?.open(
      removed ? 'Cleared locally cached WebGPU weights from browser storage.' : 'No local WebGPU cache found.',
      'Dismiss',
      { duration: 3500 }
    );
    this.cdr.markForCheck();
  }

  isInsecureWebGpuOrigin(): boolean {
    return typeof window !== 'undefined' && window.isSecureContext === false;
  }

  browserWebGpuRunnerUrl(modelId: string): string {
    const modelUrl = `/api/agents/chat/sources/local-models/web-runner/model?modelId=${encodeURIComponent(modelId)}`;
    return `/api/agents/chat/sources/local-models/web-runner/app/?model=${encodeURIComponent(modelUrl)}`;
  }

  private async sendBrowserWebGpuMessage(_content: string): Promise<void> {
    const modelId = this.browserWebGpuModelId;
    if (!modelId || !this.browserWebGpuChat) return;

    const assistantMessage: UnifiedMessage = {
      id: this.generateId(),
      role: 'assistant',
      content: '',
      timestamp: new Date(),
      isStreaming: true,
      agent: this.selectedAgent || undefined
    };
    this.messages.push(assistantMessage);
    this.isStreaming = true;
    this.updateCurrentSession();
    this.shouldScrollToBottom = true;
    this.cdr.detectChanges();

    const history: BrowserWebGpuChatMessage[] = [];
    if (this.systemPrompt?.trim()) {
      history.push({ role: 'system', content: this.systemPrompt.trim() });
    } else if (this.managedEmbedding) {
      const hostTitle = this.hostContext?.title || 'Elthoria';
      history.push({
        role: 'system',
        content: `You are the ${hostTitle} Game Master assistant. Respond clearly and help guide the tabletop RPG session.`
      });
    }
    for (const m of this.messages) {
      if (m === assistantMessage) continue;
      if (m.role === 'user' || m.role === 'assistant') {
        history.push({ role: m.role, content: m.content || '' });
      }
    }

    try {
      const stats = await this.browserWebGpuChat.generateStream(
        modelId,
        history,
        delta => {
          assistantMessage.content += delta;
          this.shouldScrollToBottom = true;
          this.cdr.markForCheck();
        }
      );
      if (stats.stoppedReason === 'aborted') {
        assistantMessage.stopped = true;
      }
    } catch (err) {
      const message = err instanceof Error ? err.message : String(err);
      assistantMessage.error = true;
      assistantMessage.content = assistantMessage.content
        ? `${assistantMessage.content}\n\nBrowser WebGPU error: ${message}`
        : `Browser WebGPU error: ${message}`;
    } finally {
      assistantMessage.isStreaming = false;
      this.isStreaming = false;
      this.lastLocalTurnEndedAt = Date.now();
      this.updateCurrentSession();
      this.shouldScrollToBottom = true;
      this.cdr.markForCheck();
    }
  }

  formatLocalServerStreamLoad(server: LocalModelServerInfo): string {
    const max = server?.maxStreams;
    const active = server?.activeStreams ?? server?.inFlightRequests ?? 0;
    const queued = server?.queuedStreams ?? 0;
    if (max && max > 1) {
      return queued > 0 ? `${active}/${max} streams · ${queued} queued` : `${active}/${max} streams`;
    }
    if (max === 1) {
      return queued > 0 ? `1 stream · ${queued} queued` : '1 stream';
    }
    return '';
  }

  formatLocalServerIdleCountdown(server: LocalModelServerInfo): string {
    if (server?.idleShutdownMs === 0) return 'stays loaded';
    const remaining = server?.idleRemainingMs;
    if (remaining === undefined || remaining === null || remaining < 0) return '';
    const totalSec = Math.ceil(remaining / 1000);
    if (totalSec < 60) return `idle ${totalSec}s`;
    const mins = Math.ceil(totalSec / 60);
    return `idle ${mins}m`;
  }

  onRouteStateChanged(state: { vendor?: string; vendorDisplay?: string; model?: string; thinking?: string }): void {
    const prevVendor = this.selectedRouteState?.vendor || '';
    const prevModel = this.selectedRouteState?.model || '';
    const normalizedVendor = (state?.vendor || '').trim().toLowerCase();
    if (normalizedVendor === 'browser-webgpu' && state?.model?.trim()) {
      this.selectedRouteState = state;
      this.activateBrowserWebGpuModel(state.model.trim());
    } else if (this.browserWebGpuModelId) {
      // Passive backend route hydration/polling from ChatModelSelector must not exit
      // an active in-browser WebGPU session; explicit model switches exit via selectModel().
      return;
    } else {
      this.selectedRouteState = state;
    }
    if (!this.managedEmbedding && (this.isKompileLocalRoute(state?.vendor) || this.activeLocalServers.length > 0)) {
      this.refreshActiveLocalServers();
    }
    if ((state?.vendor || '') !== prevVendor || (state?.model || '') !== prevModel) {
      this.refreshContextBudget(true);
    }
    this.cdr.markForCheck();
  }

  get activeChatModelDisplay(): { label: string; tooltip: string } | null {
    const meta = this.transcriptMetadata;
    const picked = this.selectedRouteState;
    const isNativeChat = Boolean(this.workspaceChat?.nativeSource);

    const model = this.userExplicitlyPickedModel
      ? (picked?.model || meta?.model || this.workspaceChat?.model || '')
      : (isNativeChat
        ? (meta?.model || picked?.model || this.workspaceChat?.model || '')
        : (picked?.model || meta?.model || this.workspaceChat?.model || ''));

    const vendor = this.userExplicitlyPickedModel
      ? (picked?.vendorDisplay || picked?.vendor || meta?.sourceDisplayName || meta?.provider || '')
      : (isNativeChat
        ? (meta?.sourceDisplayName || this.externalNativeSourceLabel || meta?.provider || picked?.vendorDisplay || picked?.vendor || '')
        : (picked?.vendorDisplay || picked?.vendor || meta?.provider || meta?.sourceDisplayName || ''));

    const thinking = this.userExplicitlyPickedModel
      ? (picked?.thinking || meta?.thinkingLevel || '')
      : (isNativeChat
        ? (meta?.thinkingLevel || picked?.thinking || '')
        : (picked?.thinking || meta?.thinkingLevel || ''));

    const parts: string[] = [];
    if (vendor && vendor.trim() && vendor.trim().toLowerCase() !== 'kompile') {
      parts.push(vendor.trim());
    }
    if (model && model.trim()) {
      parts.push(model.trim());
    }
    if (thinking && thinking.trim() && thinking.trim().toLowerCase() !== 'default' && thinking.trim().toLowerCase() !== 'off') {
      parts.push(thinking.trim());
    }
    if (!parts.length) {
      const fallbackRoute = (meta?.route || this.workspaceChat?.route || '').trim();
      if (!fallbackRoute) return null;
      return { label: fallbackRoute, tooltip: fallbackRoute };
    }
    const label = parts.join(' · ');
    const tooltipParts = [...parts];
    if (meta?.gitBranch) tooltipParts.push(`branch: ${meta.gitBranch}`);
    return { label, tooltip: tooltipParts.join(' · ') };
  }

  private closeUnclosedThinking(content: string): string {
    if (!content) return content;
    const lastOpen = content.lastIndexOf('<thinking>');
    if (lastOpen < 0) return content;
    const closeAfter = content.indexOf('</thinking>', lastOpen + '<thinking>'.length);
    return closeAfter < 0 ? content + '</thinking>' : content;
  }

  thinkingSummaryPreview(content: string | null | undefined): string {
    if (!content) return '';
    const firstLine = content
      .replace(/\*\*([^*]+)\*\*/g, '$1')
      .replace(/`([^`]+)`/g, '$1')
      .split(/\r?\n/)
      .map(line => line.trim())
      .find(line => line.length > 0) || '';
    if (!firstLine) return '';
    return firstLine.length > 90 ? firstLine.slice(0, 89).trimEnd() + '…' : firstLine;
  }

  /** True when a completed assistant message has thinking content but no text or tool output outside it. */
  isThinkingOnlyMessage(message: UnifiedMessage): boolean {
    if (!message || message.role !== 'assistant') return false;
    const segments = this.getMessageSegments(message);
    const hasThinking = segments.some(s => s.type === 'thinking' && s.content.trim().length > 0);
    if (!hasThinking) return false;
    const hasOtherOutput = segments.some(s =>
      (s.type === 'text' && s.content.trim().length > 0)
      || s.type === 'tool_call'
      || s.type === 'tool_use');
    return !hasOtherOutput;
  }

  /**
   * Keep thinking blocks expanded while streaming OR when the message has no other visible output,
   * so a model that hits its output limit mid-reasoning never collapses all of its output out of sight.
   */
  shouldKeepThinkingOpen(message: UnifiedMessage, segment: MessageSegment): boolean {
    if (segment?.isStreaming || message?.isStreaming) return true;
    return this.isThinkingOnlyMessage(message);
  }

  get externalNativeSourceLabel(): string | null {
    const src = (this.workspaceChat?.nativeSource || '').trim().toLowerCase();
    if (!src) return null;
    const labels: Record<string, string> = {
      'agy': 'Antigravity',
      'codex': 'Codex',
      'claude-code': 'Claude Code',
      'gemini': 'Gemini CLI',
      'qwen': 'Qwen Code',
      'opencode': 'OpenCode',
      'pi': 'Pi'
    };
    return labels[src] || this.workspaceChat!.nativeSource!;
  }

  ngOnChanges(): void {
    if (!this.managedEmbedding) {
      this.refreshComputerPermission();
    }
    if (this.viewActive) {
      const currentBudgetSession = this.sessionChat?.id || this.currentSession?.id || undefined;
      if (!this.wasViewActiveForBudget || currentBudgetSession !== this.lastContextBudgetSessionId) {
        this.wasViewActiveForBudget = true;
        this.lastContextBudgetSessionId = currentBudgetSession;
        if (this.selectedAgent && !this.isStreaming) {
          this.refreshContextBudget(true);
        }
      }
      this.registerSessionConfigOpener();
      if (this.stickyScroll?.isPinned) {
        this.stickyScroll.pinToBottom();
      }
      if (!this.managedEmbedding && !this.harnessViewDestroyed && this.sessionChat
          && !this.workspaceTranscriptLoading && !this.isStreaming
          && !this.liveTranscriptSource) {
        this.scheduleTranscriptPoll(this.sessionChat.id, 200);
      }
    } else {
      this.wasViewActiveForBudget = false;
      this.unregisterSessionConfigOpener();
      if (this.liveTranscriptSource) {
        this.closeLiveTranscriptStream();
        if (!this.managedEmbedding && !this.harnessViewDestroyed && this.sessionChat && !this.isStreaming) {
          this.scheduleTranscriptPoll(this.sessionChat.id, 12_000);
        }
      }
    }
  }

  private get sessionStorageKey(): string {
    return this.sessionChat ? 'unified_chat_workspace:' + this.sessionChat.id : 'unified_chat_sessions';
  }

  @ViewChild('conversationArea') private conversationArea!: ElementRef;
  @ViewChild('conversationArea', { read: StickyBottomScrollDirective }) private stickyScroll?: StickyBottomScrollDirective;
  @ViewChild(ChatModelSelectorComponent) private modelSelector?: ChatModelSelectorComponent;

  // Destroy subject for cleanup
  private destroy$ = new Subject<void>();

  // ═══════════════════════════════════════════════════════════════════════════════
  // VIEWPORT-BASED LOADING (from campaign-builder)
  // ═══════════════════════════════════════════════════════════════════════════════

  // Large message threshold - messages above this are handled specially
  readonly LARGE_MESSAGE_THRESHOLD = 3000; // Characters

  // Maximum characters to keep in DOM
  readonly MAX_DOM_CHARS = 50000;

  // Preload threshold - start loading when within this many pixels of edge
  readonly PRELOAD_THRESHOLD = 400;

  // Loading state indicators
  isLoadingMore = false;
  hasMoreAbove = false;
  hasMoreBelow = false;
  workspaceTranscriptStartIndex = 0;
  workspaceTranscriptTotalTurns = 0;

  get remainingOlderTurns(): number {
    return Math.max(0, this.workspaceTranscriptStartIndex);
  }

  // Track scroll state
  private lastScrollTop = 0;
  private scrollDirection: 'up' | 'down' | 'none' = 'none';

  // Change detection optimization
  private isDetached = false;
  private streamingUpdateInterval: any = null;

  // Expose Object for template use
  Object = Object;

  // ═══════════════════════════════════════════════════════════════════════════════
  // CORE STATE
  // ═══════════════════════════════════════════════════════════════════════════════

  // Messages and sessions
  messages: UnifiedMessage[] = [];
  sessions: ChatSession[] = [];
  currentSession: ChatSession | null = null;

  // Input. A workspace chat keeps its unsent text across a reload; sending clears it.
  private composerText = '';
  get userInput(): string { return this.composerText; }
  set userInput(value: string) {
    this.composerText = value;
    if (this.managedEmbedding || !this.sessionChat) return;
    try {
      if (value) localStorage.setItem(this.draftKey, value);
      else localStorage.removeItem(this.draftKey);
    } catch { /* Storage full or blocked: the composer still works, the draft just is not kept. */ }
  }
  private get draftKey(): string { return 'unified_chat_draft:' + this.sessionChat?.id; }
  isLoading: boolean = false;
  isStreaming: boolean = false;

  // ═══════════════════════════════════════════════════════════════════════════════
  // UI STATE
  // ═══════════════════════════════════════════════════════════════════════════════

  showSettings: boolean = false;
  /** Armed between a modal /clear dispatch and its CLI resolution. */
  clearOutcomeArmed: boolean = false;
  showHistorySidebar: boolean = true;
  chatSearchQuery: string = '';
  editingSessionId: string | null = null;
  editingSessionName: string = '';
  showArchivedChats: boolean = false;

  // Scroll
  private shouldScrollToBottom: boolean = false;
  private scrollForcePin: boolean = false;

  // ═══════════════════════════════════════════════════════════════════════════════
  // RAG CONFIGURATION
  // ═══════════════════════════════════════════════════════════════════════════════

  serviceAvailable: boolean = false;
  serviceName: string = '';
  currentConversationId: string | null = null;

  searchType: SearchType = 'hybrid';
  semanticK: number = DEFAULT_RAG_OPTIONS.semanticK || 5;
  keywordK: number = DEFAULT_RAG_OPTIONS.keywordK || 5;
  similarityThreshold: number = DEFAULT_RAG_OPTIONS.similarityThreshold || 0.5;
  maxHistoryMessages: number = DEFAULT_RAG_OPTIONS.maxHistoryMessages || 10;
  useToolCalling: boolean = DEFAULT_RAG_OPTIONS.useToolCalling || false;
  enableQueryProcessing: boolean = DEFAULT_RAG_OPTIONS.enableQueryProcessing || true;
  systemPrompt: string = '';
  useStreaming: boolean = true;

  // System prompt picker state
  availableSystemPrompts: SystemPrompt[] = [];
  activeSystemPrompt: SystemPrompt | null = null;
  systemPromptMode: 'active' | 'custom' = 'active';
  showPromptContent: boolean = false;

  // Reranking
  rerankerTypes: RerankerTypeInfo[] = RERANKER_TYPES;
  rerankerEnabled: boolean = DEFAULT_RERANKER_CONFIG.enabled;
  rerankerType: RerankerType = DEFAULT_RERANKER_CONFIG.type;
  rerankerFbDocs: number = DEFAULT_RERANKER_CONFIG.fbDocs;
  rerankerFbTerms: number = DEFAULT_RERANKER_CONFIG.fbTerms;
  rerankerTopK: number = DEFAULT_RERANKER_CONFIG.topK || -1;
  // RM3 parameters
  rerankerOriginalQueryWeight: number = DEFAULT_RERANKER_CONFIG.originalQueryWeight;
  rerankerFilterTerms: boolean = DEFAULT_RERANKER_CONFIG.filterTerms;
  rerankerOutputQuery: boolean = DEFAULT_RERANKER_CONFIG.outputQuery || false;
  // BM25-PRF parameters
  rerankerK1: number = DEFAULT_RERANKER_CONFIG.k1;
  rerankerB: number = DEFAULT_RERANKER_CONFIG.b;
  rerankerNewTermWeight: number = DEFAULT_RERANKER_CONFIG.newTermWeight;
  // Rocchio parameters
  rerankerAlpha: number = DEFAULT_RERANKER_CONFIG.alpha;
  rerankerBeta: number = DEFAULT_RERANKER_CONFIG.beta;
  rerankerGamma: number = DEFAULT_RERANKER_CONFIG.gamma;
  rerankerUseNegative: boolean = DEFAULT_RERANKER_CONFIG.useNegative;
  // Axiom parameters
  rerankerR: number = DEFAULT_RERANKER_CONFIG.r || 20;
  rerankerN: number = DEFAULT_RERANKER_CONFIG.n || 30;
  rerankerAxiomBeta: number = DEFAULT_RERANKER_CONFIG.axiomBeta || 0.4;
  rerankerDeterministic: boolean = DEFAULT_RERANKER_CONFIG.deterministic || true;
  rerankerSeed: number = DEFAULT_RERANKER_CONFIG.seed || 42;
  // Cross-encoder parameters
  rerankerCrossEncoderModel: string = DEFAULT_RERANKER_CONFIG.crossEncoderModel || '';
  crossEncoderModels: string[] = [];
  showAdvancedRerankerSettings: boolean = false;

  // Display toggles
  static readonly NO_DETAILS_MODE_KEY = 'kompile.chat.no-details-mode';
  showDocuments: boolean = true;
  showMetrics: boolean = true;
  showQueryInfo: boolean = false;
  noDetailsMode: boolean = false;

  toggleNoDetailsMode(): void {
    this.setNoDetailsMode(!this.noDetailsMode);
  }

  setNoDetailsMode(enabled: boolean): void {
    const next = Boolean(enabled);
    this.noDetailsMode = next;
    if (!this.managedEmbedding) {
      try {
        if (next) {
          localStorage.setItem(UnifiedChatComponent.NO_DETAILS_MODE_KEY, 'true');
        } else {
          localStorage.removeItem(UnifiedChatComponent.NO_DETAILS_MODE_KEY);
        }
      } catch {
        // Ignore storage failures in restricted contexts.
      }
    }
    if (next && this.conversationArea?.nativeElement) {
      const openCards = this.conversationArea.nativeElement.querySelectorAll(
        'details.tool-call-card[open], details.tool-use-block[open]'
      );
      openCards.forEach((el: Element) => el.removeAttribute('open'));
    }
    if (this.isDetached) {
      this.cdr.detectChanges();
    } else {
      this.cdr.markForCheck();
    }
    this.stickyScroll?.scrollIfPinned();
  }

  private loadNoDetailsMode(): void {
    try {
      this.noDetailsMode = localStorage.getItem(UnifiedChatComponent.NO_DETAILS_MODE_KEY) === 'true';
    } catch {
      this.noDetailsMode = false;
    }
  }

  // ═══════════════════════════════════════════════════════════════════════════════
  // AGENT CONFIGURATION
  // ═══════════════════════════════════════════════════════════════════════════════

  agents: AgentProvider[] = [];
  selectedAgent: AgentProvider | null = null;
  // The browser does not advertise a permission toggle: CLI defaults are not a security boundary.
  skipPermissions: boolean = false;
  agentsLoading: boolean = false;
  agentsError: string | null = null;

  // Context budget of the selected agent's model (staging metadata for local models,
  // model catalogs otherwise) — drives the usage indicator and auto-compaction.
  contextBudget: ContextBudget | null = null;
  /** Inline user-facing validation error shown when a draft message exceeds the model's context limit. */
  inputValidationError: string | null = null;
  /** Latest post-compaction token count reported by the CLI harness so context % reflects compaction immediately. */
  private harnessCompactedTokens: number | null = null;
  private wasViewActiveForBudget = false;
  private lastContextBudgetSessionId: string | undefined;
  isCompacting: boolean = false;

  // Front-and-center inline Context & Compaction Settings panel state (right on the chat page)
  showContextSettings: boolean = false;
  contextSettingsSaving: boolean = false;
  contextSettingsError: string | null = null;
  contextWindowDraft: string = '';
  maxOutputDraft: string = '';
  autoCompactEnabledDraft: boolean = true;
  autoCompactThresholdDraft: number = 85;
  localCompactionModeDraft: 'tiered' | 'fast' = 'tiered';
  readonly contextWindowPresets: ReadonlyArray<{ label: string; tokens: number }> = [
    { label: 'Auto', tokens: 0 },
    { label: '4K', tokens: 4096 },
    { label: '8K', tokens: 8192 },
    { label: '16K', tokens: 16384 },
    { label: '32K', tokens: 32768 },
    { label: '64K', tokens: 65536 },
    { label: '128K', tokens: 131072 },
    { label: '256K', tokens: 262144 }
  ];

  /** True native max context window supported by the active model (0 when unknown). */
  get modelMaxContextWindow(): number {
    const budget = this.contextBudget;
    if (!budget) return 0;
    if (typeof budget.modelMaxContextWindow === 'number' && budget.modelMaxContextWindow > 0) {
      return budget.modelMaxContextWindow;
    }
    if (!budget.contextWindowOverride && budget.contextWindow > 0) {
      return budget.contextWindow;
    }
    return 0;
  }

  /** Only show context window presets that the active model actually supports. */
  get availableContextWindowPresets(): ReadonlyArray<{ label: string; tokens: number }> {
    const max = this.modelMaxContextWindow;
    if (max <= 0) return this.contextWindowPresets;
    return this.contextWindowPresets.filter(p => p.tokens === 0 || p.tokens <= max);
  }

  // API Agent configuration UI state
  showApiAgentConfig: boolean = false;
  apiAgentName: string = '';
  apiAgentDisplayName: string = '';
  apiAgentEndpointUrl: string = '';
  apiAgentApiKey: string = '';
  apiAgentModelName: string = '';
  apiAgentTemperature: number = DEFAULT_API_AGENT_TEMPERATURE;
  apiAgentMaxTokens: number = DEFAULT_API_AGENT_MAX_TOKENS;
  apiAgentTestResult: string = '';
  apiAgentTestLoading: boolean = false;
  apiAgentSaving: boolean = false;
  editingApiAgentName: string | null = null;

  // RAG settings (augments agent prompts with document context)
  ragEnabled: boolean = false;
  ragMaxResults: number = 5;
  ragThreshold: number = 0.0;

  // Graph RAG settings (knowledge graph-based retrieval)
  graphRagEnabled: boolean = false;
  graphRagSearchType: string = 'LOCAL';
  graphRagMaxResults: number = 5;

  // Timeout settings (0 = unlimited — turns run until the agent finishes or is stopped)
  timeoutSeconds: number = DEFAULT_TIMEOUT_SECONDS;
  timeoutOptions: { label: string; value: number }[] = [
    { label: 'Unlimited (no timeout)', value: 0 },
    { label: '1 minute', value: SECONDS_PER_MINUTE },
    { label: '2 minutes', value: 2 * SECONDS_PER_MINUTE },
    { label: '5 minutes', value: 5 * SECONDS_PER_MINUTE },
    { label: '10 minutes', value: 10 * SECONDS_PER_MINUTE },
    { label: '15 minutes', value: 15 * SECONDS_PER_MINUTE },
    { label: '30 minutes', value: 30 * SECONDS_PER_MINUTE }
  ];

  // Agent session for chat
  private agentSession: LocalAgentSession | null = null;

  // Attachment state
  pendingAttachments: MessageAttachment[] = [];
  isDragOver: boolean = false;
  agentSupportsVision: boolean = false;
  showRemoteComputer: boolean = false;
  computerStatus: RemoteComputerResponse | null = null;
  computerPermission: ComputerPermissionLevel = 'ask';
  private lastComputerPermissionKey = '';
  private computerStatusSub?: Subscription;
  private computerPermissionSub?: Subscription;
  /** The CLI loader's image types (ChatAttachmentLoader.IMAGE_MIME_TYPES) and their extensions. */
  private static readonly IMAGE_EXTENSIONS = new Map<string, string>([
    ['image/png', 'png'], ['image/jpeg', 'jpg'], ['image/gif', 'gif'], ['image/webp', 'webp']]);

  // Active Model Context state
  activeModelContext: ActiveModelContext | null = null;
  modelContextLoading: boolean = false;
  embeddingSwitchLoading: boolean = false;
  showModelSwitchDropdown: boolean = false;

  // ═══════════════════════════════════════════════════════════════════════════════
  // FOLDER CONFIGURATION
  // ═══════════════════════════════════════════════════════════════════════════════

  folders: ChatFolder[] = [];
  selectedFolder: ChatFolder | null = null;
  showFolderSidebar: boolean = false;
  foldersLoading: boolean = false;

  // ═══════════════════════════════════════════════════════════════════════════════
  // CLI TRANSCRIPT INTEGRATION
  // ═══════════════════════════════════════════════════════════════════════════════

  sidebarTab: 'app' | 'cli' = 'app';
  cliSessions: CliSessionSummary[] = [];
  cliSourceFilter: string = 'all';
  cliSources: { [source: string]: CliSourceInfo } = {};
  cliLoading: boolean = false;
  cliImporting: string | null = null; // sessionId being imported
  cliPreview: CliTranscriptDetail | null = null;
  cliPreviewLoading: boolean = false;

  // Unified sidebar: synced sessions from backend
  syncedSessions: ChatSession[] = [];
  sourceFilter: string = 'all'; // Filter for unified sidebar
  syncedSessionsLoading: boolean = false;
  chatSyncStatus: ChatSyncStatus | null = null;
  showSyncComplete: boolean = false;
  private syncPollTimer: any = null;

  // ── Synced-session grouping (Task 3) ──────────────────────────────────────
  /** Which sources have their synced-session section expanded in the sidebar */
  syncedGroupExpanded: { [source: string]: boolean } = {};
  /** How many sessions to show per source before "Show more" */
  private readonly SYNCED_PAGE_SIZE = 50;
  /** Current page per source (0-indexed; each page adds SYNCED_PAGE_SIZE items) */
  syncedGroupPage: { [source: string]: number } = {};

  /** All distinct source keys present in syncedSessions (excluding app-only sessions) */
  getSyncedSources(): string[] {
    const sources = new Set<string>();
    for (const s of this.syncedSessions) {
      if (s.source) sources.add(s.source);
    }
    return Array.from(sources).sort();
  }

  /** Sessions for one source, filtered by search query, limited to current page */
  getSyncedSessionsForSource(source: string): ChatSession[] {
    const page = this.syncedGroupPage[source] ?? 0;
    const limit = (page + 1) * this.SYNCED_PAGE_SIZE;
    const query = this.chatSearchQuery.trim().toLowerCase();
    return this.syncedSessions
      .filter(s => s.source === source &&
        (!query || (s.name || '').toLowerCase().includes(query)))
      .slice(0, limit);
  }

  /** Total number of sessions for a source (after search filter) */
  getSyncedSourceTotal(source: string): number {
    const query = this.chatSearchQuery.trim().toLowerCase();
    return this.syncedSessions.filter(s => s.source === source &&
      (!query || (s.name || '').toLowerCase().includes(query))).length;
  }

  /** True when there are more sessions to load in this source's group */
  hasSyncedMore(source: string): boolean {
    const page = this.syncedGroupPage[source] ?? 0;
    return this.getSyncedSourceTotal(source) > (page + 1) * this.SYNCED_PAGE_SIZE;
  }

  /** Load next page of sessions for a source */
  showMoreSynced(source: string): void {
    this.syncedGroupPage[source] = (this.syncedGroupPage[source] ?? 0) + 1;
    this.cdr.markForCheck();
  }

  toggleSyncedGroup(source: string): void {
    this.syncedGroupExpanded[source] = !this.syncedGroupExpanded[source];
    this.cdr.markForCheck();
  }

  isSyncedGroupExpanded(source: string): boolean {
    return !!this.syncedGroupExpanded[source];
  }

  // ═══════════════════════════════════════════════════════════════════════════════
  // SUBSCRIPTIONS
  // ═══════════════════════════════════════════════════════════════════════════════

  private subscriptions: Subscription[] = [];
  private streamingSubscription: Subscription | null = null;
  private activeStreamingSubs: Subscription[] = [];

  // Monitor wake-up subscription (re-bound whenever currentSession changes)
  private monitorSubscription: Subscription | null = null;
  private monitorSubscribedSessionId: string | null = null;

  // Action UI state
  copiedIndex: number | null = null;
  isProcessing: boolean = false;

  // Ephemeral one-off chat mode (?oneOff=1 on /single-chat, e.g. embedded from Contextual Intelligence :8083)
  oneOffMode = false;
  oneOffFactSheetId?: number;
  oneOffGraphItems: Array<{ kind: 'entity' | 'relation'; name: string; detail?: string; count?: number }> = [];
  graphMentionOpen = false;
  graphMentionSelectedIndex = 0;
  @ViewChild('chatTextarea') private chatTextarea?: ElementRef<HTMLTextAreaElement>;
  private oneOffMessageListener?: (event: MessageEvent) => void;
  speakingMessageIndex: number | null = null;

  constructor(
    private ragService: ConversationalRagService,
    private agentChatService: LocalAgentChatService,
    private agentService: AgentService,
    private storageService: ChatStorageService,
    private chatHistoryService: ChatHistoryService,
    private cliTranscriptService: CliTranscriptService,
    private folderService: FolderService,
    private modelContextService: ModelContextService,
    private webSocketService: WebSocketService,
    private systemPromptService: SystemPromptService,
    private markdownRenderer: MarkdownRendererService,
    private http: HttpClient,
    private cdr: ChangeDetectorRef,
    private ngZone: NgZone,
    private sanitizer: DomSanitizer,
    private dialog: MatDialog,
    private snackBar: MatSnackBar,
    private router: Router,
    /** Present under the real router; spec constructions pass null. */
    @Optional() @Inject(ActivatedRoute) private route: ActivatedRoute | null,
    @Optional() private endpointRouter?: ServiceEndpointRouter,
    @Optional() private readonly realTimeAudioService?: RealTimeAudioStreamService,
    @Optional() private readonly harnessComputer?: HarnessComputerService,
    @Optional() private readonly browserWebGpuChat?: BrowserWebGpuChatService
  ) {}

  /**
   * Delegated click handler for dynamically-injected content inside [innerHTML]
   * bindings — covers source-ref links and code-copy buttons.
   *
   * Code-copy button: the renderer injects a <button class="code-copy-btn"
   * data-code="..."> element with no inline onclick (onclick is stripped by
   * DOMPurify). Clicks bubble up here via event delegation, avoiding the need
   * for inline handlers that would be indistinguishable from LLM-supplied ones.
   */
  @HostListener('click', ['$event'])
  onContentClick(event: Event): void {
    const target = event.target as HTMLElement;

    // Delegated: code-copy button inside rendered markdown
    const copyBtn = target.closest('.code-copy-btn') as HTMLElement | null;
    if (copyBtn) {
      event.preventDefault();
      const encoded = copyBtn.getAttribute('data-code');
      if (encoded !== null) {
        const text = decodeURIComponent(encoded);
        navigator.clipboard.writeText(text).then(() => {
          copyBtn.textContent = 'Copied!';
          setTimeout(() => { copyBtn.textContent = 'Copy'; }, COPY_FEEDBACK_DURATION_MS);
        }).catch(() => {});
      }
      return;
    }

    // Delegated: source-ref link inside rendered markdown
    if (target.classList.contains('source-ref-link')) {
      event.preventDefault();
      const messageId = target.getAttribute('data-message-id');
      const sourceIndex = parseInt(target.getAttribute('data-source-index') || '0', 10);

      // Find the message and scroll to source
      const message = this.messages.find(m => m.id === messageId);
      if (message) {
        this.scrollToSource(message, sourceIndex);
      }
    }
  }

  private initOneOffModeFromQuery(): void {
    const query = this.readCurrentQueryParams();
    const rawOneOff = query.get('oneOff');
    if (rawOneOff !== '1' && rawOneOff !== 'true') {
      return;
    }
    this.oneOffMode = true;
    this.showHistorySidebar = false;
    this.showFolderSidebar = false;
    this.showSettings = false;

    const sessionId = query.get('sessionId')?.trim() || `oneoff-${Date.now()}`;
    const title = query.get('title')?.trim() || 'One-Off Harness Chat';
    const rawFs = query.get('factSheetId');
    if (rawFs !== null && rawFs.trim() !== '') {
      const parsed = Number(rawFs);
      if (Number.isFinite(parsed)) {
        this.oneOffFactSheetId = parsed;
      }
    }
    const sysPrompt = query.get('systemPrompt');
    if (sysPrompt && sysPrompt.trim()) {
      this.systemPrompt = sysPrompt.trim();
    }
    const prompt = query.get('prompt');
    if (prompt && prompt.trim()) {
      this.composerText = prompt.trim();
    }

    const session: ChatSession = {
      id: sessionId,
      name: title,
      messages: [],
      createdAt: new Date().toISOString(),
      updatedAt: new Date().toISOString(),
      source: 'kompile',
      synced: false,
      titleManuallySet: true
    };
    this.currentSession = session;
    this.sessions = [session];
    this.messages = [];
    this.agentSession = null;

    if (typeof window !== 'undefined' && !this.oneOffMessageListener) {
      this.oneOffMessageListener = (event: MessageEvent) => {
        if (!this.isSameHostOrigin(event.origin)) return;
        const data = event.data;
        if (!data || typeof data !== 'object' || typeof data.type !== 'string') return;
        if (!data.type.startsWith('kompile-one-off-chat:')) return;
        this.ngZone.run(() => this.handleOneOffHostMessage(data as Record<string, unknown>));
      };
      window.addEventListener('message', this.oneOffMessageListener);
    }
  }

  private handleOneOffHostMessage(data: Record<string, unknown>): void {
    const type = String(data['type'] || '');
    const applyContext = () => {
      if (typeof data['systemPrompt'] === 'string') {
        this.systemPrompt = data['systemPrompt'].trim();
      }
      if (data['factSheetId'] === null || data['factSheetId'] === undefined) {
        if ('factSheetId' in data) this.oneOffFactSheetId = undefined;
      } else if (typeof data['factSheetId'] === 'number' && Number.isFinite(data['factSheetId'])) {
        this.oneOffFactSheetId = data['factSheetId'];
      }
      if (typeof data['title'] === 'string' && data['title'].trim() && this.currentSession) {
        this.currentSession.name = data['title'].trim();
      }
      const theme = data['theme'];
      if (typeof document !== 'undefined' && document.body && (theme === 'dark' || theme === 'light')) {
        document.body.classList.toggle('dark-theme', theme === 'dark');
      }
      if (Array.isArray(data['entities']) || Array.isArray(data['relations'])) {
        const items: Array<{ kind: 'entity' | 'relation'; name: string; detail?: string; count?: number }> = [];
        for (const raw of (Array.isArray(data['entities']) ? data['entities'] : [])) {
          if (raw && typeof raw === 'object' && typeof (raw as any).name === 'string' && (raw as any).name.trim()) {
            items.push({
              kind: 'entity',
              name: String((raw as any).name).trim(),
              detail: typeof (raw as any).detail === 'string' ? (raw as any).detail : undefined,
              count: typeof (raw as any).count === 'number' ? (raw as any).count : undefined
            });
          }
        }
        for (const raw of (Array.isArray(data['relations']) ? data['relations'] : [])) {
          if (raw && typeof raw === 'object' && typeof (raw as any).name === 'string' && (raw as any).name.trim()) {
            items.push({
              kind: 'relation',
              name: String((raw as any).name).trim(),
              detail: typeof (raw as any).detail === 'string' ? (raw as any).detail : undefined,
              count: typeof (raw as any).count === 'number' ? (raw as any).count : undefined
            });
          }
        }
        this.oneOffGraphItems = items;
      }
    };

    if (type === 'kompile-one-off-chat:context') {
      applyContext();
      this.cdr.markForCheck();
      return;
    }

    if (type === 'kompile-one-off-chat:insert') {
      const snippet = typeof data['text'] === 'string' ? data['text'].trim() : '';
      if (snippet) {
        const el = this.chatTextarea?.nativeElement;
        const current = this.composerText || '';
        const pos = el && typeof el.selectionStart === 'number' ? el.selectionStart : current.length;
        const before = current.slice(0, pos);
        const after = current.slice(pos);
        const leadSpace = before && !/\s$/.test(before) ? ' ' : '';
        const trailSpace = after && !/^\s/.test(after) ? ' ' : ' ';
        this.composerText = `${before}${leadSpace}${snippet}${trailSpace}${after}`;
        const nextPos = before.length + leadSpace.length + snippet.length + trailSpace.length;
        this.cdr.markForCheck();
        setTimeout(() => {
          if (el) {
            el.focus();
            el.setSelectionRange(nextPos, nextPos);
          }
        }, 0);
      }
      return;
    }

    if (type === 'kompile-one-off-chat:prefill') {
      if (typeof data['prompt'] === 'string') {
        this.composerText = data['prompt'];
        this.cdr.markForCheck();
        if (data['autoSend'] === true && !this.isStreaming && !this.isLoading && this.composerText.trim()) {
          void this.sendMessage();
        }
      }
      return;
    }

    if (type === 'kompile-one-off-chat:reset') {
      if (this.lifecycleBusy) return;
      this.invalidateLifecycle();
      this.resetHarnessDisplay();
      this.resetWorkspaceTranscriptPagination();
      this.queuedMessages = [];
      const nextId = typeof data['sessionId'] === 'string' && data['sessionId'].trim()
        ? data['sessionId'].trim()
        : `oneoff-${Date.now()}`;
      const nextTitle = typeof data['title'] === 'string' && data['title'].trim()
        ? data['title'].trim()
        : (this.currentSession?.name || 'One-Off Harness Chat');
      const session: ChatSession = {
        id: nextId,
        name: nextTitle,
        messages: [],
        createdAt: new Date().toISOString(),
        updatedAt: new Date().toISOString(),
        source: 'kompile',
        synced: false,
        titleManuallySet: true
      };
      this.currentSession = session;
      this.sessions = [session];
      this.messages = [];
      this.agentSession = null;
      this.pendingAttachments = [];
      this.renderedMarkdownCache.clear();
      this.segmentCache.clear();
      applyContext();
      this.cdr.markForCheck();
    }
  }

  private readCurrentQueryParams(): URLSearchParams {
    const params = new URLSearchParams();
    if (this.route?.snapshot?.queryParamMap) {
      for (const key of this.route.snapshot.queryParamMap.keys) {
        const val = this.route.snapshot.queryParamMap.get(key);
        if (val !== null) params.set(key, val);
      }
    }
    if (typeof window !== 'undefined' && window.location) {
      new URLSearchParams(window.location.search || '').forEach((v, k) => {
        if (!params.has(k)) params.set(k, v);
      });
      const hash = window.location.hash || '';
      const qIdx = hash.indexOf('?');
      if (qIdx >= 0) {
        new URLSearchParams(hash.slice(qIdx + 1)).forEach((v, k) => {
          if (!params.has(k)) params.set(k, v);
        });
      }
    }
    return params;
  }

  private isSameHostOrigin(origin: string): boolean {
    if (!origin || typeof window === 'undefined' || !window.location) return false;
    try {
      const incoming = new URL(origin);
      const localHost = window.location.hostname.toLowerCase();
      const remoteHost = incoming.hostname.toLowerCase();
      if (localHost === remoteHost) return true;
      const isLoopback = (h: string) => h === 'localhost' || h === '127.0.0.1' || h === '::1' || h === '[::1]';
      return isLoopback(localHost) && isLoopback(remoteHost);
    } catch {
      return false;
    }
  }

  get harnessBackendMode(): boolean {
    return isHarnessBackendMode();
  }

  ngOnInit(): void {
    this.mounted = true;
    if (this.managedEmbedding) {
      this.pinHostAgent();
      this.showHistorySidebar = false;
      this.ragEnabled = false;
      this.graphRagEnabled = false;
      this.initBrowserWebGpuFromQuery();
      this.loadSessions();
      const reloads = this.agentChatService.getTranscriptReloads?.();
      if (reloads) this.subscriptions.push(reloads.subscribe(sessionId => this.reloadAfterRun(sessionId)));
      return;
    }
    this.loadNoDetailsMode();
    this.initOneOffModeFromQuery();
    this.initBrowserWebGpuFromQuery();
    this.registerSessionConfigOpener();
    this.loadSessions();
    this.initSingleChatIdFromRoute();
    this.loadAgents();
    this.refreshComputerStatus();
    this.refreshComputerPermission();
    if (!isHarnessBackendMode()) {
      this.checkRagServiceStatus();
      this.loadFolders();
      this.initModelContext();
      this.loadSystemPrompts();
    } else {
      this.serviceAvailable = false;
      this.ragEnabled = false;
      this.graphRagEnabled = false;
    }

    // Subscribe to agent updates
    this.subscriptions.push(
      this.agentService.agents$.subscribe(agents => {
        this.agents = agents;
        this.cdr.markForCheck();
      })
    );

    this.loadDismissedUsageAlarms();
    if (this.agentService.usageAlarms$) {
      this.subscriptions.push(
        this.agentService.usageAlarms$.subscribe(alarms => {
          this.usageAlarms = alarms ?? [];
          this.cdr.markForCheck();
        })
      );
    }

    // Subscribe to folder updates
    this.subscriptions.push(
      this.folderService.folders$.subscribe(folders => {
        this.folders = folders;
        this.cdr.markForCheck();
      })
    );

    // Subscribe to selected folder changes
    this.subscriptions.push(
      this.folderService.selectedFolder$.subscribe(folder => {
        this.selectedFolder = folder;
        this.cdr.markForCheck();
      })
    );

    // A resumed, resynced or expired run ended: the CLI transcript holds what the live view missed.
    const reloads = this.agentChatService.getTranscriptReloads?.();
    if (reloads) this.subscriptions.push(reloads.subscribe(sessionId => this.reloadAfterRun(sessionId)));

    // Multi-client per-chat control lease updates (live SSE broadcasts, 409 conflicts, acquire/transfer).
    const leaseChanges = this.agentChatService.getLeaseChanges?.();
    if (leaseChanges) {
      this.subscriptions.push(leaseChanges.subscribe(lease => this.applyLeaseState(lease)));
    }
    this.initLeaseBroadcastChannel();

    // Server-side auto-compaction (the backend compacted the history it was sent):
    // surface it as the same in-flow divider banner as a client-initiated compact.
    this.subscriptions.push(
      this.agentChatService.getCompaction().subscribe(event => {
        if (typeof event.tokensAfter === 'number' && event.tokensAfter > 0) {
          this.harnessCompactedTokens = event.tokensAfter;
        }
        this.addCompactionNotice({
          tokensBefore: event.tokensBefore || 0,
          tokensAfter: event.tokensAfter || 0,
          contextWindow: event.contextWindow || 0,
          model: event.model,
          summary: event.summary,
          usedFallback: event.usedFallback
        });
      })
    );
  }

  ngOnDestroy(): void {
    this.realTimeAudioService?.stop();
    this.speakingMessageIndex = null;
    this.harnessViewDestroyed = true;
    if (this.oneOffMessageListener && typeof window !== 'undefined') {
      window.removeEventListener('message', this.oneOffMessageListener);
      this.oneOffMessageListener = undefined;
    }
    this.unregisterSessionConfigOpener();
    this.teardownChatLease(true);
    this.detachRunView();
    this.subscriptions.forEach(sub => sub.unsubscribe());
    this.computerStatusSub?.unsubscribe();
    this.computerPermissionSub?.unsubscribe();
    this.localServersSub?.unsubscribe();
    if (this.streamingSubscription) {
      this.streamingSubscription.unsubscribe();
    }
    this.teardownMonitorSubscription();
    this.stopSyncPolling();
    this.stopTranscriptPoll();
    this.destroy$.next();
    this.destroy$.complete();

    // Clean up streaming interval
    if (this.streamingUpdateInterval) {
      clearInterval(this.streamingUpdateInterval);
    }

    // Ensure change detection is reattached
    if (this.isDetached) {
      this.cdr.reattach();
    }
  }

  ngAfterViewInit(): void {
    // Set up scroll listener for auto-loading older messages
    this.setupScrollListener();
  }

  /**
   * Ensure we are subscribed to /topic/monitor/{sessionId} for the currently
   * active chat session. Called after every session switch. When a monitor
   * fires (watched task completes, schedule triggers) we render a system-role
   * message inline in the chat so the user sees the wake-up without needing
   * to refresh.
   */
  private updateMonitorSubscription(): void {
    if (this.managedEmbedding || isHarnessBackendMode()) return;
    const sessionId = this.transcriptReadOnly ? null : this.currentSession?.id ?? null;
    if (sessionId === this.monitorSubscribedSessionId) {
      return;
    }
    this.teardownMonitorSubscription();
    if (!sessionId) {
      return;
    }
    this.webSocketService.connect();
    this.monitorSubscribedSessionId = sessionId;
    this.monitorSubscription = this.webSocketService.subscribeToMonitor(sessionId)
      .subscribe((event: MonitorEvent) => {
        this.handleMonitorEvent(event);
      });
  }

  private teardownMonitorSubscription(): void {
    if (this.monitorSubscription) {
      this.monitorSubscription.unsubscribe();
      this.monitorSubscription = null;
    }
    if (this.monitorSubscribedSessionId) {
      this.webSocketService.unsubscribeFromMonitor(this.monitorSubscribedSessionId);
      this.monitorSubscribedSessionId = null;
    }
  }

  private handleMonitorEvent(event: MonitorEvent): void {
    const prefix = event.success ? '🔔' : '⚠️';
    const body = event.payload ? `${event.message}\n\n${event.payload}` : event.message;
    const systemMsg: UnifiedMessage = {
      id: 'monitor-' + event.monitorId + '-' + Date.now(),
      role: 'system',
      kind: 'monitor',
      content: `${prefix} **${event.title}**\n\n${body}`,
      timestamp: event.firedAt ? new Date(event.firedAt) : new Date()
    };
    this.messages.push(systemMsg);
    if (this.currentSession) {
      this.currentSession.messages = [...this.messages];
      this.currentSession.updatedAt = new Date().toISOString();
      this.saveSessions();
    }
    this.shouldScrollToBottom = true;
    this.cdr.markForCheck();
  }

  // ═══════════════════════════════════════════════════════════════════════════════
  // SCROLL MANAGEMENT (from campaign-builder)
  // ═══════════════════════════════════════════════════════════════════════════════

  /**
   * Set up scroll listener for loading older messages when scrolling to top.
   * Runs outside Angular zone to prevent change detection on every scroll.
   */
  private setupScrollListener(): void {
    if (!this.conversationArea) return;

    // Run outside Angular zone to prevent change detection on every scroll
    this.ngZone.runOutsideAngular(() => {
      fromEvent(this.conversationArea.nativeElement, 'scroll')
        .pipe(
          throttleTime(SCROLL_THROTTLE_MS), // Check frequently for responsive scrolling
          takeUntil(this.destroy$)
        )
        .subscribe(() => {
          this.checkAndLoadOlderMessages();
        });
    });

    // Also check immediately and after a short delay in case we start at top
    setTimeout(() => this.checkAndLoadOlderMessages(), INITIAL_VIEWPORT_CHECK_DELAY_MS);
    setTimeout(() => this.checkAndLoadOlderMessages(), FOLLOW_UP_VIEWPORT_CHECK_DELAY_MS);
  }

  /**
   * Check if we should load older messages and do so if needed.
   */
  private checkAndLoadOlderMessages(): void {
    if (!this.conversationArea) return;
    if (this.shouldScrollToBottom || this.scrollForcePin || this.workspaceTranscriptLoading || this.isStreaming || this.lifecycleBusy) return;
    if (!this.hasMoreAbove || this.isLoadingMore || this.messages.length === 0) return;

    const el = this.conversationArea.nativeElement;
    if (el.clientHeight === 0) return;
    const scrollTop = el.scrollTop;
    const scrollHeight = el.scrollHeight;
    const clientHeight = el.clientHeight;
    if (this.stickyScroll?.isPinned && scrollHeight > clientHeight + VIEWPORT_FILL_TOLERANCE_PX) {
      return;
    }

    // Track scroll direction
    if (scrollTop < this.lastScrollTop) {
      this.scrollDirection = 'up';
    } else if (scrollTop > this.lastScrollTop) {
      this.scrollDirection = 'down';
    }
    this.lastScrollTop = scrollTop;

    // Load more older messages when scrolling near the top or viewport isn't filled yet
    const nearTop = scrollTop < this.PRELOAD_THRESHOLD;
    const contentDoesntFillViewport = scrollHeight <= clientHeight + VIEWPORT_FILL_TOLERANCE_PX;

    if (nearTop || contentDoesntFillViewport) {
      this.ngZone.run(() => {
        this.loadOlderMessages();
      });
    }
  }

  private static readonly transcriptPageCache = new Map<string, CachedWorkspaceTranscriptPage>();

  static clearTranscriptCache(): void {
    UnifiedChatComponent.transcriptPageCache.clear();
  }

  private transcriptCacheKey(dir: string | undefined, sessionId: string | undefined): string | null {
    if (!dir || !sessionId) return null;
    return `${dir}\0${sessionId}`;
  }

  private saveTranscriptCache(dir: string | undefined, sessionId: string | undefined): void {
    if (this.managedEmbedding) return;
    const key = this.transcriptCacheKey(dir, sessionId);
    const fingerprint = this.lastTranscriptFingerprint;
    if (!key || !fingerprint) return;
    UnifiedChatComponent.transcriptPageCache.delete(key);
    UnifiedChatComponent.transcriptPageCache.set(key, {
      fingerprint,
      messages: [...this.messages],
      startIndex: this.workspaceTranscriptStartIndex,
      totalTurns: this.workspaceTranscriptTotalTurns,
      hasMore: this.hasMoreAbove,
      metadata: this.transcriptMetadata,
      liveCliAcceptingInput: this.liveCliAcceptingInput,
      liveQueuedMessages: [...this.liveCliQueuedMessages],
      externallyActive: Boolean(this.externalUpdateLabel),
      activeReason: this.externalUpdateLabel
    });
    while (UnifiedChatComponent.transcriptPageCache.size > MAX_CLIENT_TRANSCRIPT_CACHE_ENTRIES) {
      const oldest = UnifiedChatComponent.transcriptPageCache.keys().next().value;
      if (oldest === undefined) break;
      UnifiedChatComponent.transcriptPageCache.delete(oldest);
    }
  }

  /**
   * Load the next older page of workspace transcript turns and prepend them
   * while preserving the user's current scroll position.
   */
  loadOlderMessages(): void {
    if (this.managedEmbedding || !this.sessionChat || !this.agentWorkingDirectory()
        || !this.hasMoreAbove || this.isLoadingMore || this.workspaceTranscriptLoading
        || this.isStreaming || this.lifecycleBusy || this.harnessViewDestroyed) {
      return;
    }
    const chat = this.sessionChat;
    const before = this.workspaceTranscriptStartIndex;
    if (before <= 0) {
      this.hasMoreAbove = false;
      this.cdr.markForCheck();
      return;
    }
    const revision = this.lifecycleRevision;
    this.isLoadingMore = true;
    this.cdr.markForCheck();
    this.http.get<{
      sessionId: string;
      turns: Array<ProductDisplayTurn & { thinking?: string | null; toolUses?: ToolUseEvent[]; streaming?: boolean; timestamp?: string | null }>;
      totalTurns?: number;
      startIndex?: number;
      hasMore?: boolean;
    }>(
      `${this.agentChatService.backendUrl}/agents/chat/workspace/transcript`,
      {
        params: {
          workingDirectory: this.agentWorkingDirectory()!,
          sessionId: chat.id,
          limit: String(OLDER_WORKSPACE_TRANSCRIPT_PAGE_SIZE),
          before: String(before),
          rich: 'true'
        }
      }
    ).pipe(takeUntil(this.destroy$)).subscribe({
      next: transcript => {
        if (revision !== this.lifecycleRevision || this.harnessViewDestroyed || this.sessionChat?.id !== chat.id) {
          this.isLoadingMore = false;
          return;
        }
        const container = this.conversationArea?.nativeElement;
        const prevScrollHeight = container ? container.scrollHeight : 0;
        const prevScrollTop = container ? container.scrollTop : 0;
        const older = this.mapTranscriptTurns(transcript.turns || []);
        if (older.length > 0) {
          this.messages = [...older, ...this.messages];
          if (this.currentSession) {
            this.currentSession.messages = [...this.messages];
            if (this.currentSession.harnessRunStartIndex != null) {
              this.currentSession.harnessRunStartIndex += older.length;
            }
          }
        }
        const nextStart = typeof transcript.startIndex === 'number'
          ? transcript.startIndex
          : Math.max(0, before - older.length);
        if (typeof transcript.totalTurns === 'number') {
          this.workspaceTranscriptTotalTurns = transcript.totalTurns;
          if (this.currentSession) this.currentSession.messageCount = transcript.totalTurns;
        }
        this.workspaceTranscriptStartIndex = nextStart;
        this.hasMoreAbove = Boolean(transcript.hasMore) && nextStart > 0 && older.length > 0;
        this.isLoadingMore = false;
        this.saveTranscriptCache(this.agentWorkingDirectory(), chat.id);
        this.cdr.detectChanges();
        if (container && older.length > 0) {
          const delta = container.scrollHeight - prevScrollHeight;
          if (delta > 0) {
            container.scrollTop = prevScrollTop + delta;
            this.lastScrollTop = container.scrollTop;
          }
        }
      },
      error: () => {
        if (revision !== this.lifecycleRevision || this.harnessViewDestroyed) return;
        this.isLoadingMore = false;
        this.snackBar.open('Failed to load older messages. Scroll up or click to retry.', 'Dismiss', { duration: ERROR_SNACKBAR_DURATION_MS });
        this.cdr.markForCheck();
      }
    });
  }

  private static readonly SYNTHETIC_CONTINUE_PREFIX = 'Continue exactly where you stopped without repeating earlier text';

  private mapTranscriptTurns(
    turns: Array<ProductDisplayTurn & { thinking?: string | null; toolUses?: ToolUseEvent[]; streaming?: boolean; timestamp?: string | null }>
  ): UnifiedMessage[] {
    const mapped: UnifiedMessage[] = [];
    for (let i = 0; i < turns.length; i++) {
      const turn = turns[i];
      const rawRole = (turn.role || '').toLowerCase();
      if (rawRole === 'compaction') {
        const parsed = this.parseCompactionPayload(turn.content);
        if (parsed) {
          mapped.push({
            id: this.generateId(),
            role: 'system',
            kind: 'compaction',
            compaction: parsed,
            content: `Context compacted: ~${this.formatTokenCount(parsed.tokensBefore)} → `
              + `~${this.formatTokenCount(parsed.tokensAfter)} tokens`
              + (parsed.model ? ` (${parsed.model})` : ''),
            timestamp: turn.timestamp ? new Date(turn.timestamp) : new Date()
          });
        }
        continue;
      }

      const role = rawRole === 'user' ? 'user' as const
        : rawRole === 'assistant' ? 'assistant' as const : 'system' as const;
      const body = turn.content ?? '';

      // Automatically fold synthetic continuation pairs ("Continue exactly where you stopped...")
      // into the preceding assistant turn so continued chats stay merged across polls and reloads.
      if (role === 'user'
          && body.trim().startsWith(UnifiedChatComponent.SYNTHETIC_CONTINUE_PREFIX)
          && mapped.length > 0
          && mapped[mapped.length - 1].role === 'assistant'
          && i + 1 < turns.length
          && (turns[i + 1].role || '').toLowerCase() === 'assistant') {
        const nextTurn = turns[++i];
        const nextBody = nextTurn.content ?? '';
        const nextThinking = typeof nextTurn.thinking === 'string' ? nextTurn.thinking.trim() : '';
        const safeNextThinking = nextThinking.replace(/<\/thinking>/g, '&lt;/thinking&gt;');
        let nextContent = nextBody;
        if (safeNextThinking) {
          nextContent = nextBody
            ? `<thinking>${safeNextThinking}</thinking>\n\n${nextBody}`
            : `<thinking>${safeNextThinking}</thinking>`;
        }
        const prev = mapped[mapped.length - 1];
        prev.content = this.mergeContinuationText(prev.content || '', nextContent);
        if (nextTurn.streaming) prev.isStreaming = true;
        continue;
      }

      const thinking = typeof turn.thinking === 'string' ? turn.thinking.trim() : '';
      const safeThinking = thinking.replace(/<\/thinking>/g, '&lt;/thinking&gt;');
      const streaming = Boolean(turn.streaming);
      const richTools = Array.isArray(turn.toolUses) && turn.toolUses.length > 0 ? turn.toolUses : undefined;
      let content = body;
      if (safeThinking) {
        if (streaming && !body.trim() && !richTools) {
          content = `<thinking>${safeThinking}`;
        } else {
          content = body ? `<thinking>${safeThinking}</thinking>\n\n${body}` : `<thinking>${safeThinking}</thinking>`;
        }
      }
      const toolUses = richTools
        ?? (this.hostContext
          ? projectProductToolPresentations(turn, { sessionId: this.hostContext.chat.id, registrations: this.presentationRegistrations })
          : undefined);
      mapped.push({
        id: this.generateId(),
        role,
        content,
        ...(toolUses && toolUses.length > 0 ? { toolUses } : {}),
        ...(streaming ? { isStreaming: true } : {}),
        timestamp: turn.timestamp ? new Date(turn.timestamp) : new Date()
      });
    }
    return mapped;
  }

  private parseCompactionPayload(raw: string | null | undefined): UnifiedMessage['compaction'] | null {
    if (!raw || !raw.trim()) return null;
    try {
      const obj = JSON.parse(raw);
      if (!obj || typeof obj !== 'object') return null;
      return {
        tokensBefore: typeof obj.tokensBefore === 'number' ? obj.tokensBefore : 0,
        tokensAfter: typeof obj.tokensAfter === 'number' ? obj.tokensAfter : 0,
        contextWindow: typeof obj.contextWindow === 'number' ? obj.contextWindow : 0,
        model: typeof obj.model === 'string' ? obj.model : undefined,
        summary: typeof obj.summary === 'string' ? obj.summary : undefined,
        usedFallback: obj.usedFallback === true
      };
    } catch {
      return null;
    }
  }

  private resetWorkspaceTranscriptPagination(): void {
    this.hasMoreAbove = false;
    this.isLoadingMore = false;
    this.workspaceTranscriptStartIndex = 0;
    this.workspaceTranscriptTotalTurns = 0;
    this.stopTranscriptPoll();
    this.lastTranscriptFingerprint = null;
    this.externalUpdateLabel = null;
    this.liveCliAcceptingInput = false;
    this.liveCliQueuedMessages = [];
    this.transcriptMetadata = null;
    this.selectedRouteState = null;
    this.userExplicitlyPickedModel = false;
  }

  externalUpdateLabel: string | null = null;
  liveCliAcceptingInput = false;
  liveCliQueuedMessages: string[] = [];
  private transcriptPollTimer?: ReturnType<typeof setTimeout>;
  private transcriptPollInFlight = false;
  private lastTranscriptFingerprint: string | null = null;
  private lastLocalTurnEndedAt = 0;
  private liveTranscriptSource?: EventSource;
  private liveTranscriptSessionId: string | null = null;

  /**
   * Preserves uncommitted local failed/stopped turns (and very recently finished local turns
   * whose disk flush may still be catching up) when a workspace transcript snapshot arrives
   * from disk without them. Prevents rendered errors & diagnostics from vanishing seconds later.
   */
  private mergeTranscriptWithLocalErrors(
    mapped: UnifiedMessage[],
    localMessages: UnifiedMessage[],
    fromCachedStorage = false,
    diskTotalTurns = mapped.length,
    cachedDiskTotalTurns = 0
  ): UnifiedMessage[] {
    if (!localMessages || localMessages.length === 0) {
      return mapped;
    }
    const normalize = (msgs: UnifiedMessage[]): UnifiedMessage[] =>
      msgs.map(m => (m.isStreaming ? { ...m, isStreaming: false } : m));

    if (mapped.length === 0) {
      const hasLocalErrorOrStop = localMessages.some(m => Boolean(m.error || m.stopped));
      const justFinishedLocally = !fromCachedStorage && (Date.now() - this.lastLocalTurnEndedAt) < 15_000;
      if (hasLocalErrorOrStop || justFinishedLocally) {
        return normalize(localMessages);
      }
      return mapped;
    }

    const trailingErrors = this.extractPersistableWorkspaceMessages(localMessages);
    if (trailingErrors.length === 0) {
      return mapped;
    }

    const lastMapped = mapped[mapped.length - 1];
    const appendDedupedTrailing = (base: UnifiedMessage[], tail: UnifiedMessage[]): UnifiedMessage[] => {
      const normalizedTail = normalize(tail);
      const deduped = normalizedTail.length > 0
        && base.length > 0
        && base[base.length - 1].role === 'user'
        && normalizedTail[0].role === 'user'
        && base[base.length - 1].content === normalizedTail[0].content
        ? normalizedTail.slice(1)
        : normalizedTail;
      return deduped.length > 0 ? [...base, ...deduped] : base;
    };

    // If the CLI persisted the failed user prompt on disk without an assistant reply yet,
    // the transcript ends on a 'user' turn (diskTotalTurns may have advanced by +1 for that prompt).
    // Always preserve the trailing local error/stopped message(s) in both live polls and reloads.
    if (lastMapped.role === 'user') {
      return appendDedupedTrailing(mapped, trailingErrors);
    }

    if (fromCachedStorage) {
      // Cached workspace messages only hold uncommitted trailing error/stopped turns.
      // Drop them only once a newer healthy assistant turn has been persisted past our baseline.
      if (lastMapped.role === 'assistant' && diskTotalTurns > cachedDiskTotalTurns) {
        return mapped;
      }
      return appendDedupedTrailing(mapped, trailingErrors);
    }

    // Live transcript snapshot while staying in the same chat:
    // If disk has fewer turns than local, preserve the uncommitted error/stopped tail.
    if (mapped.length < localMessages.length) {
      return appendDedupedTrailing(mapped, trailingErrors);
    }

    // If disk wrote an empty/partial assistant placeholder at the same length as our local error,
    // keep the richer local error + diagnostics instead of wiping it on the transcript poll.
    const lastLocal = localMessages[localMessages.length - 1];
    if (mapped.length === localMessages.length
        && lastLocal
        && (lastLocal.error || lastLocal.stopped)
        && lastMapped.role === 'assistant'
        && !lastMapped.error) {
      const mappedText = (lastMapped.content || '').trim();
      const localText = (lastLocal.content || '').trim();
      if (!mappedText || mappedText === localText || localText.startsWith(mappedText)) {
        return [...mapped.slice(0, -1), { ...lastLocal, isStreaming: false }];
      }
    }

    return mapped;
  }

  /**
   * In workspace mode the CLI transcript owns normal history, so browser storage only caches
   * trailing uncommitted failed/stopped turns (after the last healthy assistant reply) so
   * errors survive tab switches and page reloads without bloating localStorage.
   */
  private extractPersistableWorkspaceMessages(messages?: UnifiedMessage[]): UnifiedMessage[] {
    if (!messages || messages.length === 0) return [];
    if (!messages.some(m => Boolean(m.error || m.stopped))) return [];
    let lastCommittedIdx = -1;
    for (let i = messages.length - 1; i >= 0; i--) {
      const m = messages[i];
      if (m.role === 'assistant' && !m.error && !m.stopped && !m.isStreaming) {
        lastCommittedIdx = i;
        break;
      }
    }
    const tail = messages.slice(lastCommittedIdx + 1);
    if (!tail.some(m => Boolean(m.error || m.stopped))) return [];
    return tail.map(m => (m.isStreaming ? { ...m, isStreaming: false } : m));
  }

  private normalizeLoadedSession(session: ChatSession): ChatSession {
    const rawMessages = Array.isArray(session?.messages) ? session.messages : [];
    return {
      ...session,
      messages: rawMessages.map(msg => ({
        ...msg,
        isStreaming: false,
        timestamp: msg.timestamp instanceof Date ? msg.timestamp : new Date(msg.timestamp || Date.now())
      }))
    };
  }

  private closeLiveTranscriptStream(): void {
    if (this.liveTranscriptSource) {
      try {
        this.liveTranscriptSource.close();
      } catch {
        // Ignore close errors on already-closed EventSource instances.
      }
      this.liveTranscriptSource = undefined;
    }
    this.liveTranscriptSessionId = null;
  }

  private stopTranscriptPoll(): void {
    if (this.transcriptPollTimer) {
      clearTimeout(this.transcriptPollTimer);
      this.transcriptPollTimer = undefined;
    }
    this.transcriptPollInFlight = false;
    this.closeLiveTranscriptStream();
  }

  private scheduleTranscriptPoll(sessionId: string, delayMs: number): void {
    if (this.transcriptPollTimer) {
      clearTimeout(this.transcriptPollTimer);
      this.transcriptPollTimer = undefined;
    }
    this.transcriptPollInFlight = false;
    if (this.managedEmbedding || this.harnessViewDestroyed || !this.sessionChat || this.sessionChat.id !== sessionId) {
      this.closeLiveTranscriptStream();
      return;
    }
    if (this.liveTranscriptSource && this.liveTranscriptSessionId === sessionId) {
      return;
    }
    if (!this.ngZone) return;
    this.ngZone.runOutsideAngular(() => {
      this.transcriptPollTimer = setTimeout(() => {
        this.transcriptPollTimer = undefined;
        if (this.harnessViewDestroyed || !this.sessionChat || this.sessionChat.id !== sessionId) return;
        // Stay outside Angular's zone when hidden or busy so passive timers never trigger change detection.
        if (document.visibilityState === 'hidden' || this.workspaceTranscriptLoading
            || this.isLoadingMore || this.lifecycleBusy || this.transcriptPollInFlight
            || (this.isStreaming && !this.liveTranscriptSource && !this.externalUpdateLabel && this.lastTranscriptFingerprint === null)) {
          this.scheduleTranscriptPoll(sessionId, this.viewActive === false ? 12_000 : 4_000);
          return;
        }
        this.ngZone.run(() => this.pollTranscriptStatus(sessionId));
      }, delayMs);
    });
  }

  private attachLiveTranscriptStream(sessionId: string, dir: string, revision: number): void {
    if (this.managedEmbedding || this.harnessViewDestroyed || this.isStreaming
        || this.viewActive === false
        || !this.sessionChat || this.sessionChat.id !== sessionId
        || typeof EventSource === 'undefined') {
      return;
    }
    if (this.liveTranscriptSource && this.liveTranscriptSessionId === sessionId) {
      return;
    }
    this.closeLiveTranscriptStream();
    if (this.transcriptPollTimer) {
      clearTimeout(this.transcriptPollTimer);
      this.transcriptPollTimer = undefined;
    }
    const loadedWindow = Math.min(Math.max(INITIAL_WORKSPACE_TRANSCRIPT_PAGE_SIZE, this.messages.length + OLDER_WORKSPACE_TRANSCRIPT_PAGE_SIZE), 500);
    const params = new URLSearchParams({
      workingDirectory: dir,
      sessionId,
      limit: String(loadedWindow)
    });
    if (this.lastTranscriptFingerprint) {
      params.set('sinceFingerprint', this.lastTranscriptFingerprint);
    }
    const rawUrl = `${this.agentChatService.backendUrl}/agents/chat/workspace/transcript/live?${params.toString()}`;
    const url = this.endpointRouter ? this.endpointRouter.resolve(rawUrl) : rawUrl;
    this.ngZone.runOutsideAngular(() => {
      let es: EventSource;
      try {
        es = new EventSource(url);
      } catch {
        this.ngZone.run(() => this.scheduleTranscriptPoll(sessionId, 2_500));
        return;
      }
      this.liveTranscriptSource = es;
      this.liveTranscriptSessionId = sessionId;

      es.addEventListener('lease', (event: MessageEvent) => {
        this.ngZone.run(() => {
          if (this.harnessViewDestroyed || this.sessionChat?.id !== sessionId) return;
          try {
            const payload = JSON.parse(event.data);
            const lease = this.agentChatService.normalizeLeasePayload?.(payload, sessionId, dir);
            if (lease) this.applyLeaseState(lease);
          } catch {
            // Ignore malformed SSE frames.
          }
        });
      });

      es.addEventListener('snapshot', (event: MessageEvent) => {
        this.ngZone.run(() => {
          if (this.harnessViewDestroyed || this.sessionChat?.id !== sessionId) {
            this.closeLiveTranscriptStream();
            return;
          }
          if (revision !== this.lifecycleRevision || this.isStreaming) {
            this.closeLiveTranscriptStream();
            this.scheduleTranscriptPoll(sessionId, 4_000);
            return;
          }
          try {
            const payload = JSON.parse(event.data);
            this.applyTranscriptSnapshot(payload, sessionId);
          } catch {
            // Ignore malformed SSE frames.
          }
        });
      });

      es.addEventListener('idle', (event: MessageEvent) => {
        this.ngZone.run(() => {
          this.closeLiveTranscriptStream();
          if (this.harnessViewDestroyed || this.sessionChat?.id !== sessionId) {
            return;
          }
          let payload: { reason?: string; externallyActive?: boolean } | null = null;
          try {
            if (typeof event?.data === 'string' && event.data) {
              payload = JSON.parse(event.data);
            }
          } catch {
            // Ignore malformed idle payload.
          }
          if (payload?.reason === 'reconnect' && payload.externallyActive && !this.isStreaming) {
            this.scheduleTranscriptPoll(sessionId, 250);
            return;
          }
          if (payload && payload.externallyActive === false && this.externalUpdateLabel) {
            this.externalUpdateLabel = null;
            this.cdr.markForCheck();
          }
          this.scheduleTranscriptPoll(sessionId, payload?.externallyActive === false ? 1_500 : (this.viewActive === false ? 12_000 : 5_000));
        });
      });

      es.onerror = () => {
        this.ngZone.run(() => {
          this.closeLiveTranscriptStream();
          if (!this.harnessViewDestroyed && this.sessionChat?.id === sessionId) {
            this.scheduleTranscriptPoll(sessionId, 4_000);
          }
        });
      };
    });
  }

  private pollTranscriptStatus(sessionId: string): void {
    if (this.managedEmbedding || this.harnessViewDestroyed || !this.sessionChat || this.sessionChat.id !== sessionId) {
      this.closeLiveTranscriptStream();
      return;
    }
    const dir = this.agentWorkingDirectory();
    if (!dir) return;

    // While hidden, streaming locally, or busy, back off quietly and check again later.
    if (document.visibilityState === 'hidden' || this.isStreaming || this.workspaceTranscriptLoading
        || this.isLoadingMore || this.lifecycleBusy || this.transcriptPollInFlight) {
      if (this.isStreaming) {
        this.closeLiveTranscriptStream();
        // Local web run will advance the transcript; re-seed fingerprint once it finishes.
        this.lastTranscriptFingerprint = null;
        if (this.externalUpdateLabel) {
          this.externalUpdateLabel = null;
          this.cdr.markForCheck();
        }
      }
      this.scheduleTranscriptPoll(sessionId, this.viewActive === false ? 12_000 : 4_000);
      return;
    }

    const revision = this.lifecycleRevision;
    this.transcriptPollInFlight = true;
    this.http.get<{
      sessionId: string;
      source: string;
      fingerprint: string;
      lastModifiedMillis: number;
      externallyActive: boolean;
      activeReason?: string | null;
      liveCliAcceptingInput?: boolean;
      liveQueuedMessages?: string[];
      lease?: Record<string, unknown> | null;
    }>(`${this.agentChatService.backendUrl}/agents/chat/workspace/transcript/status`, {
      params: { workingDirectory: dir, sessionId },
      context: new HttpContext().set(SKIP_ERROR_SNACKBAR, true)
    }).pipe(takeUntil(this.destroy$)).subscribe({
      next: status => {
        this.transcriptPollInFlight = false;
        if (this.harnessViewDestroyed || this.sessionChat?.id !== sessionId) {
          return;
        }
        if (status.lease) {
          const lease = this.agentChatService.normalizeLeasePayload?.(status.lease, sessionId, dir);
          if (lease) this.applyLeaseState(lease);
        }
        if (revision !== this.lifecycleRevision || this.isStreaming) {
          this.scheduleTranscriptPoll(sessionId, 4_000);
          return;
        }
        if (typeof status.liveCliAcceptingInput === 'boolean') {
          this.liveCliAcceptingInput = status.liveCliAcceptingInput;
        }
        if (Array.isArray(status.liveQueuedMessages)) {
          this.liveCliQueuedMessages = [...status.liveQueuedMessages];
        }
        const recentLocalTurn = this.lastLocalTurnEndedAt > 0
          && (Date.now() - this.lastLocalTurnEndedAt) < 12_000;
        const reasonText = (status.activeReason || '').toLowerCase();
        const hasActiveExternalWork = Boolean(status.liveCliAcceptingInput)
          || reasonText.includes('process')
          || reasonText.includes('responding')
          || reasonText.startsWith('running');
        const isLocalTurnEcho = recentLocalTurn && !hasActiveExternalWork;
        const effectiveExternallyActive = status.externallyActive && !isLocalTurnEcho;
        const nextLabel = effectiveExternallyActive ? (status.activeReason || 'Updating') : null;
        if (nextLabel !== this.externalUpdateLabel) {
          this.externalUpdateLabel = nextLabel;
          this.cdr.markForCheck();
        }
        const changed = this.lastTranscriptFingerprint !== null
          && status.fingerprint !== this.lastTranscriptFingerprint;
        this.lastTranscriptFingerprint = status.fingerprint;
        if (effectiveExternallyActive && !this.isStreaming) {
          if (status.activeReason?.startsWith('Running') && !this.discoveringRun
              && typeof this.agentChatService.discoverRun === 'function') {
            void this.discoverCurrentRun();
          }
          if (this.viewActive !== false && typeof EventSource !== 'undefined') {
            this.attachLiveTranscriptStream(sessionId, dir, revision);
            return;
          }
        }
        if (changed && !this.isStreaming && !isLocalTurnEcho) {
          this.refreshTranscriptSilently(sessionId, dir, revision, effectiveExternallyActive);
        } else {
          const nextDelay = effectiveExternallyActive ? 2_500 : (this.viewActive === false ? 12_000 : 6_000);
          this.scheduleTranscriptPoll(sessionId, nextDelay);
        }
      },
      error: () => {
        this.transcriptPollInFlight = false;
        if (this.harnessViewDestroyed || this.sessionChat?.id !== sessionId) {
          return;
        }
        this.scheduleTranscriptPoll(sessionId, 10_000);
      }
    });
  }

  private applyTranscriptSnapshot(
    transcript: {
      sessionId?: string;
      turns?: Array<ProductDisplayTurn & { thinking?: string | null; toolUses?: ToolUseEvent[]; streaming?: boolean; timestamp?: string | null }>;
      totalTurns?: number;
      startIndex?: number;
      hasMore?: boolean;
      externallyActive?: boolean;
      activeReason?: string | null;
      fingerprint?: string | null;
      liveCliAcceptingInput?: boolean;
      liveQueuedMessages?: string[];
      metadata?: {
        source?: string | null;
        sourceDisplayName?: string | null;
        framework?: string | null;
        provider?: string | null;
        model?: string | null;
        thinkingLevel?: string | null;
        route?: string | null;
        gitBranch?: string | null;
      } | null;
    },
    sessionId: string
  ): void {
    if (this.sessionChat?.id !== sessionId || this.isStreaming) {
      return;
    }
    if (transcript.metadata) {
      this.transcriptMetadata = transcript.metadata;
    }
    const container = this.conversationArea?.nativeElement;
    const wasPinned = this.shouldScrollToBottom
      || this.scrollForcePin
      || (this.stickyScroll
        ? this.stickyScroll.isPinned
        : (!container
          || container.clientHeight === 0
          || (container.scrollHeight - container.scrollTop - container.clientHeight) <= StickyBottomScrollDirective.BOTTOM_THRESHOLD_PX));
    const prevScrollTop = container ? container.scrollTop : 0;

    const mapped = this.mapTranscriptTurns(transcript.turns || []);
    const totalTurns = typeof transcript.totalTurns === 'number' ? transcript.totalTurns : mapped.length;
    const startIndex = typeof transcript.startIndex === 'number' ? transcript.startIndex : 0;
    const prevStartIndex = this.workspaceTranscriptStartIndex;
    for (let i = 0; i < mapped.length; i++) {
      const prevIdx = (startIndex + i) - prevStartIndex;
      if (prevIdx < 0 || prevIdx >= this.messages.length) continue;
      const prev = this.messages[prevIdx];
      const next = mapped[i];
      if (prev.role === next.role
          && prev.content === next.content
          && Boolean(prev.isStreaming) === Boolean(next.isStreaming)
          && this.sameToolUses(prev.toolUses, next.toolUses)) {
        mapped[i] = prev;
      } else if (prev.role === next.role) {
        // Keep stable DOM identity on live-updating turns so markdown, tool cards,
        // and intra-turn scroll containers update smoothly without tearing down DOM state.
        mapped[i] = { ...next, id: prev.id };
      }
    }
    this.messages = this.mergeTranscriptWithLocalErrors(mapped, this.messages, false, totalTurns);
    this.workspaceTranscriptTotalTurns = totalTurns;
    this.workspaceTranscriptStartIndex = startIndex;
    this.hasMoreAbove = Boolean(transcript.hasMore) && startIndex > 0;
    if (typeof transcript.fingerprint === 'string' && transcript.fingerprint) {
      this.lastTranscriptFingerprint = transcript.fingerprint;
    }
    if (typeof transcript.externallyActive === 'boolean') {
      this.externalUpdateLabel = transcript.externallyActive
        ? (transcript.activeReason || 'Updating')
        : null;
    }
    if (typeof transcript.liveCliAcceptingInput === 'boolean') {
      this.liveCliAcceptingInput = transcript.liveCliAcceptingInput;
    }
    if (Array.isArray(transcript.liveQueuedMessages)) {
      this.liveCliQueuedMessages = [...transcript.liveQueuedMessages];
    }
    if (this.currentSession) {
      this.currentSession.messages = [...this.messages];
      this.currentSession.messageCount = totalTurns;
    }
    this.saveTranscriptCache(this.agentWorkingDirectory(), sessionId);
    if (wasPinned) {
      this.shouldScrollToBottom = true;
    }
    this.cdr.markForCheck();
    if (container && container.clientHeight > 0 && !wasPinned) {
      container.scrollTop = prevScrollTop;
    }
  }

  private sameToolUses(a?: ToolUseEvent[], b?: ToolUseEvent[]): boolean {
    const lenA = a?.length ?? 0;
    const lenB = b?.length ?? 0;
    if (lenA !== lenB) return false;
    if (lenA === 0) return true;
    for (let i = 0; i < lenA; i++) {
      const x = a![i];
      const y = b![i];
      if (x.callId !== y.callId || x.tool !== y.tool || x.status !== y.status
          || x.ok !== y.ok || x.detail?.preview !== y.detail?.preview
          || x.detail?.error !== y.detail?.error) {
        return false;
      }
    }
    return true;
  }

  private refreshTranscriptSilently(sessionId: string, dir: string, revision: number, externallyActive: boolean): void {
    const loadedWindow = Math.max(INITIAL_WORKSPACE_TRANSCRIPT_PAGE_SIZE, this.messages.length + 10);
    this.http.get<{
      sessionId: string;
      turns: Array<ProductDisplayTurn & { thinking?: string | null; toolUses?: ToolUseEvent[]; streaming?: boolean; timestamp?: string | null }>;
      totalTurns?: number;
      startIndex?: number;
      hasMore?: boolean;
      externallyActive?: boolean;
      activeReason?: string | null;
      fingerprint?: string | null;
      liveCliAcceptingInput?: boolean;
      liveQueuedMessages?: string[];
    }>(
      `${this.agentChatService.backendUrl}/agents/chat/workspace/transcript`,
      {
        params: {
          workingDirectory: dir,
          sessionId,
          limit: String(Math.min(loadedWindow, 500)),
          rich: 'true'
        },
        context: new HttpContext().set(SKIP_ERROR_SNACKBAR, true)
      }
    ).pipe(takeUntil(this.destroy$)).subscribe({
      next: transcript => {
        if (this.harnessViewDestroyed || this.sessionChat?.id !== sessionId) {
          return;
        }
        if (revision !== this.lifecycleRevision || this.isStreaming) {
          this.scheduleTranscriptPoll(sessionId, 4_000);
          return;
        }
        this.applyTranscriptSnapshot(transcript, sessionId);
        this.scheduleTranscriptPoll(sessionId, externallyActive ? 2_500 : 4_000);
      },
      error: () => {
        if (this.harnessViewDestroyed || this.sessionChat?.id !== sessionId) {
          return;
        }
        this.scheduleTranscriptPoll(sessionId, 8_000);
      }
    });
  }

  /**
   * Check whether a turn has any in-flight tool call that has not completed yet.
   */
  hasRunningToolCall(message: UnifiedMessage): boolean {
    return Boolean(message.toolUses?.some(call => call.status && call.status !== 'completed'));
  }

  /**
   * True when this turn is actively receiving intra-turn updates (local streaming,
   * running tool calls, or live-tailing an externally active session's latest turn).
   */
  isActiveTurn(message: UnifiedMessage, index: number): boolean {
    if (message.isStreaming || this.hasRunningToolCall(message)) return true;
    return index === this.messages.length - 1
      && (this.isStreaming || Boolean(this.externalUpdateLabel));
  }

  /**
   * Check if a message is considered "large" based on content length.
   * Never clamp actively streaming messages (or turns with running tool calls) into an inner
   * 400px scroll box — doing so traps long thinking/text streams while the outer scrollbar
   * follows the bottom. Completed or live-tailed large turns still auto-scroll internally
   * via appStickyBottomScroll when the user is at the bottom of the turn.
   */
  isLargeMessage(message: UnifiedMessage): boolean {
    if (message.isStreaming || this.hasRunningToolCall(message)) return false;
    return message.content.length > this.LARGE_MESSAGE_THRESHOLD;
  }

  ngAfterViewChecked(): void {
    if (this.shouldScrollToBottom) {
      this.scrollToBottom();
      this.shouldScrollToBottom = false;
    }
  }

  // ═══════════════════════════════════════════════════════════════════════════════
  // SESSION MANAGEMENT
  // ═══════════════════════════════════════════════════════════════════════════════

  private loadSessions(): void {
    if (this.oneOffMode) {
      this.showHistorySidebar = false;
      this.showFolderSidebar = false;
      this.showSettings = false;
      return;
    }
    if (this.managedEmbedding) {
      this.sessions = [];
      this.syncedSessions = [];
      this.refreshWorkspaceTranscript();
      return;
    }
    const stored = localStorage.getItem(this.sessionStorageKey);
    if (stored) {
      try {
        const parsed = JSON.parse(stored);
        this.sessions = Array.isArray(parsed)
          ? parsed.map((session: ChatSession) => this.normalizeLoadedSession(session))
          : [];
      } catch (e) {
        this.sessions = [];
      }
    }

    if (this.sessionChat) {
      this.showHistorySidebar = false;
      try {
        if (!this.composerText) this.composerText = localStorage.getItem(this.draftKey) || '';
      } catch { /* Storage blocked: start with an empty composer. */ }
      this.refreshWorkspaceTranscript();
      return;
    }

    // Restore the last active ad-hoc local chat when still present in browser storage so
    // reloading or navigating back to /single-chat keeps fresh and failed chats intact.
    let activeId: string | null = null;
    try {
      activeId = localStorage.getItem(this.sessionStorageKey + ':active');
    } catch { /* ignore storage errors */ }
    const activeSession = activeId
      ? this.sessions.find(session => session.id === activeId && !session.archived)
      : undefined;
    if (activeSession) {
      this.currentSession = activeSession;
      this.messages = [...activeSession.messages];
      this.currentConversationId = activeSession.conversationId || null;
      if (activeSession.agentName) {
        this.selectedAgent = this.agents.find(a => a.name === activeSession.agentName) || this.selectedAgent;
      }
      this.shouldScrollToBottom = true;
      this.scrollForcePin = true;
      this.syncChatLeaseForCurrentSession();
      this.resumeSavedRun();
    }

    // Also load synced sessions from backend (full server only)
    if (!isHarnessBackendMode()) {
      this.loadSyncedSessions();
    }
  }

  workspaceTranscriptLoading = false;
  workspaceTranscriptFailed = false;

  /** The CLI transcript owns workspace history; browser storage only supplies UI metadata. */
  refreshWorkspaceTranscript(forceFetch = false): void {
    if (!this.sessionChat || !this.agentWorkingDirectory() || this.lifecycleBusy || this.harnessViewDestroyed) return;
    const chat = this.sessionChat;
    const revision = this.invalidateLifecycle();
    const sameSession = this.currentSession?.id === chat.id;
    const cached = this.sessions.find(session => session.id === chat.id);
    const fromInMemory = sameSession && this.messages.length > 0;
    const previousMessages = fromInMemory
      ? [...this.messages]
      : (Array.isArray(cached?.messages) ? [...cached!.messages] : []);
    const cachedDiskCount = typeof cached?.messageCount === 'number' ? cached.messageCount : 0;
    const session: ChatSession = {
      ...cached,
      id: chat.id,
      name: this.managedEmbedding ? chat.name : cached?.name || chat.name,
      ...(this.hostContext ? { agentName: this.hostContext.agentName, titleManuallySet: true } : {}),
      messages: [],
      createdAt: cached?.createdAt || new Date().toISOString(),
      updatedAt: cached?.updatedAt || new Date().toISOString(),
      source: 'kompile',
      synced: false
    };
    this.resetHarnessDisplay();
    this.resetWorkspaceTranscriptPagination();
    this.currentSession = session;
    this.sessions = [session, ...this.sessions.filter(item => item.id !== chat.id)];
    this.messages = fromInMemory && !this.managedEmbedding ? previousMessages : [];
    this.currentConversationId = session.conversationId || null;
    this.agentSession = null;
    this.syncChatLeaseForCurrentSession();
    if (!sameSession) {
      this.pendingAttachments = [];
      this.renderedMarkdownCache.clear();
      this.segmentCache.clear();
    }
    const cacheKey = this.transcriptCacheKey(this.agentWorkingDirectory(), chat.id);
    const cachedPage = !this.managedEmbedding && cacheKey
      ? UnifiedChatComponent.transcriptPageCache.get(cacheKey)
      : undefined;
    if (cachedPage && !forceFetch) {
      this.messages = [...cachedPage.messages];
      this.transcriptMetadata = cachedPage.metadata ?? null;
      this.workspaceTranscriptTotalTurns = cachedPage.totalTurns;
      this.workspaceTranscriptStartIndex = cachedPage.startIndex;
      this.hasMoreAbove = cachedPage.hasMore && cachedPage.startIndex > 0;
      this.isLoadingMore = false;
      this.lastTranscriptFingerprint = cachedPage.fingerprint;
      this.liveCliAcceptingInput = cachedPage.liveCliAcceptingInput;
      this.liveCliQueuedMessages = [...cachedPage.liveQueuedMessages];
      this.externalUpdateLabel = cachedPage.externallyActive ? cachedPage.activeReason : null;
      this.workspaceTranscriptLoading = false;
      this.workspaceTranscriptFailed = false;
      session.messages = [...this.messages];
      session.messageCount = cachedPage.totalTurns;
      this.shouldScrollToBottom = true;
      this.scrollForcePin = true;
      this.updateMonitorSubscription();
      this.cdr.markForCheck();
      this.stickyScroll?.pinToBottom();
      this.emitHostEvent({ type: 'session', status: 'ready' });
      this.resumeSavedRun();
      // Validate cached fingerprint via O(1) /transcript/status; only fetch fresh turns if changed.
      this.scheduleTranscriptPoll(chat.id, 0);
      return;
    }

    this.workspaceTranscriptLoading = true;
    this.workspaceTranscriptFailed = false;
    this.updateMonitorSubscription();
    this.cdr.markForCheck();
    const failed = () => {
      this.workspaceTranscriptLoading = false;
      this.workspaceTranscriptFailed = true;
      this.snackBar.open('Failed to load CLI transcript. Open the chat again to retry.', 'Dismiss', { duration: ERROR_SNACKBAR_DURATION_MS });
      this.cdr.markForCheck();
    };
    const params: Record<string, string> = {
      workingDirectory: this.agentWorkingDirectory()!,
      sessionId: chat.id
    };
    if (!this.managedEmbedding) {
      params['limit'] = String(INITIAL_WORKSPACE_TRANSCRIPT_PAGE_SIZE);
      params['rich'] = 'true';
    }
    this.http.get<{
      sessionId: string;
      turns: Array<ProductDisplayTurn & { thinking?: string | null; toolUses?: ToolUseEvent[]; streaming?: boolean; timestamp?: string | null }>;
      totalTurns?: number;
      startIndex?: number;
      hasMore?: boolean;
      externallyActive?: boolean;
      activeReason?: string | null;
      fingerprint?: string | null;
      liveCliAcceptingInput?: boolean;
      liveQueuedMessages?: string[];
      metadata?: {
        source?: string | null;
        sourceDisplayName?: string | null;
        framework?: string | null;
        provider?: string | null;
        model?: string | null;
        thinkingLevel?: string | null;
        route?: string | null;
        gitBranch?: string | null;
      } | null;
    }>(
      `${this.agentChatService.backendUrl}/agents/chat/${this.managedEmbedding ? 'product' : 'workspace'}/transcript`,
      { params }
    ).pipe(takeUntil(this.destroy$)).subscribe({
      next: transcript => {
        if (revision !== this.lifecycleRevision || this.harnessViewDestroyed) return;
        // A workspace entry already carries the canonical identity (including legacy web- IDs).
        if (transcript.sessionId !== chat.id) { failed(); return; }
        this.workspaceTranscriptLoading = false;
        this.transcriptMetadata = transcript.metadata ?? null;
        const mapped = this.mapTranscriptTurns(transcript.turns);
        const totalTurns = typeof transcript.totalTurns === 'number' ? transcript.totalTurns : mapped.length;
        this.messages = this.managedEmbedding
          ? mapped
          : this.mergeTranscriptWithLocalErrors(mapped, previousMessages, !fromInMemory, totalTurns, cachedDiskCount);
        const startIndex = typeof transcript.startIndex === 'number' ? transcript.startIndex : 0;
        this.workspaceTranscriptTotalTurns = totalTurns;
        this.workspaceTranscriptStartIndex = startIndex;
        this.hasMoreAbove = !this.managedEmbedding && Boolean(transcript.hasMore) && startIndex > 0;
        this.isLoadingMore = false;
        if (typeof transcript.fingerprint === 'string' && transcript.fingerprint) {
          this.lastTranscriptFingerprint = transcript.fingerprint;
        }
        if (typeof transcript.liveCliAcceptingInput === 'boolean') {
          this.liveCliAcceptingInput = transcript.liveCliAcceptingInput;
        }
        if (Array.isArray(transcript.liveQueuedMessages)) {
          this.liveCliQueuedMessages = [...transcript.liveQueuedMessages];
        }
        const recentLocalTurn = this.lastLocalTurnEndedAt > 0
          && (Date.now() - this.lastLocalTurnEndedAt) < 12_000;
        const reasonText = (transcript.activeReason || '').toLowerCase();
        const hasActiveExternalWork = Boolean(transcript.liveCliAcceptingInput)
          || reasonText.includes('process')
          || reasonText.includes('responding')
          || reasonText.startsWith('running');
        const isLocalTurnEcho = recentLocalTurn && !hasActiveExternalWork;
        const effectiveExternallyActive = Boolean(transcript.externallyActive) && !isLocalTurnEcho;
        if (effectiveExternallyActive) {
          this.externalUpdateLabel = transcript.activeReason || 'Updating';
        }
        session.messages = [...this.messages];
        session.messageCount = totalTurns;
        this.saveSessions();
        this.saveTranscriptCache(this.agentWorkingDirectory(), chat.id);
        this.shouldScrollToBottom = true;
        this.scrollForcePin = true;
        this.cdr.markForCheck();
        // Also pin immediately so even if an active /transcript/live snapshot or layout
        // reflow arrives before the next Angular view check, the viewport stays pinned.
        this.stickyScroll?.pinToBottom();
        this.emitHostEvent({ type: 'session', status: 'ready' });
        if (!this.harnessViewDestroyed) {
          this.resumeSavedRun();
          if (!this.managedEmbedding) {
            const dir = this.agentWorkingDirectory();
            if (effectiveExternallyActive && dir && !this.isStreaming && this.viewActive !== false && typeof EventSource !== 'undefined') {
              this.attachLiveTranscriptStream(chat.id, dir, revision);
            } else {
              this.scheduleTranscriptPoll(chat.id, this.viewActive === false ? 12_000 : 3_000);
            }
          }
        }
      },
      error: () => {
        if (revision !== this.lifecycleRevision || this.harnessViewDestroyed) return;
        failed();
      }
    });
  }

  loadSyncedSessions(): void {
    if (this.managedEmbedding || isHarnessBackendMode()) return;
    this.syncedSessionsLoading = true;
    this.chatHistoryService.getSessions().subscribe({
      next: (backendSessions) => {
        this.syncedSessions = backendSessions
          .filter(s => s.source) // Only sessions with a source (synced from CLI)
          .map(s => ({
            id: s.sessionId,
            name: s.title?.trim() || this.fallbackSessionTitle(),
            messages: [],
            createdAt: s.createdAt,
            updatedAt: s.updatedAt,
            source: s.source,
            synced: true,
            messageCount: s.messageCount
          }));
        this.syncedSessionsLoading = false;
        this.cdr.markForCheck();
      },
      error: () => {
        this.syncedSessions = [];
        this.syncedSessionsLoading = false;
        this.cdr.markForCheck();
      }
    });

    // Also check current sync status
    this.pollSyncStatus();
  }

  triggerChatSync(): void {
    if (this.managedEmbedding || isHarnessBackendMode()) return;
    this.cliTranscriptService.triggerSync().subscribe({
      next: (result) => {
        if (result.triggered) {
          this.startSyncPolling();
        } else {
          // Already running, just start polling to show progress
          this.startSyncPolling();
        }
        this.cdr.markForCheck();
      },
      error: () => {
        // Fallback: just refresh
        this.loadSyncedSessions();
      }
    });
  }

  private startSyncPolling(): void {
    if (this.syncPollTimer) return;
    this.pollSyncStatus();
    this.syncPollTimer = setInterval(() => this.pollSyncStatus(), SYNC_POLL_INTERVAL_MS);
  }

  private stopSyncPolling(): void {
    if (this.syncPollTimer) {
      clearInterval(this.syncPollTimer);
      this.syncPollTimer = null;
    }
  }

  private pollSyncStatus(): void {
    if (this.managedEmbedding || isHarnessBackendMode()) return;
    this.cliTranscriptService.getSyncStatus().subscribe({
      next: (status) => {
        const wasRunning = this.chatSyncStatus?.running;
        this.chatSyncStatus = status;

        if (status.running && !this.syncPollTimer) {
          // Sync is running (e.g. initial startup sync), start polling
          this.startSyncPolling();
        }

        if (wasRunning && !status.running) {
          // Sync just finished — refresh the session list and show completion
          this.stopSyncPolling();
          this.loadSyncedSessionsQuiet();
          this.showSyncComplete = true;
          setTimeout(() => {
            this.showSyncComplete = false;
            this.cdr.markForCheck();
          }, SYNC_COMPLETE_DURATION_MS);
        }

        this.cdr.markForCheck();
      },
      error: () => {
        this.stopSyncPolling();
      }
    });
  }

  private loadSyncedSessionsQuiet(): void {
    if (this.managedEmbedding || isHarnessBackendMode()) return;
    this.chatHistoryService.getSessions().subscribe({
      next: (backendSessions) => {
        this.syncedSessions = backendSessions
          .filter(s => s.source)
          .map(s => ({
            id: s.sessionId,
            name: s.title?.trim() || this.fallbackSessionTitle(),
            messages: [],
            createdAt: s.createdAt,
            updatedAt: s.updatedAt,
            source: s.source,
            synced: true,
            messageCount: s.messageCount
          }));
        this.cdr.markForCheck();
      },
      error: () => {}
    });
  }

  /**
   * Map an agentName (from cli-agents.json) to the corresponding source filter value
   * used for synced CLI transcript sessions.
   */
  private agentNameToSource(agentName: string | undefined): string | undefined {
    if (!agentName) return undefined;
    const map: { [key: string]: string } = {
      'claude-cli': 'claude-code',
      'codex-cli': 'codex',
      'opencode-cli': 'opencode',
      'gemini-cli': 'gemini',
      'pi-cli': 'pi',
      'kompile': 'kompile'
    };
    return map[agentName] || agentName;
  }

  /**
   * Returns only app-created (non-synced) sessions for the flat sidebar list.
   * Synced sessions are now rendered in per-source grouped sections.
   */
  getLocalSessions(): ChatSession[] {
    const query = this.chatSearchQuery.trim().toLowerCase();
    let local = this.sessions.filter(s => s.messages && s.messages.length > 0 && !s.synced);

    // Source filter
    if (this.sourceFilter && this.sourceFilter !== 'all') {
      if (this.sourceFilter === 'app') {
        local = local.filter(s => !s.source && !s.agentName);
      } else {
        local = local.filter(s =>
          s.source === this.sourceFilter ||
          this.agentNameToSource(s.agentName) === this.sourceFilter
        );
      }
    }

    if (!this.showArchivedChats) {
      local = local.filter(s => !s.archived);
    }

    if (query) {
      local = local.filter(s =>
        (s.name || '').toLowerCase().includes(query) ||
        s.messages.some(m => m.content.toLowerCase().includes(query))
      );
    }

    if (this.currentSession) {
      local = local.filter(s => s.id !== this.currentSession!.id);
    }

    return local.sort((a, b) =>
      new Date(b.updatedAt).getTime() - new Date(a.updatedAt).getTime()
    );
  }

  getAllSessions(): ChatSession[] {
    // Merge local sessions (with messages) with synced sessions
    let local = this.sessions.filter(s => s.messages && s.messages.length > 0);

    // Deduplicate synced shells against local sessions: a synced entry matching a
    // local session by id, or by normalized title + source, is the same conversation
    // seen through two channels — the local copy wins (it has full message content).
    // Local sessions without a source never collapse against sourced synced entries.
    const localIds = new Set(local.map(s => s.id));
    const localKeys = new Set(local.map(s => this.sessionDedupKey(s)).filter(k => k !== null));
    const synced = this.syncedSessions.filter(s => {
      if (localIds.has(s.id)) return false;
      const key = this.sessionDedupKey(s);
      return key === null || !localKeys.has(key);
    });

    let all = [...local, ...synced];

    // Source filter — match both synced session source AND local session agentName
    if (this.sourceFilter && this.sourceFilter !== 'all') {
      if (this.sourceFilter === 'app') {
        all = all.filter(s => !s.source && !s.agentName);
      } else {
        all = all.filter(s =>
          s.source === this.sourceFilter ||
          this.agentNameToSource(s.agentName) === this.sourceFilter
        );
      }
    }

    // Archived filter
    if (!this.showArchivedChats) {
      all = all.filter(s => !s.archived);
    }

    // Search filter
    if (this.chatSearchQuery.trim()) {
      const query = this.chatSearchQuery.toLowerCase();
      all = all.filter(s =>
        (s.name || '').toLowerCase().includes(query) ||
        (s.messages && s.messages.some(m => m.content.toLowerCase().includes(query)))
      );
    }

    // Exclude current session
    if (this.currentSession) {
      all = all.filter(s => s.id !== this.currentSession!.id);
    }

    // Sort by updatedAt descending
    all.sort((a, b) => {
      const dateA = new Date(a.updatedAt).getTime();
      const dateB = new Date(b.updatedAt).getTime();
      return dateB - dateA;
    });

    return all;
  }

  /**
   * Identity key for cross-channel session dedup: normalized title + source.
   * Null when the session has no source — app-created chats without provenance
   * must never collapse against a sourced synced session that shares a title.
   */
  private sessionDedupKey(session: ChatSession): string | null {
    const source = session.source || this.agentNameToSource(session.agentName);
    if (!source) return null;
    return (session.name || '').trim().toLowerCase() + '|' + source;
  }

  sessionMatchesSourceFilter(session: ChatSession): boolean {
    if (this.sourceFilter === 'all') return true;
    if (this.sourceFilter === 'app') return !session.source && !session.agentName;
    return session.source === this.sourceFilter ||
      this.agentNameToSource(session.agentName) === this.sourceFilter;
  }

  onSourceFilterChange(source: string): void {
    this.sourceFilter = source;
    this.cdr.markForCheck();
  }

  private lifecycleRevision = 0;
  private discoveringRun = false;
  private transcriptAfterAbsence = false;

  get lifecycleBusy(): boolean {
    return this.isStreaming || this.isLoading || this.isCompacting || this.harnessControlPending || this.workspaceTranscriptLoading || this.discoveringRun;
  }

  chatLease: ChatLeaseState | null = null;
  leaseTransferring = false;
  leaseError = '';
  private leasedSessionId: string | null = null;
  private leasedWorkingDir: string | undefined;
  private leaseTimer?: ReturnType<typeof setInterval>;
  private leasePollInFlight = false;
  private leaseChannel?: BroadcastChannel;

  get leaseBlocked(): boolean {
    return this.chatLease?.ownedByOther === true;
  }

  get writeBlocked(): boolean {
    return this.transcriptReadOnly || this.leaseBlocked;
  }

  get transcriptReadOnly(): boolean {
    return this.currentSession?.synced === true;
  }

  private initLeaseBroadcastChannel(): void {
    if (this.managedEmbedding || typeof BroadcastChannel === 'undefined') return;
    try {
      this.leaseChannel = new BroadcastChannel('kompile-chat-lease');
      this.leaseChannel.onmessage = (event: MessageEvent) => {
        const data = event?.data;
        if (!data || data.senderClientId === this.agentChatService.clientId) return;
        const currentId = this.currentSession?.id;
        if (!currentId || data.sessionId !== currentId) return;
        this.ngZone.run(() => {
          void this.refreshChatLease();
        });
      };
    } catch {
      this.leaseChannel = undefined;
    }
  }

  private postLeaseBroadcast(sessionId: string): void {
    if (!this.leaseChannel) return;
    try {
      this.leaseChannel.postMessage({
        type: 'lease-changed',
        sessionId,
        senderClientId: this.agentChatService.clientId
      });
    } catch {
      // Ignore closed/unsupported broadcast channel.
    }
  }

  private syncChatLeaseForCurrentSession(): void {
    if (!this.mounted || !this.ngZone || this.managedEmbedding || this.transcriptReadOnly || this.harnessViewDestroyed) return;
    if (typeof this.agentChatService.acquireChatLease !== 'function') return;
    const sessionId = this.currentSession?.id;
    const dir = this.agentWorkingDirectory();
    if (!sessionId) return;
    if (this.leasedSessionId && (this.leasedSessionId !== sessionId || this.leasedWorkingDir !== dir)) {
      this.agentChatService.releaseChatLease?.(this.leasedSessionId, this.leasedWorkingDir, false);
      this.postLeaseBroadcast(this.leasedSessionId);
      this.chatLease = null;
      this.leaseError = '';
    }
    this.leasedSessionId = sessionId;
    this.leasedWorkingDir = dir;
    void this.agentChatService.acquireChatLease(sessionId, dir).then(lease => {
      if (this.harnessViewDestroyed || this.currentSession?.id !== sessionId) return;
      if (lease) this.applyLeaseState(lease);
    });
    if (this.leaseTimer) {
      clearInterval(this.leaseTimer);
      this.leaseTimer = undefined;
    }
    this.ngZone.runOutsideAngular(() => {
      this.leaseTimer = setInterval(() => {
        if (this.harnessViewDestroyed || !this.leasedSessionId || this.leasePollInFlight) return;
        // Do not poll inactive panes or spectators while the browser tab is hidden.
        if (document.visibilityState === 'hidden' && (this.leaseBlocked || this.viewActive === false)) return;
        const targetId = this.leasedSessionId;
        const targetDir = this.leasedWorkingDir;
        this.leasePollInFlight = true;
        if (this.leaseBlocked) {
          const req = this.agentChatService.getChatLease?.(targetId, targetDir);
          if (!req) {
            this.leasePollInFlight = false;
            return;
          }
          void req.then(lease => {
            if (!lease || this.harnessViewDestroyed || this.currentSession?.id !== targetId) return;
            const shouldClaim = !lease.ownedByOther && !lease.ownerClientId && this.viewActive !== false;
            if (!shouldClaim && this.isLeaseStateUnchanged(lease)) return;
            this.ngZone.run(() => {
              this.applyLeaseState(lease);
              // Previous owner closed/expired: smoothly claim control if this pane is active.
              if (shouldClaim) {
                void this.agentChatService.acquireChatLease?.(targetId, targetDir);
              }
            });
          }).finally(() => {
            this.leasePollInFlight = false;
          });
        } else {
          const req = this.agentChatService.acquireChatLease?.(targetId, targetDir);
          if (!req) {
            this.leasePollInFlight = false;
            return;
          }
          void req.then(lease => {
            if (!lease || this.harnessViewDestroyed || this.currentSession?.id !== targetId) return;
            if (this.isLeaseStateUnchanged(lease)) return;
            this.ngZone.run(() => this.applyLeaseState(lease));
          }).finally(() => {
            this.leasePollInFlight = false;
          });
        }
      }, 10_000);
    });
  }

  private isLeaseStateUnchanged(lease: ChatLeaseState): boolean {
    const prev = this.chatLease;
    return Boolean(
      prev
      && prev.sessionId === lease.sessionId
      && prev.epoch === lease.epoch
      && prev.hasControl === lease.hasControl
      && prev.ownedByOther === lease.ownedByOther
      && prev.ownerClientId === lease.ownerClientId
      && prev.ownerLabel === lease.ownerLabel
      && (lease.ownedByOther || !this.leaseError)
    );
  }

  private async refreshChatLease(): Promise<void> {
    const sessionId = this.currentSession?.id;
    if (!sessionId || this.managedEmbedding || this.transcriptReadOnly || this.harnessViewDestroyed) return;
    const dir = this.agentWorkingDirectory();
    const lease = await this.agentChatService.getChatLease?.(sessionId, dir);
    if (!lease || this.harnessViewDestroyed || this.currentSession?.id !== sessionId) return;
    this.applyLeaseState(lease);
    if (!lease.ownedByOther && !lease.ownerClientId && this.viewActive !== false) {
      await this.agentChatService.acquireChatLease?.(sessionId, dir);
    }
  }

  applyLeaseState(lease: ChatLeaseState): void {
    const currentId = this.currentSession?.id;
    if (!lease || !currentId || lease.sessionId !== currentId) return;
    if (this.chatLease && lease.epoch < this.chatLease.epoch) return;
    const unchanged = this.isLeaseStateUnchanged(lease);
    this.chatLease = lease;
    if (!lease.ownedByOther) {
      this.leaseError = '';
    }
    if (!unchanged) {
      this.cdr.markForCheck();
    }
  }

  async transferChatControl(): Promise<void> {
    const sessionId = this.currentSession?.id;
    if (!sessionId || this.leaseTransferring || this.managedEmbedding || this.transcriptReadOnly) return;
    if (typeof this.agentChatService.transferChatLease !== 'function') return;
    const dir = this.agentWorkingDirectory();
    this.leaseTransferring = true;
    this.leaseError = '';
    this.cdr.markForCheck();
    try {
      const lease = await this.agentChatService.transferChatLease(sessionId, dir);
      if (this.harnessViewDestroyed || this.currentSession?.id !== sessionId) return;
      if (lease) {
        this.applyLeaseState(lease);
      } else {
        this.chatLease = {
          sessionId,
          workingDirectory: dir,
          hasControl: true,
          ownedByOther: false,
          ownerClientId: this.agentChatService.clientId,
          ownerLabel: this.agentChatService.clientLabel,
          epoch: (this.chatLease?.epoch ?? 0) + 1
        };
      }
      this.leasedSessionId = sessionId;
      this.leasedWorkingDir = dir;
      this.postLeaseBroadcast(sessionId);
      // Seamlessly attach to any live run if we were not already spectating it.
      if (!this.isStreaming) {
        this.resumeSavedRun();
      }
    } catch (error) {
      if (!this.harnessViewDestroyed) {
        this.leaseError = error instanceof Error ? error.message : 'Failed to transfer chat control';
      }
    } finally {
      this.leaseTransferring = false;
      if (!this.harnessViewDestroyed) this.cdr.markForCheck();
    }
  }

  private teardownChatLease(useBeacon: boolean): void {
    if (this.leaseTimer) {
      clearInterval(this.leaseTimer);
      this.leaseTimer = undefined;
    }
    if (this.leasedSessionId) {
      const sessionId = this.leasedSessionId;
      const dir = this.leasedWorkingDir;
      if (!this.leaseBlocked) {
        this.agentChatService.releaseChatLease?.(sessionId, dir, useBeacon);
        this.postLeaseBroadcast(sessionId);
      }
      this.leasedSessionId = null;
      this.leasedWorkingDir = undefined;
    }
    if (this.leaseChannel) {
      try { this.leaseChannel.close(); } catch { }
      this.leaseChannel = undefined;
    }
  }

  private invalidateLifecycle(): number {
    return this.lifecycleRevision = (this.lifecycleRevision || 0) + 1;
  }

  private lifecycleIsCurrent(revision: number): boolean {
    return revision === this.lifecycleRevision && !this.lifecycleBusy && !this.harnessViewDestroyed;
  }

  /** Stream/control callbacks are expected while busy, unlike idle session-switch callbacks. */
  private streamIsCurrent(revision: number): boolean {
    return revision === this.lifecycleRevision && !this.harnessViewDestroyed;
  }

  continueAsNewConversation(): void {
    if (this.lifecycleBusy || this.sessionChat || !this.transcriptReadOnly) return;
    // Copy text, not database IDs, tool state, attachments or a native session identity.
    const context = this.messages.filter(m => !m.commandOnly && (m.role === 'user' || m.role === 'assistant'))
      .map(m => ({ id: this.generateId(), role: m.role, content: m.content, timestamp: new Date(m.timestamp) }));
    this.newChat();
    this.messages = context;
    this.updateCurrentSession();
  }

  loadSyncedSession(session: ChatSession): void {
    if (this.managedEmbedding) return;
    if (this.lifecycleBusy) return;
    if (!session.synced) {
      this.loadSession(session);
      return;
    }

    const revision = this.invalidateLifecycle();
    // Imported transcript IDs are read-only, not browser harness identities.
    this.chatHistoryService.getSessionMessages(session.id).subscribe({
      next: (msgs) => {
        if (!this.lifecycleIsCurrent(revision)) return;
        this.resetHarnessDisplay();
        const messages: UnifiedMessage[] = msgs.map(m => ({
          id: 'synced-' + (m.id || Math.random().toString(36).substring(2)),
          dbId: m.id,
          role: m.role === 'USER' ? 'user' as const : m.role === 'ASSISTANT' ? 'assistant' as const : 'system' as const,
          content: m.content,
          timestamp: new Date(m.createdAt || Date.now())
        }));

        session.messages = messages;
        this.currentSession = session;
        this.messages = messages;
        this.currentConversationId = session.conversationId || null;
        this.agentSession = null;
        this.pendingAttachments = [];
        this.shouldScrollToBottom = true;
        this.scrollForcePin = true;
        this.updateMonitorSubscription();
        this.cdr.markForCheck();
      },
      error: (err) => {
        if (!this.lifecycleIsCurrent(revision)) return;
        console.error('Failed to load synced session:', err);
        this.snackBar.open('Failed to load session', 'Dismiss', { duration: ERROR_SNACKBAR_DURATION_MS });
      }
    });
  }

  private saveSessions(): void {
    if (this.managedEmbedding || this.oneOffMode) return; // The host and CLI own identity/history; never share the generic browser list.
    // Attachment payloads and live log tails stay bounded in storage: large blobs soon exhaust
    // the quota, and a failed write must never stop a message from sending.
    try {
      if (this.currentSession) {
        localStorage.setItem(this.sessionStorageKey + ':active', this.currentSession.id);
      } else {
        localStorage.removeItem(this.sessionStorageKey + ':active');
      }
      // In workspace mode the canonical transcript lives on disk in the CLI and is rehydrated
      // from /workspace/transcript; skip serializing normal message bodies so large transcripts
      // never block the main thread or exhaust storage quota, while still keeping trailing
      // uncommitted error/stopped turns so failed fresh chats survive reloads and tab switches.
      const toPersist = this.sessionChat
        ? this.sessions.map(session => ({
            ...session,
            messages: this.extractPersistableWorkspaceMessages(session.messages)
          }))
        : this.sessions;
      localStorage.setItem(this.sessionStorageKey, JSON.stringify(toPersist,
        (key, value) => {
          if (key === 'liveErrorLogOutput') {
            return undefined;
          }
          if (key === 'attachments' && Array.isArray(value)) {
            return value.map((attachment: MessageAttachment) => ({
              ...attachment, base64Data: undefined, previewUrl: undefined, textContent: undefined
            }));
          }
          if (key === 'errorDiagnostics' && value && typeof value === 'object') {
            const diag = value as ChatErrorDiagnostics;
            return {
              ...diag,
              logs: Array.isArray(diag.logs)
                ? diag.logs.map(log => ({
                    ...log,
                    tail: typeof log.tail === 'string' && log.tail.length > 4000
                      ? log.tail.slice(-4000)
                      : log.tail
                  }))
                : diag.logs
            };
          }
          return value;
        }));
    } catch (err) {
      console.warn('Could not persist chat sessions:', err);
    }
  }

  newChat(): void {
    if (this.managedEmbedding) return;
    if (this.lifecycleBusy) return; // one live transport owns this view
    if (this.sessionChat) {
      // The folder manager registers the new identity; this pane keeps its existing transcript.
      this.workspaceNewChat.emit();
      return;
    }
    this.invalidateLifecycle();
    this.resetHarnessDisplay();
    this.resetWorkspaceTranscriptPagination();
    this.queuedMessages = []; // a fresh conversation drops locally parked follow-ups
    const session: ChatSession = {
      id: this.generateSessionId(),
      name: 'New Chat',
      messages: [],
      createdAt: new Date().toISOString(),
      updatedAt: new Date().toISOString(),
      agentName: this.selectedAgent?.name
    };

    this.sessions.unshift(session);
    this.currentSession = session;
    this.messages = [];
    this.currentConversationId = null;
    this.agentSession = null; // Reset agent session for new chat
    this.pendingAttachments = [];
    this.saveSessions();
    this.updateMonitorSubscription();
    this.refreshComputerPermission(true);
    this.syncSingleChatUrl(session.id);
    this.cdr.detectChanges();
  }

  private initSingleChatIdFromRoute(): void {
    if (this.sessionChat || this.managedEmbedding || this.oneOffMode) return;
    const applyId = (rawId: string | null | undefined) => {
      const chatId = (rawId || '').trim();
      if (!chatId) {
        if (this.currentSession?.id) {
          this.syncSingleChatUrl(this.currentSession.id);
        }
        return;
      }
      if (this.currentSession?.id === chatId) {
        this.syncSingleChatUrl(chatId);
        return;
      }
      this.openSingleChatById(chatId);
    };
    const initialQuery = this.readCurrentQueryParams();
    const initialId = this.route?.snapshot?.paramMap?.get('chatId')
      || initialQuery.get('chatId')
      || initialQuery.get('sessionId');
    applyId(initialId);
    if (this.route?.paramMap) {
      this.subscriptions.push(
        this.route.paramMap.subscribe(pm => {
          const id = pm.get('chatId');
          if (id) applyId(id);
        })
      );
    }
  }

  openSingleChatById(chatId: string): void {
    const cleanId = (chatId || '').trim();
    if (!cleanId || this.sessionChat || this.managedEmbedding) return;
    const existing = this.sessions.find(s => s.id === cleanId);
    if (existing) {
      this.loadSession(existing);
      return;
    }
    const now = new Date().toISOString();
    const session: ChatSession = {
      id: cleanId,
      name: cleanId,
      messages: [],
      createdAt: now,
      updatedAt: now,
      agentName: this.selectedAgent?.name
    };
    this.sessions.unshift(session);
    this.loadSession(session);
  }

  private syncSingleChatUrl(sessionId: string | null): void {
    if (this.sessionChat || this.managedEmbedding || this.oneOffMode || !this.router) return;
    const hasRoute = !!(this.router.config?.length
      && this.router.config.some(r => r.path === 'single-chat/:chatId'));
    if (!hasRoute) return;
    const currentUrl = this.router.url || '';
    if (!currentUrl.startsWith('/single-chat')) return;
    const target = sessionId ? ['/single-chat', sessionId] : ['/single-chat'];
    const targetUrl = this.router.createUrlTree(target).toString();
    if (currentUrl === targetUrl) return;
    void this.router.navigate(target, { replaceUrl: true }).catch(() => { /* ignore */ });
  }

  loadSession(session: ChatSession): void {
    if (this.managedEmbedding) return;
    if (this.lifecycleBusy) return; // never forward controls/input into another session
    if (session.synced) { this.loadSyncedSession(session); return; }
    this.invalidateLifecycle();
    this.resetHarnessDisplay();
    this.resetWorkspaceTranscriptPagination();
    this.currentSession = session;
    this.saveSessions();
    this.messages = [...session.messages];
    this.currentConversationId = session.conversationId || null;
    this.pendingAttachments = [];
    this.refreshComputerPermission(true);

    if (session.agentName) {
      this.selectedAgent = this.agents.find(a => a.name === session.agentName) || null;
      this.refreshContextBudget();
    }

    // Reset agent session when loading a different session
    this.agentSession = null;
    this.shouldScrollToBottom = true;
    this.scrollForcePin = true;
    this.updateMonitorSubscription();
    this.syncChatLeaseForCurrentSession();
    this.syncSingleChatUrl(session.id);
    this.resumeSavedRun();
  }

  deleteSession(session: ChatSession): void {
    if (this.lifecycleBusy || session.synced) return;
    const revision = this.invalidateLifecycle();
    const dialogData: ConfirmDialogData = {
      title: 'Delete Session',
      message: `Are you sure you want to delete "${session.name}"?`,
      confirmText: 'Delete',
      confirmColor: 'warn',
      icon: 'delete'
    };

    this.dialog.open(ConfirmDialogComponent, { data: dialogData })
      .afterClosed()
      .pipe(filter(confirmed => confirmed === true))
      .subscribe(() => {
        if (!this.lifecycleIsCurrent(revision)) return;
        this.invalidateLifecycle();
        this.sessions = this.sessions.filter(s => s.id !== session.id);
        if (this.currentSession?.id === session.id) {
          this.currentSession = null;
          this.messages = [];
          this.currentConversationId = null;
          this.agentSession = null;
          this.pendingAttachments = [];
          this.updateMonitorSubscription();
        }
        this.saveSessions();
        this.cdr.detectChanges();
      });
  }

  archiveSession(session: ChatSession): void {
    session.archived = !session.archived;
    session.updatedAt = new Date().toISOString();
    this.saveSessions();
  }

  /**
   * Add a chat session to a folder.
   * Uses the session ID to associate with the folder via the backend.
   */
  addSessionToFolder(session: ChatSession, folder: ChatFolder): void {
    this.folderService.associateSession(folder.folderId, session.id).subscribe({
      next: () => {
        // Refresh folders to update session counts
        this.loadFolders();
        this.cdr.markForCheck();
      },
      error: (err) => {
        console.error('Failed to add session to folder:', err);
        this.snackBar.open('Failed to add to folder', 'Dismiss', { duration: ERROR_SNACKBAR_DURATION_MS });
      }
    });
  }

  /**
   * Remove a chat session from its current folder.
   */
  removeSessionFromFolder(session: ChatSession, folder: ChatFolder): void {
    this.folderService.disassociateSession(folder.folderId, session.id).subscribe({
      next: () => {
        // Refresh folders to update session counts
        this.loadFolders();
        this.cdr.markForCheck();
      },
      error: (err) => {
        console.error('Failed to remove session from folder:', err);
        this.snackBar.open('Failed to remove from folder', 'Dismiss', { duration: ERROR_SNACKBAR_DURATION_MS });
      }
    });
  }

  startEditSessionName(session: ChatSession): void {
    this.editingSessionId = session.id;
    this.editingSessionName = session.name;
    setTimeout(() => {
      const input = document.querySelector('.chat-name-input') as HTMLInputElement;
      if (input) {
        input.focus();
        input.select();
      }
    }, SESSION_NAME_FOCUS_DELAY_MS);
  }

  saveSessionName(session: ChatSession): void {
    if (this.editingSessionName.trim()) {
      session.name = this.editingSessionName.trim();
      session.titleManuallySet = true;
      session.autoTitle = false;
      session.updatedAt = new Date().toISOString();
      this.saveSessions();
    }
    this.cancelEditSessionName();
  }

  cancelEditSessionName(): void {
    this.editingSessionId = null;
    this.editingSessionName = '';
    this.cdr.markForCheck();
  }

  getFilteredSessions(): ChatSession[] {
    let filtered = this.sessions.filter(s => s.messages.length > 0);

    if (!this.showArchivedChats) {
      filtered = filtered.filter(s => !s.archived);
    }

    if (this.chatSearchQuery.trim()) {
      const query = this.chatSearchQuery.toLowerCase();
      filtered = filtered.filter(s =>
        s.name.toLowerCase().includes(query) ||
        s.messages.some(m => m.content.toLowerCase().includes(query))
      );
    }

    return filtered.sort((a, b) =>
      new Date(b.updatedAt).getTime() - new Date(a.updatedAt).getTime()
    );
  }

  getSessionPreview(session: ChatSession): string {
    const firstUserMsg = session.messages.find(m => m.role === 'user');
    if (!firstUserMsg) return '';
    const content = firstUserMsg.content;
    const ellipsis = '...';
    return content.length > SESSION_PREVIEW_MAX_CHARS
      ? content.substring(0, SESSION_PREVIEW_MAX_CHARS - ellipsis.length) + ellipsis
      : content;
  }

  formatSessionDate(dateString: string): string {
    const date = new Date(dateString);
    const now = new Date();
    const diffMs = now.getTime() - date.getTime();
    const diffDays = Math.floor(diffMs / MILLISECONDS_PER_DAY);

    if (diffDays === 0) {
      return date.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
    } else if (diffDays === 1) {
      return 'Yesterday';
    } else if (diffDays < DAYS_PER_WEEK) {
      return `${diffDays}d ago`;
    } else {
      return date.toLocaleDateString([], { month: 'short', day: 'numeric' });
    }
  }

  // ═══════════════════════════════════════════════════════════════════════════════
  // MESSAGING
  // ═══════════════════════════════════════════════════════════════════════════════

  trackHarnessEntry(_index: number, entry: { id: string }): string { return entry.id; }
  get harnessConnectionMessage(): string { return this.agentChatService.connectionMessage || ''; }
  get reconnectBookmark() {
    const saved = this.currentSession ? this.agentChatService.getReconnectBookmark?.(this.currentSession.id) : null;
    if (this.managedEmbedding && saved && (saved.browserSessionId !== this.hostContext!.chat.id
        || saved.agent?.name !== this.hostContext!.agentName)) return null;
    return saved;
  }
  reconnectCurrentRun(): void {
    const saved = this.reconnectBookmark;
    if (!saved || this.lifecycleBusy) return;
    if (this.managedEmbedding) this.pinHostAgent();
    else this.selectedAgent = this.agents.find(agent => agent.name === saved.agent.name) || saved.agent;
    this.observeHostRun();
    void this.sendAgentMessage('', undefined, true);
  }
  /** Navigation detaches this view, never the server's work, including browser back/forward cache. */
  @HostListener('window:pagehide')
  detachRunView(): void {
    if (this.leasedSessionId && !this.leaseBlocked) {
      this.agentChatService.releaseChatLease?.(this.leasedSessionId, this.leasedWorkingDir, true);
      this.postLeaseBroadcast(this.leasedSessionId);
    }
    if (this.isStreaming || this.isLoading || this.discoveringRun || this.agentChatService.isCurrentlyStreaming?.()) {
      this.transcriptAfterAbsence = true;
      this.invalidateLifecycle();
    }
    this.discoveringRun = false; // A cached page may return before the old lookup finishes.
    this.harnessControlPending = false;
    this.unsubscribeStreamingSubs();
    this.agentChatService.detachStreaming?.();
    this.isStreaming = false;
    this.isLoading = false;
    if (this.streamingUpdateInterval) {
      clearInterval(this.streamingUpdateInterval);
      this.streamingUpdateInterval = null;
    }
    if (this.isDetached) {
      this.cdr.reattach();
      this.isDetached = false;
    }
  }

  /** A run saved by a page that slept or reloaded reconnects by itself; reconnecting never restarts work. */
  @HostListener('window:pageshow')
  @HostListener('window:online')
  @HostListener('document:visibilitychange')
  resumeSavedRun(): void {
    if (typeof document !== 'undefined' && document.visibilityState === 'hidden') return;
    if (typeof navigator !== 'undefined' && navigator.onLine === false) return;
    if (this.harnessViewDestroyed || this.isStreaming || this.lifecycleBusy || this.transcriptReadOnly) return;
    if (this.reconnectBookmark) { this.transcriptAfterAbsence = false; this.reconnectCurrentRun(); return; }
    if (this.transcriptAfterAbsence && this.sessionChat) {
      this.transcriptAfterAbsence = false;
      this.refreshWorkspaceTranscript(true);
      return;
    }
    if (this.currentSession && typeof this.agentChatService.discoverRun === 'function') void this.discoverCurrentRun();
  }

  private async discoverCurrentRun(): Promise<void> {
    const session = this.currentSession;
    if (!session) return;
    const revision = this.lifecycleRevision;
    this.discoveringRun = true;
    this.emitHostEvent({ type: 'readiness', status: 'busy' });
    try {
      const saved = await this.agentChatService.discoverRun(session.id, this.agentWorkingDirectory());
      if (this.harnessViewDestroyed || revision !== this.lifecycleRevision || this.currentSession !== session) return;
      this.discoveringRun = false;
      if (saved) {
        // Repeated inputs such as “continue” are not identities. Use this run's recorded boundary.
        session.harnessRunStartIndex = Math.min(this.messages.length,
          saved.messageStartIndex ?? session.harnessRunStartIndex ?? this.messages.length);
        this.reconnectCurrentRun();
      } else {
        this.emitHostEvent({ type: 'readiness', status: 'idle' });
      }
    } catch (error) {
      if (!this.harnessViewDestroyed && revision === this.lifecycleRevision)
        this.harnessControlMessage = error instanceof Error ? error.message : 'Could not check ongoing chat activity';
    } finally {
      // An old lookup must not clear the busy flag of a lookup started after pagehide/pageshow.
      if (revision === this.lifecycleRevision) this.discoveringRun = false;
      if (!this.harnessViewDestroyed) this.cdr.markForCheck();
    }
  }
  private reloadAfterRun(sessionId: string): void {
    // After the terminal handlers have released the streaming state.
    setTimeout(() => {
      if (this.harnessViewDestroyed || this.currentSession?.id !== sessionId || this.lifecycleBusy) return;
      if (this.sessionChat?.id === sessionId) { this.refreshWorkspaceTranscript(true); return; }
      this.messages.push({ id: this.generateId(), role: 'system', kind: 'notice', timestamp: new Date(),
        content: 'Some live output was missed while this page was away; the full reply is in the CLI transcript.' });
      this.updateCurrentSession();
      this.cdr.markForCheck();
    });
  }
  async stopSavedRun(): Promise<void> {
    if (!this.currentSession || this.lifecycleBusy || this.leaseBlocked) return;
    try { await this.agentChatService.stopReconnectRun(this.currentSession.id); }
    catch (error) { this.harnessControlMessage = error instanceof Error ? error.message : 'Stop failed'; }
    this.cdr.detectChanges();
  }
  get harnessActivity() { return this.agentChatService.harnessActivity; }
  currentRunStatus: HarnessRunStatus | null = null;
  private runStatusPhaseStartedAt = 0;
  private runStatusLastPhase = '';

  private updateRunStatus(status: HarnessRunStatus | null): void {
    if (!status || !status.message) {
      this.currentRunStatus = null;
      this.runStatusLastPhase = '';
      this.runStatusPhaseStartedAt = 0;
      return;
    }
    const now = Date.now();
    if (typeof status.elapsedMs === 'number' && Number.isFinite(status.elapsedMs) && status.elapsedMs >= 0) {
      this.runStatusPhaseStartedAt = now - status.elapsedMs;
      this.runStatusLastPhase = status.phase;
    } else if (status.phase !== this.runStatusLastPhase || !this.runStatusPhaseStartedAt) {
      this.runStatusLastPhase = status.phase;
      this.runStatusPhaseStartedAt = now;
    }
    this.currentRunStatus = status;
  }

  get runStatusElapsedText(): string {
    if (!this.currentRunStatus || !this.runStatusPhaseStartedAt) return '';
    const elapsedSec = Math.floor(Math.max(0, Date.now() - this.runStatusPhaseStartedAt) / 1000);
    if (elapsedSec < 1) return '';
    if (elapsedSec < 60) return `${elapsedSec}s`;
    const mins = Math.floor(elapsedSec / 60);
    const secs = elapsedSec % 60;
    return `${mins}m ${secs}s`;
  }

  get runStatusPercent(): number | null {
    const status = this.currentRunStatus;
    if (!status) return null;
    const isMultiShardMidway = status.phase === 'downloading'
      && typeof status.totalFiles === 'number' && status.totalFiles > 1
      && typeof status.fileIndex === 'number' && status.fileIndex > 0 && status.fileIndex < status.totalFiles;
    const maxPct = isMultiShardMidway ? 99 : 100;
    if (typeof status.percent === 'number' && Number.isFinite(status.percent)) {
      if (isMultiShardMidway && status.percent >= 100) return null;
      return Math.max(0, Math.min(maxPct, Math.round(status.percent)));
    }
    if (typeof status.bytesDownloaded === 'number'
      && typeof status.totalBytes === 'number'
      && status.totalBytes > 0
      && status.bytesDownloaded <= status.totalBytes) {
      return Math.max(0, Math.min(maxPct, Math.round((100 * Math.max(0, status.bytesDownloaded)) / status.totalBytes)));
    }
    return null;
  }

  get showRunStatusProgressBar(): boolean {
    const phase = this.currentRunStatus?.phase || '';
    return ['resolving', 'downloading', 'converting', 'evicting', 'starting_server', 'loading_model', 'compiling']
      .includes(phase);
  }

  get runStatusHint(): string {
    const status = this.currentRunStatus;
    if (!status) return '';
    if (status.detail && status.detail.trim()) return status.detail.trim();
    if (status.phase === 'downloading') {
      return 'Downloading model weights from HuggingFace — cached on disk for future chats.';
    }
    if (status.phase === 'resolving') {
      return 'Checking local model cache and preparing the local runtime.';
    }
    if (status.phase === 'loading_model' || status.phase === 'starting_server') {
      return 'First load reads model weights into memory — subsequent turns reuse the warm model.';
    }
    if (status.phase === 'converting') {
      return 'One-time conversion to SameDiff format — cached on disk for future chats.';
    }
    return '';
  }

  showInlineRunStatus(message: UnifiedMessage): boolean {
    return Boolean(
      message.role === 'assistant'
      && message.isStreaming
      && this.currentRunStatus?.message
      && !message.content
      && !(message.toolUses && message.toolUses.length > 0)
    );
  }

  formatToolName(name: string | null | undefined): string {
    return MarkdownRendererService.prettifyToolName(name || '');
  }

  streamingHeaderLabel(message: UnifiedMessage): string {
    if (this.currentRunStatus?.message) {
      const label = runStatusShortLabel(this.currentRunStatus);
      return label ? `${label.toLowerCase()}...` : 'loading...';
    }
    const runningTool = message.toolUses?.filter(call => call.status === 'started').slice(-1)[0];
    if (runningTool) return `running ${this.formatToolName(runningTool.detail?.displayName || runningTool.toolName || runningTool.tool)}...`;
    if (message.content?.startsWith('<thinking>') && !message.content.includes('</thinking>')) {
      return 'thinking...';
    }
    return 'typing...';
  }

  get streamingBarLabel(): string {
    if (this.currentRunStatus?.message) {
      const elapsed = this.runStatusElapsedText;
      return elapsed ? `${this.currentRunStatus.message} (${elapsed})` : this.currentRunStatus.message;
    }
    const last = this.messages[this.messages.length - 1];
    if (last?.isStreaming) {
      const runningTool = last.toolUses?.filter(call => call.status === 'started').slice(-1)[0];
      if (runningTool) return `Running ${this.formatToolName(runningTool.detail?.displayName || runningTool.toolName || runningTool.tool)}...`;
      if (last.content?.startsWith('<thinking>') && !last.content.includes('</thinking>')) {
        return 'Thinking...';
      }
    }
    return 'Agent is responding...';
  }

  get activityIndicator(): ChatActivity {
    return chatActivity({ streaming: this.isStreaming, loading: this.isLoading || this.discoveringRun, compacting: this.isCompacting,
      transcriptLoading: this.workspaceTranscriptLoading, harness: this.harnessActivity,
      runStatus: this.currentRunStatus,
      message: this.messages[this.messages.length - 1],
      externalLabel: this.externalUpdateLabel });
  }
  sessionActivity(sessionId: string): ChatActivity {
    return this.currentSession?.id === sessionId ? this.activityIndicator : IDLE_CHAT_ACTIVITY;
  }
  get liveControlsReady(): boolean { return this.isStreaming && !!this.agentChatService.liveControlsReady; }
  get liveInputHistory(): string[] { return this.agentChatService.liveInputHistory || []; }
  harnessControlPending = false;
  harnessControlMessage = '';
  /** Each process log the user opened, by process id, as Enter opens a row of the CLI activity pane. */
  processLogs: Partial<Record<string, string>> = Object.create(null);
  private processGroupsFor: { activity: HarnessActivity | null; groups: HarnessProcessGroup[]; summary: string } =
    { activity: null, groups: [], summary: '' };
  /** The process list laid out as the CLI's /processes panel, rebuilt only when a new snapshot arrives. */
  get processGroups(): HarnessProcessGroup[] { return this.processView().groups; }
  /** Process counts for the panel heading, as the terminal status bar counts them. */
  get processSummary(): string { return this.processView().summary; }
  private processView(): { groups: HarnessProcessGroup[]; summary: string } {
    const activity = this.harnessActivity ?? null;
    if (this.processGroupsFor.activity !== activity) {
      const groups = groupHarnessProcesses(activity?.processes ?? []);
      const count = (key: HarnessProcessGroup['key']) => groups.find(group => group.key === key)?.entries.length ?? 0;
      const parts = [count('running') && `${count('running')} running`, count('watchers') && `${count('watchers')} watching`,
        count('recent') && `${count('recent')} finished`].filter(Boolean);
      this.processGroupsFor = { activity, groups, summary: parts.join(' · ') };
    }
    return this.processGroupsFor;
  }
  readonly harnessAgentIdentity = harnessAgentIdentity;
  readonly harnessAgentUsage = harnessAgentUsage;
  readonly harnessAgentDetails = harnessAgentDetails;
  readonly isHarnessAgent = isHarnessAgent;
  trackTranscriptBlock(_index: number, block: { key: string }): string { return block.key; }
  trackTranscriptSection(_index: number, section: { id: string }): string { return section.id; }
  /** Reuse the main transcript's sanitized markdown and bounded cache for child prose only. */
  renderHarnessMarkdown(id: string, content: string): SafeHtml {
    return this.getRenderedMarkdown({ id: `harness:${id}`, content } as UnifiedMessage);
  }
  trackProcessGroup(_index: number, group: HarnessProcessGroup): string { return group.key; }
  trackProcessView(_index: number, view: HarnessProcessView): string { return view.id; }
  /** The CLI activity pane's Delete on a process row: stop it, when this run may. */
  handleProcessKey(event: KeyboardEvent, view: HarnessProcessView): void {
    if (event.key !== 'Delete' || event.isComposing || event.repeat || event.ctrlKey || event.metaKey || event.altKey || event.shiftKey) return;
    if (!this.liveControlsReady || view.process.state !== 'RUNNING' || view.process.killable === false) return;
    event.preventDefault();
    event.stopPropagation();
    void this.sendHarnessControl('process_kill', view.id);
  }
  /** The last /command the live harness answered (/processes, /jobs, …), shown until dismissed. */
  liveCommandOutput: { command: string; text: string; ok: boolean } | null = null;
  /**
   * Messages typed while streaming without live controls, and built-in commands the live run
   * defers; sent when the run completes.
   */
  queuedMessages: string[] = [];

  /**
   * The single queue entry shown above the input: the most recent message
   * waiting to be delivered — either already accepted by the harness queue
   * (live controls) or locally parked (no live controls). Older entries stay
   * manageable in the Session Configuration → Queue section.
   */
  get latestQueued(): { text: string; source: 'harness' | 'local' | 'cli' } | null {
    const cli = this.liveCliQueuedMessages;
    if (!this.isStreaming && cli.length > 0) {
      return { text: cli[cli.length - 1], source: 'cli' };
    }
    const harness = this.liveInputHistory;
    const local = this.queuedMessages;
    if (harness.length === 0 && local.length === 0) return null;
    const harnessText = harness.length ? harness[harness.length - 1] : null;
    const localText = local.length ? local[local.length - 1] : null;
    // Prefer whichever was queued most recently; the harness history and the
    // local park fill from the same composer, so their tails are comparable.
    return harnessText !== null && (localText === null || harness.length >= local.length)
      ? { text: harnessText, source: 'harness' }
      : { text: localText!, source: 'local' };
  }
  subagentInputs: Partial<Record<string, string>> = Object.create(null);
  private harnessViewDestroyed = false;

  private resetHarnessDisplay(): void {
    this.agentChatService.harnessActivity = null;
    this.agentChatService.liveInputHistory = [];
    this.harnessControlMessage = '';
    this.processLogs = Object.create(null);
    this.liveCommandOutput = null;
    this.subagentInputs = Object.create(null);
    this.workflowApprovalMessage = '';
    this.vendorUsage = null;
    this.vendorUsageLoading = false;
  }

  /** The id the harness keys this chat's session by; sendAgentMessage sends the same one. */
  private harnessSessionKey(): string | undefined {
    return this.currentSession?.id || this.agentSession?.id;
  }
  /** The session the insights drawer reads, keyed as the harness keys this chat. */
  get insightsSessionId(): string | undefined {
    return this.harnessSessionKey();
  }
  /** The workflow team the displayed session was started with, or null when it has none. */
  get workflowTeam(): WorkflowTeam | null {
    return this.agentChatService.getWorkflowTeam?.(this.harnessSessionKey()) ?? null;
  }
  get workflowRoutes(): { purpose: string; target: string }[] {
    return Object.entries(this.workflowTeam?.routing || {}).map(([purpose, target]) => ({ purpose, target }));
  }
  /** The team's gates in the order they block, as the terminal team summary lists them. */
  get workflowGates(): { label: string; name: string; approved: boolean }[] {
    const gates = this.workflowTeam?.gates;
    if (!gates) return [];
    return [
      { label: 'Implementation begins after', name: gates.implementationRequires },
      { label: 'Workflow completes after', name: gates.completionRequires }
    ].filter((gate): gate is { label: string; name: string } => !!gate.name)
      .map(gate => ({ ...gate, approved: gates.approved.includes(gate.name) }));
  }
  get workflowGatesAwaiting(): number { return this.workflowGates.filter(gate => !gate.approved).length; }
  trackWorkflowRoute(_index: number, route: { purpose: string }): string { return route.purpose; }
  trackWorkflowGate(_index: number, gate: { label: string }): string { return gate.label; }
  workflowApprovalPending = false;
  workflowApprovalMessage = '';

  /**
   * Approves a gate of the displayed session's workflow team, as /workflow approve does in the
   * terminal: the live run takes it at once, and between runs it is recorded for the next run.
   */
  async approveWorkflowGate(gate?: string): Promise<void> {
    if (this.leaseBlocked) {
      this.workflowApprovalMessage = 'Another window controls this chat. Click Transfer control to approve gates here.';
      return;
    }
    const sessionId = this.harnessSessionKey();
    if (!sessionId || this.workflowApprovalPending) return;
    this.workflowApprovalPending = true;
    this.workflowApprovalMessage = 'Approving gate…';
    let message: string;
    try {
      message = (await this.agentChatService.approveWorkflowGate(sessionId, gate, this.agentWorkingDirectory())).message;
    } catch (error) {
      message = error instanceof Error ? error.message : 'Gate approval failed';
    }
    this.workflowApprovalPending = false;
    // An answer for a session this view no longer shows is not this session's status.
    this.workflowApprovalMessage = this.harnessSessionKey() === sessionId ? message : '';
    if (!this.harnessViewDestroyed) this.cdr.detectChanges();
  }

  handleSubagentKey(event: KeyboardEvent, id: string, composer: boolean): void {
    if (event.isComposing || event.repeat || event.ctrlKey || event.metaKey || event.altKey || event.shiftKey) return;
    const child = this.harnessActivity?.subagents?.find(entry => entry.id === id);
    if (!this.liveControlsReady || !child) return;
    if (composer && event.key === 'Enter' && child.canSend && this.subagentInputs[id]?.trim()) {
      event.preventDefault();
      event.stopPropagation();
      void this.sendHarnessControl('subagent_input', id, this.subagentInputs[id]);
    } else if (!composer && event.key === 'Delete' && child.canCancel) {
      event.preventDefault();
      event.stopPropagation();
      void this.sendHarnessControl('subagent_cancel', id);
    }
  }

  async sendHarnessControl(action: HarnessControlAction, targetId?: string, text?: string): Promise<void> {
    if (this.leaseBlocked) {
      this.harnessControlMessage = 'Another window controls this chat. Click Transfer control to run actions here.';
      return;
    }
    if (this.managedEmbedding && (action === 'command' || action === 'input')) {
      this.harnessControlMessage = action === 'input'
        ? 'Wait for the current response to finish or stop it before sending another message.'
        : 'Commands are managed by the host application.';
      return;
    }
    const revision = this.lifecycleRevision;
    if (!this.liveControlsReady || this.harnessControlPending) return;
    this.harnessControlPending = true;
    this.harnessControlMessage = 'Sending control…';
    try {
      const reply = await this.agentChatService.sendHarnessControl(action, targetId, text);
      if (!this.streamIsCurrent(revision)) return;
      this.harnessControlMessage = reply.message;
      if (action === 'process_output' && targetId && reply.output !== undefined) this.processLogs[targetId] = reply.output;
      if (action === 'command' && text !== undefined) this.applyCommandReply(text, reply);
      if (action === 'input' && reply.ok && this.userInput === text) this.userInput = '';
      if (action === 'subagent_input' && reply.ok && targetId && this.subagentInputs[targetId] === text)
        this.subagentInputs[targetId] = '';
    } catch (error) {
      if (!this.streamIsCurrent(revision)) return;
      if (error instanceof HarnessRunClosedError && text !== undefined && (action === 'input' || action === 'command')) {
        // The run finished before it took the message: send it as the next run, as if typed after it.
        this.queueUntilRunEnds(text);
      } else {
        this.harnessControlMessage = error instanceof Error ? error.message : 'Control failed';
      }
    } finally {
      if (this.streamIsCurrent(revision)) this.harnessControlPending = false;
      if (!this.harnessViewDestroyed) this.cdr.detectChanges();
    }
  }

  /**
   * A /command typed during a live run, handled as the CLI REPL handles it: a command the live
   * harness answers prints its text, one that resolves to model input joins the turn queue, and
   * a built-in that changes session state waits here and sends when the run finishes.
   */
  private applyCommandReply(command: string, reply: HarnessControlReply): void {
    if (reply.deferred) {
      this.queuedMessages.push(command);
    } else if (!reply.queued) {
      this.liveCommandOutput = { command: command.trim(), text: reply.message, ok: reply.ok };
      this.harnessControlMessage = '';
      // The Usage panel mirrors this live reply so it does not keep spinning.
      if (command.trim().startsWith('/usage')) {
        this.vendorUsage = { command: '/usage', text: reply.message, ok: reply.ok };
        this.vendorUsageLoading = false;
      }
    }
    // A failed command stays in the composer so it can be corrected.
    if ((reply.ok || reply.deferred) && this.userInput === command) this.userInput = '';
  }

  @HostListener('document:keydown', ['$event'])
  handleHarnessHotkey(event: KeyboardEvent): void {
    if (this.viewActive === false) return;
    if (event.defaultPrevented || event.isComposing || event.repeat || event.altKey || event.metaKey) return;
    // Do not capture keystrokes inside dialogs or steal Ctrl+C text selection/copy.
    if ((event.target as HTMLElement | null)?.closest?.('[role="dialog"], .cdk-overlay-pane')) return;
    if (event.ctrlKey && !event.shiftKey && event.key.toLowerCase() === 'b' && this.liveControlsReady) {
      event.preventDefault();
      if (this.harnessActivity?.backgroundable) void this.sendHarnessControl('background');
      else this.harnessControlMessage = 'No blocking subagent invocation to background';
    } else if (event.key === 'Escape' && !event.ctrlKey && !event.shiftKey && this.isStreaming) {
      event.preventDefault();
      this.cancelStreaming();
    }
  }

  /** Send the displayed (most recent) queued message now. */
  sendLatestQueuedNow(): void {
    if (this.isStreaming || this.isLoading || !this.latestQueued) return;
    if (this.latestQueued.source === 'cli') {
      this.harnessControlMessage = 'That message is already queued in the running CLI chat; it sends automatically when the current turn finishes.';
      return;
    }
    if (this.latestQueued.source === 'harness') {
      // Harness-queued messages were already accepted by the live run's input
      // queue; there is nothing to re-send from the browser.
      this.harnessControlMessage = 'That message is already in the harness queue; the live run consumes it at the next turn boundary.';
      return;
    }
    this.sendQueuedNow(this.queuedMessages.length - 1);
  }

  /** Drop the displayed (most recent) queued message. */
  removeLatestQueued(): void {
    const latest = this.latestQueued;
    if (!latest) return;
    if (latest.source === 'harness' || latest.source === 'cli') {
      // Removing a harness/CLI-accepted message would desync the CLI queue file;
      // route through the dialog's queue editor which resolves via the CLI.
      this.openCommandConfig();
      return;
    }
    this.removeQueued(this.queuedMessages.length - 1);
  }

  /** Send one locally queued message now (button on the queued chip). */
  sendQueuedNow(index: number): void {
    if (this.isStreaming || this.isLoading || index < 0 || index >= this.queuedMessages.length) return;
    const content = this.queuedMessages.splice(index, 1)[0];
    this.userInput = content;
    this.sendMessage();
  }

  /** Drop a locally queued message. */
  removeQueued(index: number): void {
    if (index < 0 || index >= this.queuedMessages.length) return;
    this.queuedMessages.splice(index, 1);
    this.cdr.detectChanges();
  }

  /** Parks a message until the current run ends; a run that already ended sends it now. */
  private queueUntilRunEnds(text: string): void {
    if (this.managedEmbedding) return;
    const waiting = this.isStreaming || this.isLoading;
    this.queuedMessages.push(text);
    if (this.userInput === text) this.userInput = '';
    this.harnessControlMessage = waiting ? 'Message queued; it sends when the current run finishes.' : '';
    if (!this.harnessViewDestroyed) this.cdr.detectChanges();
    if (!waiting) this.flushQueuedMessages();
  }

  /** Send locally queued follow-ups in order after a run completes. */
  private flushQueuedMessages(): void {
    if (this.managedEmbedding || this.queuedMessages.length === 0 || this.isStreaming || this.isLoading) return;
    const next = this.queuedMessages.shift()!;
    this.userInput = next;
    this.cdr.detectChanges();
    this.sendMessage();
    // Remaining queue entries flush on each subsequent completion.
  }

  sendMessage(): void {
    if (this.managedEmbedding) {
      if (this.currentSession?.id !== this.hostContext!.chat.id) return;
      if (this.isStreaming) {
        this.harnessControlMessage = 'Wait for the current response to finish or stop it before sending another message.';
        return;
      }
      this.pinHostAgent();
      // Managed products do not expose the general CLI command surface. The server remains authoritative.
      if (this.userInput.trimStart().startsWith('/')) {
        this.harnessControlMessage = 'Commands are managed by the host application.';
        return;
      }
    }
    if (!this.userInput.trim() || this.isLoading || this.isCompacting || this.writeBlocked
        || this.workspaceTranscriptLoading || this.workspaceTranscriptFailed || this.discoveringRun) return;
    if (this.isStreaming) {
      if (this.liveControlsReady) {
        // Live run: a /command goes to the harness as typed in the CLI; other text joins the
        // CLI's input queue for the next turn boundary.
        const text = this.userInput;
        void this.sendHarnessControl(text.trimStart().startsWith('/') ? 'command' : 'input', undefined, text);
      } else {
        // No live controls (queued, reconnecting or finishing run): park the message
        // locally and send it when the stream completes. Typing stays possible.
        this.queueUntilRunEnds(this.userInput);
      }
      return;
    }

    if (this.reconnectBookmark) {
      this.harnessControlMessage = 'Reconnect or stop the saved run before starting another.';
      return;
    }

    if (this.inputExceedsContextWindow) {
      const budget = this.contextBudget!;
      const modelLabel = budget.model || this.selectedAgent?.name || 'the selected model';
      const draftTokens = this.draftEstimatedTokens;
      this.inputValidationError = `Message is too long (~${this.formatTokenCount(draftTokens)} tokens) for ${modelLabel}'s input limit (~${this.formatTokenCount(budget.inputBudgetTokens)} tokens, ${this.formatTokenCount(budget.contextWindow)} context window). Shorten your message, reduce attachments, or select a model with a larger context window.`;
      this.cdr.markForCheck();
      return;
    }
    this.inputValidationError = null;
    this.harnessCompactedTokens = null;

    const content = this.userInput;
    this.userInput = '';

    // Capture and clear pending attachments
    const attachments = this.pendingAttachments.length > 0 ? [...this.pendingAttachments] : undefined;
    this.pendingAttachments = [];

    // Create session if needed
    if (!this.currentSession) {
      this.newChat();
    }

    // Add user message
    const userMessage: UnifiedMessage = {
      id: this.generateId(),
      role: 'user',
      content: content,
      timestamp: new Date(),
      attachments: attachments
    };

    this.messages.push(userMessage);
    this.updateCurrentSession();
    this.shouldScrollToBottom = true;
    this.scrollForcePin = true;
    this.cdr.detectChanges();
    this.stickyScroll?.pinToBottom();

    // Send directly to in-browser WebGPU + WASM engine when browser-webgpu mode is active
    if (this.browserWebGpuModelId && !content.trimStart().startsWith('/')) {
      void this.sendBrowserWebGpuMessage(content);
      return;
    }

    // Send to agent (with optional RAG augmentation)
    this.sendAgentMessage(content, attachments);
  }

  private async sendAgentMessage(
    content: string,
    attachments?: MessageAttachment[],
    reconnect = false,
    continueTargetIndex?: number
  ): Promise<void> {
    if (!this.selectedAgent || this.transcriptReadOnly || this.lifecycleBusy || this.workspaceTranscriptFailed) return;
    const isContinuationMerge = continueTargetIndex !== undefined
      && continueTargetIndex >= 0 && continueTargetIndex < this.messages.length;
    const continueBaseContent = isContinuationMerge ? (this.messages[continueTargetIndex!].content || '') : '';
    const continueBaseMetrics = isContinuationMerge ? this.messages[continueTargetIndex!].tokenMetrics : undefined;
    const saved = reconnect ? this.reconnectBookmark : null;
    if (!reconnect && this.reconnectBookmark) {
      this.harnessControlMessage = 'Reconnect or stop the saved run before starting another.';
      return;
    }
    if (reconnect && !saved) return;
    const runStartIndex = reconnect
      ? (saved?.messageStartIndex ?? this.currentSession?.harnessRunStartIndex ?? this.messages.length)
      : Math.max(0, this.messages.length - 1);
    if (this.currentSession) this.currentSession.harnessRunStartIndex = runStartIndex;
    if (saved) this.agentSession = saved.seed;
    if (this.managedEmbedding) {
      this.pinHostAgent();
      if (!reconnect) this.hostRunId = undefined;
    }

    const revision = this.invalidateLifecycle();
    this.closeLiveTranscriptStream();
    this.updateRunStatus(null);
    this.isStreaming = true;

    // Create a session for agent chat if needed
    if (!this.agentSession) {
      this.agentSession = this.agentChatService.createSession(
        this.currentSession?.name || 'Chat',
        this.selectedAgent
      );
      // The visible last user message is the current turn; the service appends it
      // itself and excludes that pair when building history. Never duplicate it.
      this.agentSession.messages = this.messages.slice(0, -1)
        .filter(m => !m.commandOnly && (m.role === 'user' || m.role === 'assistant'))
        .map(m => ({ id: m.id, sessionId: this.agentSession!.id,
          role: m.role === 'user' ? 'USER' as const : 'ASSISTANT' as const,
          content: m.content, timestamp: new Date(m.timestamp).toISOString(), streaming: false }));
    }

    // Model-aware auto-compaction: shrink the wire history BEFORE this turn when it
    // approaches the input budget of what we're chatting with (staging window for
    // local models, catalog window for CLI/API models). Threshold-checked
    // synchronously so the send path only yields when a compaction round-trip is
    // actually needed.
    if (!reconnect && this.needsCompactionBeforeSend()) {
      await this.compactContext(false);
    }
    if (revision !== this.lifecycleRevision || !this.isStreaming || this.harnessViewDestroyed) return;

    const startTime = Date.now();

    // Detach change detection during streaming for performance (campaign-builder pattern)
    this.cdr.detach();
    this.isDetached = true;

    // Set up interval to update UI during streaming
    this.streamingUpdateInterval = setInterval(() => {
      if (this.isStreaming) {
        this.cdr.detectChanges();
        this.stickyScroll?.scrollIfPinned();
      }
    }, STREAMING_UPDATE_INTERVAL_MS);

    // Clean up any stale streaming subs from a previous run
    this.unsubscribeStreamingSubs();

    const liveMessagesSub = this.agentChatService.getLiveMessages?.().subscribe(messages => {
      if (revision !== this.lifecycleRevision || this.harnessViewDestroyed) return;
      if (this.managedEmbedding) this.emitHostToolCompletions(messages.flatMap(message => message.toolUses || []));
      if (isContinuationMerge) {
        const target = this.messages[continueTargetIndex!];
        const latestAssistant = [...messages].reverse().find(m => m.role === 'ASSISTANT');
        if (target && latestAssistant) {
          target.content = this.mergeContinuationText(continueBaseContent, latestAssistant.content || '');
          target.isStreaming = latestAssistant.streaming;
          this.updateCurrentSession();
          this.shouldScrollToBottom = true;
          this.cdr.detectChanges();
          this.stickyScroll?.scrollIfPinned();
        }
        return;
      }
      this.messages = this.messages.slice(0, runStartIndex).concat(messages.map(msg => ({
        ...msg, role: msg.role === 'USER' ? 'user' as const : msg.role === 'SYSTEM' ? 'system' as const : 'assistant' as const,
        timestamp: new Date(msg.timestamp), isStreaming: msg.streaming,
        kind: msg.role === 'SYSTEM' ? 'notice' as const : undefined
      })));
      this.updateCurrentSession();
      this.shouldScrollToBottom = true;
      this.cdr.detectChanges();
      this.stickyScroll?.scrollIfPinned();
    });

    // Subscribe to streaming content updates
    const contentSub = this.agentChatService.getStreamingContent().subscribe((content: string) => {
      if (!this.streamIsCurrent(revision)) return;
      this.observeHostRun();
      if (isContinuationMerge) {
        const target = this.messages[continueTargetIndex!];
        if (target && target.role === 'assistant' && target.isStreaming) {
          target.content = this.mergeContinuationText(continueBaseContent, content);
          this.shouldScrollToBottom = true;
        }
        return;
      }
      // Update the last assistant message
      const lastMsg = this.messages[this.messages.length - 1];
      if (lastMsg && lastMsg.role === 'assistant' && lastMsg.isStreaming) {
        lastMsg.content = content;
        this.shouldScrollToBottom = true;
      }
    });

    // Harness tool calls: the streaming answer's cards, updated as each call starts and completes.
    const toolCallsSub = this.agentChatService.getToolCalls?.().subscribe(calls => {
      if (!this.streamIsCurrent(revision)) return;
      this.emitHostToolCompletions(calls);
      this.announceProgressReports(calls);
      const lastMsg = this.messages[this.messages.length - 1];
      if (lastMsg && lastMsg.role === 'assistant' && lastMsg.isStreaming) {
        lastMsg.toolUses = calls;
        this.shouldScrollToBottom = true;
        this.cdr.detectChanges();
        this.stickyScroll?.scrollIfPinned();
      }
    });

    // Live reasoning traces emitted by MCP grounding/explain/verify tools in harness or server mode.
    const reasoningTrailsSub = this.agentChatService.getReasoningTrails?.().subscribe(trails => {
      if (!this.streamIsCurrent(revision)) return;
      const lastMsg = this.messages[this.messages.length - 1];
      if (lastMsg && lastMsg.role === 'assistant' && lastMsg.isStreaming) {
        lastMsg.reasoningTrails = trails;
        this.shouldScrollToBottom = true;
        this.cdr.detectChanges();
        this.stickyScroll?.scrollIfPinned();
      }
    });

    // Metadata only: title requests never appear as assistant messages or token stats.
    const titleSub = this.agentChatService.getSessionTitle?.().subscribe(event => {
      if (revision !== this.lifecycleRevision || this.harnessViewDestroyed) return;
      this.applyGeneratedSessionTitle(event);
    });

    // Live runtime status updates (e.g. local model loading from disk, staging, DSP compilation).
    const runStatusSub = this.agentChatService.getRunStatus?.().subscribe(status => {
      if (!this.streamIsCurrent(revision)) return;
      this.updateRunStatus(status);
      if (status) this.shouldScrollToBottom = true;
      this.cdr.detectChanges();
      this.stickyScroll?.scrollIfPinned();
    });

    // Persistent per-turn prompt injection & detected model capacity notice.
    const promptContextSub = this.agentChatService.getPromptContext?.().subscribe(ctx => {
      if (!this.streamIsCurrent(revision)) return;
      const lastMsg = this.messages[this.messages.length - 1];
      if (lastMsg && lastMsg.role === 'assistant') {
        lastMsg.promptContext = { ...ctx, expanded: ctx.severity === 'warning' };
        this.cdr.detectChanges();
        this.stickyScroll?.scrollIfPinned();
      }
    });

    // Subscribe to chat stats (token metrics & latency breakdown)
    const statsSub = this.agentChatService.getChatStats().subscribe((stats) => {
      if (!this.streamIsCurrent(revision)) return;
      const lastMsg = isContinuationMerge
        ? this.messages[continueTargetIndex!]
        : this.messages[this.messages.length - 1];
      if (lastMsg && lastMsg.role === 'assistant' && stats.tokenMetrics) {
        lastMsg.tokenMetrics = {
          ...(lastMsg.tokenMetrics || {}),
          ...stats.tokenMetrics
        };
      }
    });

    const completeSub = this.agentChatService.getStreamingComplete().subscribe((msg) => {
      if (!this.streamIsCurrent(revision)) return;
      this.emitHostToolCompletions(msg.toolUses || []);
      this.announceProgressReports(msg.toolUses || []);
      if (this.hostRunId) this.emitHostEvent({ type: 'run', runId: this.hostRunId,
        status: msg.stopped ? 'cancelled' : 'completed' });
      // Update last message with final content
      const lastMsg = isContinuationMerge
        ? this.messages[continueTargetIndex!]
        : this.messages[this.messages.length - 1];
      if (lastMsg && lastMsg.role === 'assistant') {
        lastMsg.content = isContinuationMerge
          ? this.mergeContinuationText(continueBaseContent, msg.content || '')
          : msg.content;
        lastMsg.hasMoreOutput = msg.hasMoreOutput === true;
        lastMsg.role = msg.role === 'SYSTEM' ? 'system' : 'assistant';
        lastMsg.commandOnly = msg.commandOnly;
        lastMsg.commandOutcome = msg.commandOutcome;
        if (msg.role === 'SYSTEM') {
          lastMsg.kind = 'notice';
          lastMsg.agent = undefined;
          lastMsg.tokenMetrics = undefined;
          lastMsg.tokenCount = undefined;
        }
        if (msg.commandOnly) {
          const input = this.messages[this.messages.length - 2];
          if (input?.role === 'user') {
            input.commandOnly = true;
            input.commandOutcome = msg.commandOutcome;
          }
        }
        // A persisted /model selection means the CLI now runs this browser
        // session on the given model — refresh the existing header label.
        if (msg.commandOutcome?.data?.state?.model) {
          this.applySessionModel(msg.commandOutcome.data.state.model);
        }
        // A command-only /usage turn feeds the Usage panel even while this view
        // was not the sender (e.g. typed in the composer).
        this.trackUsageOutcomes();
        // An armed /clear hand-off: the CLI resolved the command, the browser
        // starts the fresh conversation. The outcome turn is discarded with the
        // transcript, so there is nothing else to render.
        if (this.clearOutcomeArmed && msg.commandOutcome?.data?.menu === 'clear') {
          this.clearOutcomeArmed = false;
          this.isStreaming = false;
          this.cdr.detectChanges();
          this.dialog?.closeAll();
          this.newChat();
          return;
        }
        lastMsg.isStreaming = false;
        lastMsg.stopped = msg.stopped;
        lastMsg.latencyMs = msg.latencyMs || (Date.now() - startTime);
        lastMsg.sources = msg.sources;
        if (msg.reasoningTrails && msg.reasoningTrails.length > 0) {
          lastMsg.reasoningTrails = msg.reasoningTrails;
        }
        if (msg.toolUses?.length) {
          lastMsg.toolUses = msg.toolUses;
        }
        if (msg.role !== 'SYSTEM' && msg.tokenMetrics) {
          if (isContinuationMerge && continueBaseMetrics) {
            const combinedOut = (continueBaseMetrics.outputTokens || 0) + (msg.tokenMetrics.outputTokens || 0);
            const combinedGen = (continueBaseMetrics.totalGenerationMs || 0) + (msg.tokenMetrics.totalGenerationMs || 0);
            const combinedPrefill = this.sumOptionalMetrics(continueBaseMetrics.prefillMs, msg.tokenMetrics.prefillMs);
            const combinedDecode = this.sumOptionalMetrics(continueBaseMetrics.decodeMs, msg.tokenMetrics.decodeMs);
            const combinedThinking = this.sumOptionalMetrics(continueBaseMetrics.thinkingMs, msg.tokenMetrics.thinkingMs);
            lastMsg.tokenMetrics = {
              ...continueBaseMetrics,
              ...msg.tokenMetrics,
              inputTokens: msg.tokenMetrics.inputTokens || continueBaseMetrics.inputTokens,
              outputTokens: combinedOut,
              totalGenerationMs: combinedGen,
              ...(combinedPrefill !== undefined ? { prefillMs: combinedPrefill } : {}),
              ...(combinedDecode !== undefined ? { decodeMs: combinedDecode } : {}),
              ...(combinedThinking !== undefined ? { thinkingMs: combinedThinking } : {}),
              ...(combinedOut > 0 && combinedDecode && combinedDecode > 0
                ? { tokensPerSecond: combinedOut * 1000 / combinedDecode } : {})
            };
          } else {
            lastMsg.tokenMetrics = {
              ...(lastMsg.tokenMetrics || {}),
              ...msg.tokenMetrics
            };
          }
        }
        if (msg.ragMetrics) {
          lastMsg.ragMetrics = msg.ragMetrics;
        }
        if (msg.queryInfo) {
          lastMsg.queryInfo = msg.queryInfo;
        }
      }
      this.isStreaming = false;
      this.lastLocalTurnEndedAt = Date.now();

      // Clean up and reattach change detection
      this.cleanupStreaming();

      this.updateCurrentSession();
      this.unsubscribeStreamingSubs();
      if (!this.managedEmbedding && (this.isKompileLocalRoute(this.selectedRouteState?.vendor) || this.activeLocalServers.length > 0)) {
        this.refreshActiveLocalServers();
      }

      if (this.voicePlaybackEnabled && this.voicePlaybackSettings.autoPlay
        && lastMsg && lastMsg.role === 'assistant' && !msg.stopped && !msg.commandOnly
        && lastMsg.content && lastMsg.content.trim()) {
        this.toggleSpeakMessage(lastMsg.content, this.messages.length - 1);
      }

      // /config and /provider: the terminal's route picker is the Session configuration dialog.
      if (msg.commandOutcome?.data?.menu === 'session-config' && !msg.stopped) this.openCommandConfig();
      // /auth [provider] and /integrations ...: open the Provider Accounts & Sign-In dialog directly.
      if (msg.commandOutcome?.data?.menu === 'auth' && !msg.stopped) {
        this.openCliAuth(msg.commandOutcome.data.provider, msg.commandOutcome.data.tab as CliAuthDialogTab | undefined);
      }
      // /title <text> is a rename typed in the chat: it wins over generated titles, as a chat-list rename does.
      const renamed = msg.commandOutcome;
      if (renamed?.command === '/title' && renamed.status === 'COMPLETED' && renamed.data?.renamed
          && typeof renamed.data.title === 'string') this.applyTitleCommand(renamed.data.title);

      // An explicit Stop, including one replayed from another view, must not launch queued work.
      if (!msg.stopped) this.flushQueuedMessages();
    });

    const errorSub = this.agentChatService.getStreamingError().subscribe((errorMsg: string) => {
      if (!this.streamIsCurrent(revision)) return;
      if (this.hostRunId) this.emitHostEvent({ type: 'stream', runId: this.hostRunId, status: 'error' });
      const diagnostics = this.agentChatService.lastErrorDiagnostics || undefined;
      this.agentChatService.lastErrorDiagnostics = null;
      const displayError = diagnostics?.summary || errorMsg || 'Agent request failed';
      const lastMsg = this.messages[this.messages.length - 1];
      if (lastMsg && lastMsg.role === 'assistant'
          && (lastMsg.isStreaming || lastMsg.error || !lastMsg.content?.trim())) {
        lastMsg.error = true;
        lastMsg.errorDiagnostics = diagnostics ?? lastMsg.errorDiagnostics;
        const existing = lastMsg.content ? this.closeUnclosedThinking(lastMsg.content) : '';
        lastMsg.content = (existing ? existing + '\n\n' : '') + displayError;
        lastMsg.isStreaming = false;
      } else {
        this.messages.push({ id: this.generateId(), role: 'system', kind: 'notice',
          content: displayError, timestamp: new Date(), error: true, errorDiagnostics: diagnostics });
      }
      this.isStreaming = false;
      this.lastLocalTurnEndedAt = Date.now();
      this.updateCurrentSession();

      // Clean up and reattach change detection
      this.cleanupStreaming();

      this.unsubscribeStreamingSubs();
      // Failure/transport loss alone is not idle. Ask the server instead of unlocking domain reads speculatively.
      if (this.managedEmbedding && !this.reconnectBookmark
          && typeof this.agentChatService.discoverRun === 'function') void this.discoverCurrentRun();
    });

    const queuedToLiveSessionSub = this.agentChatService.getQueuedToLiveSession?.().subscribe(event => {
      if (!this.streamIsCurrent(revision)) return;
      if (!reconnect && !isContinuationMerge) {
        this.messages = this.messages.slice(0, runStartIndex);
      }
      this.isStreaming = false;
      this.cleanupStreaming();
      this.unsubscribeStreamingSubs();
      if (event.target === 'cli_session') {
        this.liveCliAcceptingInput = true;
        if (event.text && !this.liveCliQueuedMessages.includes(event.text)) {
          this.liveCliQueuedMessages = [...this.liveCliQueuedMessages, event.text];
        }
        this.harnessControlMessage = event.message || 'Message queued in the running CLI chat.';
        this.updateCurrentSession();
        this.cdr.detectChanges();
        const dir = this.agentWorkingDirectory();
        if (this.sessionChat && dir && this.viewActive !== false && typeof EventSource !== 'undefined') {
          this.attachLiveTranscriptStream(this.sessionChat.id, dir, this.lifecycleRevision);
        } else if (this.sessionChat) {
          this.scheduleTranscriptPoll(this.sessionChat.id, 300);
        }
      } else {
        if (event.text) {
          this.agentChatService.liveInputHistory.push(event.text);
        }
        this.harnessControlMessage = event.message || 'Message queued in the active chat run.';
        this.updateCurrentSession();
        this.cdr.detectChanges();
        if (typeof this.agentChatService.discoverRun === 'function') {
          void this.discoverCurrentRun();
        }
      }
    });

    // Store subs so cancelStreaming() can clean them up
    this.activeStreamingSubs = [contentSub, completeSub, errorSub, statsSub];
    if (queuedToLiveSessionSub) this.activeStreamingSubs.push(queuedToLiveSessionSub);
    if (titleSub) this.activeStreamingSubs.push(titleSub);
    if (liveMessagesSub) this.activeStreamingSubs.push(liveMessagesSub);
    if (toolCallsSub) this.activeStreamingSubs.push(toolCallsSub);
    if (reasoningTrailsSub) this.activeStreamingSubs.push(reasoningTrailsSub);
    if (runStatusSub) this.activeStreamingSubs.push(runStatusSub);
    if (promptContextSub) this.activeStreamingSubs.push(promptContextSub);

    if (isContinuationMerge) {
      const target = this.messages[continueTargetIndex!];
      if (target) {
        target.isStreaming = true;
        target.hasMoreOutput = false;
      }
    } else {
      // Add placeholder assistant message
      const assistantMessage: UnifiedMessage = {
        id: this.generateId(),
        role: 'assistant',
        content: '',
        timestamp: new Date(),
        isStreaming: true,
        agent: this.selectedAgent
      };
      if (!reconnect) this.messages.push(assistantMessage);
    }
    this.updateCurrentSession();

    // Send the message using LocalAgentChatService
    try {
      if (reconnect && this.currentSession) {
        await this.agentChatService.resumeRun(this.currentSession.id);
        this.agentSession = null; // rebuild wire history from the replayed visible turns next time
      } else {
        const pending = this.agentChatService.sendMessage(
          this.agentSession,
          content,
          this.selectedAgent,
          this.managedEmbedding ? {
            managedProduct: true,
            sessionId: this.hostContext!.chat.id,
            workingDirectory: this.hostContext!.workingDirectory,
            includeHistory: false,
            messageStartIndex: runStartIndex,
            attachments
          } : {
            sessionId: this.currentSession?.id || this.agentSession.id,
            skipPermissions: this.skipPermissions,
            workingDirectory: this.agentWorkingDirectory(),
            // Canonical workspace sessions resume in the CLI; never inject a browser history copy.
            includeHistory: this.sessionChat?.id === this.currentSession?.id ? false : undefined,
            enableMemory: true,
            systemPromptOverride: this.systemPrompt.trim() || undefined,
            enableRag: this.ragEnabled,
            ragMaxResults: this.ragMaxResults,
            ragSimilarityThreshold: this.ragThreshold,
            enableGraphRag: this.graphRagEnabled,
            graphRagMaxResults: this.graphRagMaxResults,
            graphRagSearchType: this.graphRagSearchType,
            graphRagConversationId: this.currentSession?.conversationId || this.currentSession?.id,
            ...(this.oneOffFactSheetId !== undefined ? { factSheetId: this.oneOffFactSheetId } : {}),
            folderId: this.selectedFolder?.folderId,
            timeoutSeconds: this.timeoutSeconds,
            messageStartIndex: runStartIndex,
            attachments: attachments
          }
        );
        // The service publishes the request's canonical run identity synchronously, before awaiting SSE.
        this.observeHostRun();
        await pending;
      }
    } catch (error: unknown) {
      if (revision !== this.lifecycleRevision || this.harnessViewDestroyed) return;
      const diagnostics = this.agentChatService.lastErrorDiagnostics || undefined;
      this.agentChatService.lastErrorDiagnostics = null;
      const displayError = diagnostics?.summary || (error instanceof Error ? error.message : 'Agent request failed');
      // liveMessagesSub clones messages on turn_started, so mutate the live tail rather than the initial placeholder.
      const lastMsg = this.messages[this.messages.length - 1];
      if (lastMsg && lastMsg.role === 'assistant'
          && (lastMsg.isStreaming || lastMsg.error || !lastMsg.content?.trim())) {
        lastMsg.error = true;
        lastMsg.errorDiagnostics = diagnostics ?? lastMsg.errorDiagnostics;
        const existing = lastMsg.content ? this.closeUnclosedThinking(lastMsg.content) : '';
        lastMsg.content = (existing ? existing + '\n\n' : '') + displayError;
        lastMsg.isStreaming = false;
      } else {
        this.messages.push({
          id: this.generateId(),
          role: 'system',
          kind: 'notice',
          content: displayError,
          timestamp: new Date(),
          error: true,
          errorDiagnostics: diagnostics
        });
      }
      this.isStreaming = false;
      this.lastLocalTurnEndedAt = Date.now();
      this.updateCurrentSession();

      // Clean up and reattach change detection
      this.cleanupStreaming();
      this.unsubscribeStreamingSubs();
      if (!this.managedEmbedding && (this.isKompileLocalRoute(this.selectedRouteState?.vendor) || this.activeLocalServers.length > 0)) {
        this.refreshActiveLocalServers();
      }
    }
  }

  /**
   * Clean up streaming state and reattach change detection.
   * Called when streaming completes, errors, or is cancelled.
   */
  private unsubscribeStreamingSubs(): void {
    for (const sub of this.activeStreamingSubs) {
      sub.unsubscribe();
    }
    this.activeStreamingSubs = [];
  }

  private cleanupStreaming(): void {
    this.updateRunStatus(null);

    // Clear streaming interval
    if (this.streamingUpdateInterval) {
      clearInterval(this.streamingUpdateInterval);
      this.streamingUpdateInterval = null;
    }

    // Reattach change detection
    if (this.isDetached) {
      this.cdr.reattach();
      this.isDetached = false;
    }

    // Force final update
    this.cdr.detectChanges();
    this.stickyScroll?.scrollIfPinned();

    // Ensure workspace transcript polling resumes after a local web turn finishes.
    if (!this.managedEmbedding && !this.harnessViewDestroyed && this.sessionChat
        && !this.transcriptPollTimer && !this.liveTranscriptSource) {
      this.scheduleTranscriptPoll(this.sessionChat.id, 3_000);
    }
  }

  private handleError(errorMessage: string): void {
    const errorMsg: UnifiedMessage = {
      id: this.generateId(),
      role: 'assistant',
      content: errorMessage,
      timestamp: new Date(),
      error: true
    };
    this.messages.push(errorMsg);
    this.updateCurrentSession();
    this.shouldScrollToBottom = true;
  }

  /**
   * Toggle the inline error diagnostics & log viewer panel on a failed message.
   * Shows attached log tails immediately and discovers recent subprocess/runtime logs
   * from `/api/agents/chat/processes/logs` when none were attached.
   */
  toggleErrorDiagnostics(message: UnifiedMessage): void {
    message.diagnosticsExpanded = !message.diagnosticsExpanded;
    if (!message.diagnosticsExpanded) {
      this.cdr.markForCheck();
      return;
    }
    const existingLogs = message.errorDiagnostics?.logs || [];
    if (existingLogs.length > 0) {
      const idx = message.activeErrorLogIndex ?? 0;
      this.selectErrorLog(message, idx, false);
    } else {
      this.discoverRelevantLogsForError(message);
    }
    this.cdr.markForCheck();
  }

  selectErrorLog(message: UnifiedMessage, index: number, forceFetch = true): void {
    const logs = message.errorDiagnostics?.logs || [];
    if (index < 0 || index >= logs.length) return;
    message.activeErrorLogIndex = index;
    const entry = logs[index];
    message.liveErrorLogPath = entry.path || '';
    message.liveErrorLogError = '';
    if (!forceFetch && entry.tail) {
      message.liveErrorLogOutput = entry.tail;
      message.liveErrorLogMeta = 'Captured tail at failure';
      message.liveErrorLogLoading = false;
      this.cdr.markForCheck();
      return;
    }
    if (entry.logId && typeof this.agentChatService.readProcessLog === 'function') {
      const tail = message.liveErrorLogTail || 200;
      this.fetchErrorLogTail(message, entry, tail);
    } else if (entry.tail) {
      message.liveErrorLogOutput = entry.tail;
      message.liveErrorLogMeta = 'Captured tail at failure';
    } else {
      message.liveErrorLogOutput = '';
      message.liveErrorLogError = 'No managed log ID available for this file.';
    }
    this.cdr.markForCheck();
  }

  refreshErrorLog(message: UnifiedMessage, tailLines = 200): void {
    const logs = message.errorDiagnostics?.logs || [];
    const idx = message.activeErrorLogIndex ?? 0;
    const entry = logs[idx];
    message.liveErrorLogTail = tailLines;
    if (!entry) {
      this.discoverRelevantLogsForError(message);
      return;
    }
    if (entry.logId && typeof this.agentChatService.readProcessLog === 'function') {
      this.fetchErrorLogTail(message, entry, tailLines);
    }
  }

  /**
   * Direct clickable plain-text URL for the currently selected (or primary) error log.
   * Opens straight in a browser tab or triggers a download via `/api/agents/chat/processes/logs/raw`.
   */
  getDirectLogUrl(message: UnifiedMessage, download = false): string | null {
    const logs = message.errorDiagnostics?.logs || [];
    if (logs.length === 0) {
      return null;
    }
    const idx = message.activeErrorLogIndex ?? 0;
    const entry = logs[idx]?.logId ? logs[idx] : logs.find(item => Boolean(item.logId));
    if (!entry?.logId) {
      return null;
    }
    const workDir = message.errorDiagnostics?.workingDirectory || this.agentWorkingDirectory();
    if (typeof this.agentChatService.buildRawLogUrl === 'function') {
      return this.agentChatService.buildRawLogUrl(entry.logId, {
        tail: download ? undefined : 2000,
        download,
        workingDirectory: workDir
      });
    }
    const params = new URLSearchParams({ logId: entry.logId });
    if (download) {
      params.set('download', 'true');
    } else {
      params.set('tail', '2000');
    }
    if (workDir) params.set('workingDirectory', workDir);
    return `${this.agentChatService.backendUrl}/agents/chat/processes/logs/raw?${params.toString()}`;
  }

  private fetchErrorLogTail(message: UnifiedMessage, entry: ErrorLogReference, tailLines: number): void {
    if (!entry.logId) return;
    message.liveErrorLogLoading = true;
    message.liveErrorLogError = '';
    this.cdr.markForCheck();
    const workDir = message.errorDiagnostics?.workingDirectory || this.agentWorkingDirectory();
    this.agentChatService.readProcessLog(entry.logId, tailLines, undefined, workDir).subscribe({
      next: res => {
        message.liveErrorLogLoading = false;
        const body = res?.output ?? res?.text ?? res?.content ?? '';
        message.liveErrorLogOutput = body || entry.tail || '(log file is empty)';
        if (res?.path) {
          message.liveErrorLogPath = res.path;
        }
        if (res?.totalLines !== undefined) {
          const start = res.startLine ?? 1;
          const end = res.endLine ?? res.totalLines;
          message.liveErrorLogMeta = `Lines ${start}–${end} of ${res.totalLines}`;
        } else {
          message.liveErrorLogMeta = `Last ${tailLines} lines`;
        }
        this.cdr.markForCheck();
      },
      error: err => {
        message.liveErrorLogLoading = false;
        message.liveErrorLogError = err?.error?.error || err?.message || 'Could not load log tail from web harness.';
        if (!message.liveErrorLogOutput && entry.tail) {
          message.liveErrorLogOutput = entry.tail;
        }
        this.cdr.markForCheck();
      }
    });
  }

  discoverRelevantLogsForError(message: UnifiedMessage): void {
    if (typeof this.agentChatService.listProcessLogs !== 'function') {
      message.liveErrorLogError = 'Log browser endpoint is unavailable.';
      this.cdr.markForCheck();
      return;
    }
    message.liveErrorLogLoading = true;
    message.liveErrorLogError = '';
    this.cdr.markForCheck();
    const workDir = message.errorDiagnostics?.workingDirectory || this.agentWorkingDirectory();
    this.agentChatService.listProcessLogs('all', undefined, workDir, 20).subscribe({
      next: res => {
        message.liveErrorLogLoading = false;
        const items = (res?.logs || []).filter(item =>
          item.scope === 'subprocess' || item.scope === 'runtime' || item.logId?.startsWith('subprocess:') || item.logId?.startsWith('runtime:'));
        const logPriority = (item: { fileName?: string; logId?: string }): number => {
          const name = (item.fileName || item.logId || '').toLowerCase();
          if (name.includes('peer-listener')) return 0;
          if (name.includes('kompile-chat-web') && name.endsWith('.err.log')) return 4;
          if (name.includes('acp-server') || name.includes('mcp-stderr') || name.endsWith('.err.log')) return 3;
          if (name.includes('model-serving') || name.includes('kompile-chat-web')) return 2;
          return 1;
        };
        const prioritized = [...items].sort((a, b) => {
          const aPri = logPriority(a);
          const bPri = logPriority(b);
          if (aPri !== bPri) return bPri - aPri;
          return (b.modifiedAt || '').localeCompare(a.modifiedAt || '');
        }).slice(0, 6);
        if (prioritized.length === 0) {
          message.liveErrorLogError = 'No subprocess or runtime logs found under ~/.kompile/logs.';
          this.cdr.markForCheck();
          return;
        }
        const refs: ErrorLogReference[] = prioritized.map(item => ({
          label: item.fileName || item.logId,
          logId: item.logId,
          path: item.path,
          scope: item.scope
        }));
        message.errorDiagnostics = {
          ...(message.errorDiagnostics || { message: message.content }),
          logs: refs
        };
        this.selectErrorLog(message, 0, true);
      },
      error: err => {
        message.liveErrorLogLoading = false;
        message.liveErrorLogError = err?.error?.error || err?.message || 'Could not list harness logs.';
        this.cdr.markForCheck();
      }
    });
  }

  copyErrorDiagnostics(message: UnifiedMessage): void {
    const diag = message.errorDiagnostics;
    const lines: string[] = [];
    lines.push('### Kompile Web Harness Error Diagnostics');
    lines.push(`- Error: ${diag?.summary || message.content}`);
    if (diag?.detail && diag.detail !== diag.summary) lines.push(`- Detail: ${diag.detail}`);
    if (diag?.failureKind) lines.push(`- Failure kind: ${diag.failureKind}${diag.statusCode ? ` (HTTP ${diag.statusCode})` : ''}`);
    if (diag?.provider) lines.push(`- Provider: ${diag.provider}`);
    if (diag?.model) lines.push(`- Model: ${diag.model}`);
    if (diag?.baseUrl) lines.push(`- Endpoint: ${diag.baseUrl}`);
    if (diag?.sessionId) lines.push(`- Session: ${diag.sessionId}`);
    if (diag?.runId) lines.push(`- Run ID: ${diag.runId}`);
    if (diag?.runtime) {
      const rt = diag.runtime;
      const parts: string[] = [];
      if (rt.pid) parts.push(`pid=${rt.pid}`);
      if (rt.mode) parts.push(`mode=${rt.mode}`);
      if (rt.maxPrefillLength) parts.push(`maxPrefill=${rt.maxPrefillLength}`);
      if (rt.maxKvCacheLength) parts.push(`maxKvCache=${rt.maxKvCacheLength}`);
      if (rt.prefillChunkSize !== undefined) parts.push(`prefillChunk=${rt.prefillChunkSize}`);
      if (parts.length > 0) lines.push(`- Runtime: ${parts.join(', ')}`);
      if (rt.modelPath) lines.push(`- Model path: ${rt.modelPath}`);
    }
    const logs = diag?.logs || [];
    if (logs.length > 0) {
      lines.push('- Logs:');
      for (const l of logs) {
        lines.push(`  - ${l.label}: ${l.path || l.logId || ''}`);
      }
    }
    const activeLog = logs[message.activeErrorLogIndex ?? 0];
    const logBody = message.liveErrorLogOutput || activeLog?.tail;
    if (logBody) {
      lines.push('');
      lines.push(`#### Log tail (${activeLog?.label || 'active log'})`);
      lines.push('```text');
      lines.push(logBody);
      lines.push('```');
    }
    navigator.clipboard?.writeText(lines.join('\n')).then(
      () => this.snackBar.open('Error diagnostics copied', 'Dismiss', { duration: INFO_SNACKBAR_DURATION_MS }),
      () => this.snackBar.open('Could not copy diagnostics', 'Dismiss', { duration: INFO_SNACKBAR_DURATION_MS })
    );
  }

  copyLogPath(path: string): void {
    if (!path) return;
    navigator.clipboard?.writeText(path).then(
      () => this.snackBar.open('Log path copied', 'Dismiss', { duration: INFO_SNACKBAR_DURATION_MS }),
      () => this.snackBar.open('Could not copy log path', 'Dismiss', { duration: INFO_SNACKBAR_DURATION_MS })
    );
  }

  formatErrorRuntimeSummary(diag?: ChatErrorDiagnostics): string {
    const rt = diag?.runtime;
    if (!rt) return '';
    const parts: string[] = [];
    if (rt.maxPrefillLength) parts.push(`prefill ${rt.maxPrefillLength}`);
    if (rt.maxKvCacheLength) parts.push(`kv ${rt.maxKvCacheLength}`);
    if (rt.prefillChunkSize !== undefined) {
      parts.push(rt.prefillChunkSize === 0 ? 'chunk full' : `chunk ${rt.prefillChunkSize}`);
    }
    if (rt.pid) parts.push(`pid ${rt.pid}`);
    return parts.join(' · ');
  }

  /**
   * Retry an errored assistant message by re-sending the preceding user message.
   * Removes all messages from the errored message onwards, then re-sends.
   */
  retryMessage(messageIndex: number): void {
    if (this.lifecycleBusy || this.transcriptReadOnly) return;
    // A network error can leave work running. Retry must reattach, not trim history and resubmit it.
    if (this.reconnectBookmark) { this.reconnectCurrentRun(); return; }

    // Find the preceding user message
    let userIdx = messageIndex - 1;
    while (userIdx >= 0 && this.messages[userIdx].role !== 'user') {
      userIdx--;
    }
    if (userIdx < 0) {
      this.snackBar.open('No user message to retry', 'Dismiss', { duration: INFO_SNACKBAR_DURATION_MS });
      return;
    }

    const userContent = this.messages[userIdx].content;
    // Remove the errored message (and anything after it, e.g. partial assistant)
    this.messages = this.messages.slice(0, messageIndex);
    this.updateCurrentSession();

    // Re-send
    this.sendAgentMessage(userContent);
  }

  /**
   * Sanitize a raw session title that may contain HTML tags, markdown syntax,
   * or CLI noise (e.g. "<permissions instructions> File…", "______").
   * Rules applied in order:
   *  1. Strip HTML tags.
   *  2. Remove markdown formatting characters (**, __, ~~, #, `, [](), ![]()).
   *  3. Collapse whitespace/underscore/dash-only runs.
   *  4. Preserve the full text and fallback to "Chat — {short date}" when result is empty.
   */
  sanitizeSessionTitle(raw: string): string {
    if (!raw) return this.fallbackSessionTitle();

    // 1. Strip HTML tags
    let title = raw.replace(/<[^>]*>/g, ' ');
    // 2. Remove markdown syntax characters
    title = title
      .replace(/!\[.*?\]\(.*?\)/g, '')   // image links
      .replace(/\[.*?\]\(.*?\)/g, '')    // links
      .replace(/```[\s\S]*?```/g, '')    // code fences
      .replace(/`[^`]*`/g, '')           // inline code
      .replace(/[*_~#>]+/g, ' ');        // bold/italic/heading/blockquote markers
    // 3. Collapse whitespace, underscore-only and dash-only runs
    title = title.replace(/[\s_-]+/g, ' ').trim();
    // Keep the full title; every title surface wraps instead of truncating it.
    // Fallback
    return title.length > 0 ? title : this.fallbackSessionTitle();
  }

  /** The current chat's full title; the heading renders it capped, with the full text on hover. */
  activeChatTitle(): string {
    return this.sessionChat?.name || this.currentSession?.name || 'New Chat';
  }

  /** Caps the heading so a long title cannot crowd out the conversation; the stored name is untouched. */
  activeChatTitleShown(): string {
    const title = this.activeChatTitle();
    return title.length > UnifiedChatComponent.TITLE_SHOWN_CHARS
      ? title.slice(0, UnifiedChatComponent.TITLE_SHOWN_CHARS).trimEnd() + '…'
      : title;
  }

  private static readonly TITLE_SHOWN_CHARS = 80;

  private fallbackSessionTitle(): string {
    const d = new Date();
    return `Chat — ${d.toLocaleDateString(undefined, { month: 'short', day: 'numeric' })}`;
  }

  private applyTitleCommand(title: string): void {
    const session = this.currentSession;
    if (this.managedEmbedding || !session || !title.trim()) return;
    session.name = title.trim();
    session.titleManuallySet = true;
    session.autoTitle = false;
    session.updatedAt = new Date().toISOString();
    if (this.agentSession) this.agentSession.name = session.name;
    this.saveSessions();
    this.cdr.markForCheck();
  }

  private applyGeneratedSessionTitle(event: { sessionId: string; title: string }): void {
    if (this.managedEmbedding) return;
    const session = this.currentSession;
    if (!session || event.sessionId !== session.id || session.titleManuallySet
        || (!session.autoTitle && session.name !== 'New Chat') || !event.title.trim()) return;
    session.name = event.title.trim();
    session.autoTitle = true;
    if (this.agentSession) this.agentSession.name = session.name;
    this.saveSessions();
    this.cdr.markForCheck();
  }

  private updateCurrentSession(): void {
    if (this.transcriptReadOnly) return;
    if (this.currentSession) {
      this.currentSession.messages = [...this.messages];
      this.currentSession.updatedAt = new Date().toISOString();

      // Auto-name session based on first user message
      if (!this.currentSession.titleManuallySet && this.currentSession.name === 'New Chat' && this.messages.length > 0) {
        const firstUserMsg = this.messages.find(m => m.role === 'user');
        if (firstUserMsg) {
          this.currentSession.name = this.sanitizeSessionTitle(firstUserMsg.content);
          this.currentSession.autoTitle = true;
        }
      }

      this.saveSessions();
    }
  }

  cancelStreaming(): void {
    if (this.leaseBlocked) {
      this.harnessControlMessage = 'Another window controls this chat. Click Transfer control to stop this run.';
      return;
    }
    this.invalidateLifecycle();
    this.harnessControlPending = false;
    console.log('[UnifiedChat] Cancel streaming requested');

    // Cancel via the service (this aborts fetch and kills backend process)
    this.agentChatService.cancelStreaming();
    this.browserWebGpuChat?.cancelGeneration();

    if (this.streamingSubscription) {
      this.streamingSubscription.unsubscribe();
      this.streamingSubscription = null;
    }

    // Unsubscribe the per-stream content/complete/error/stats subs
    this.unsubscribeStreamingSubs();

    this.isStreaming = false;
    this.isLoading = false;
    this.lastLocalTurnEndedAt = Date.now();

    // Mark the last message as stopped — do NOT mutate .content
    // (the template renders a small badge outside the markdown area instead)
    if (this.messages.length > 0) {
      const lastMsg = this.messages[this.messages.length - 1];
      if (lastMsg.isStreaming) {
        lastMsg.isStreaming = false;
        lastMsg.stopped = true;
        // Strip any trailing "[Stopped]" the service may have appended so the
        // content stays clean; the template renders the badge separately.
        // Close any still-open <thinking> tag so streamed reasoning remains intact.
        lastMsg.content = this.closeUnclosedThinking(
          lastMsg.content.replace(/\s*\[Stopped\]\s*$/, '').trimEnd()
        );
      }
    }

    // Update session with stopped message
    this.updateCurrentSession();

    // Clean up and reattach change detection
    this.cleanupStreaming();
  }

  clearConversation(): void {
    if (this.managedEmbedding) return;
    if (this.lifecycleBusy) return;
    const revision = this.invalidateLifecycle();

    const dialogData: ConfirmDialogData = {
      title: 'Start fresh',
      message: 'Start a new conversation? This conversation will be preserved in recent conversations.',
      confirmText: 'Start fresh',
      icon: 'add'
    };

    this.dialog.open(ConfirmDialogComponent, { data: dialogData })
      .afterClosed()
      .pipe(filter(confirmed => confirmed === true))
      .subscribe(() => {
        if (!this.lifecycleIsCurrent(revision)) return;
        this.newChat();
      });
  }

  // ═══════════════════════════════════════════════════════════════════════════════
  // SYSTEM PROMPTS
  // ═══════════════════════════════════════════════════════════════════════════════

  loadSystemPrompts(): void {
    this.systemPromptService.listPrompts().subscribe({
      next: (prompts) => {
        this.availableSystemPrompts = prompts;
        const active = prompts.find(p => p.isActive);
        if (active) {
          this.activeSystemPrompt = active;
          if (this.systemPromptMode === 'active') {
            this.systemPrompt = active.content;
          }
        }
        this.cdr.markForCheck();
      },
      error: () => {
        this.availableSystemPrompts = [];
      }
    });
  }

  onSystemPromptSelect(promptId: string): void {
    if (promptId === '__custom__') {
      this.systemPromptMode = 'custom';
      this.systemPrompt = '';
      this.activeSystemPrompt = null;
      this.showPromptContent = true;
      return;
    }
    if (promptId === '__none__') {
      this.systemPromptMode = 'active';
      this.systemPrompt = '';
      this.activeSystemPrompt = null;
      this.showPromptContent = false;
      return;
    }
    const selected = this.availableSystemPrompts.find(p => p.id === promptId);
    if (selected) {
      this.systemPromptMode = 'active';
      this.activeSystemPrompt = selected;
      this.systemPrompt = selected.content;
      this.showPromptContent = true;
    }
  }

  onActivateSystemPrompt(): void {
    if (!this.activeSystemPrompt) return;
    this.systemPromptService.activatePrompt(this.activeSystemPrompt.id).subscribe({
      next: (activated) => {
        this.availableSystemPrompts.forEach(p => {
          p.isActive = p.id === activated.id;
        });
        this.activeSystemPrompt = activated;
        this.cdr.markForCheck();
      },
      error: () => {}
    });
  }

  // ═══════════════════════════════════════════════════════════════════════════════
  // RAG SERVICE
  // ═══════════════════════════════════════════════════════════════════════════════

  private checkRagServiceStatus(): void {
    this.ragService.getStatus().subscribe({
      next: (status: RagServiceStatus) => {
        this.serviceAvailable = status.available;
        this.serviceName = status.service || '';
      },
      error: () => {
        this.serviceAvailable = false;
      }
    });
  }

  private buildRagOptions(): ConversationalRagOptions {
    // Use the service's buildOptions helper for consistent options construction
    return this.ragService.buildOptions(
      this.searchType,
      this.semanticK,
      this.keywordK,
      this.similarityThreshold,
      this.maxHistoryMessages,
      this.useToolCalling,
      this.enableQueryProcessing,
      this.systemPrompt.trim() || undefined,
      this.rerankerEnabled ? this.buildRerankerConfig() : undefined
    );
  }

  private buildRerankerConfig(): RerankerConfig {
    return {
      enabled: this.rerankerEnabled,
      type: this.rerankerType,
      fbDocs: this.rerankerFbDocs,
      fbTerms: this.rerankerFbTerms,
      topK: this.rerankerTopK,
      // RM3 parameters
      originalQueryWeight: this.rerankerOriginalQueryWeight,
      filterTerms: this.rerankerFilterTerms,
      outputQuery: this.rerankerOutputQuery,
      // BM25-PRF parameters
      k1: this.rerankerK1,
      b: this.rerankerB,
      newTermWeight: this.rerankerNewTermWeight,
      // Rocchio parameters
      alpha: this.rerankerAlpha,
      beta: this.rerankerBeta,
      gamma: this.rerankerGamma,
      useNegative: this.rerankerUseNegative,
      // Axiom parameters
      r: this.rerankerR,
      n: this.rerankerN,
      axiomBeta: this.rerankerAxiomBeta,
      deterministic: this.rerankerDeterministic,
      seed: this.rerankerSeed,
      // Cross-encoder parameters
      crossEncoderModel: this.rerankerCrossEncoderModel
    };
  }

  /**
   * Get the icon for a reranker type.
   */
  getRerankerIcon(type: RerankerType): string {
    const icons: { [key: string]: string } = {
      'none': 'block',
      'rm3': 'auto_fix_high',
      'bm25prf': 'trending_up',
      'rocchio': 'scatter_plot',
      'axiom': 'hub',
      'score_ties': 'swap_vert',
      'cross_encoder': 'psychology',
      'rrf': 'merge_type',
      'normalize': 'straighten',
      'mmr': 'diversity_3'
    };
    return icons[type] || 'sort';
  }

  /**
   * Get the description for the current reranker type.
   */
  getRerankerDescription(): string {
    const type = this.rerankerTypes.find(t => t.id === this.rerankerType);
    return type?.description || '';
  }

  /**
   * Check if the current reranker type needs common parameters.
   */
  needsCommonParams(): boolean {
    return ['rm3', 'bm25prf', 'rocchio', 'axiom'].includes(this.rerankerType);
  }

  /**
   * Check if the current reranker type is RM3.
   */
  isRm3(): boolean {
    return this.rerankerType === 'rm3';
  }

  /**
   * Check if the current reranker type is BM25-PRF.
   */
  isBm25Prf(): boolean {
    return this.rerankerType === 'bm25prf';
  }

  /**
   * Check if the current reranker type is Rocchio.
   */
  isRocchio(): boolean {
    return this.rerankerType === 'rocchio';
  }

  /**
   * Check if the current reranker type is Axiom.
   */
  isAxiom(): boolean {
    return this.rerankerType === 'axiom';
  }

  /**
   * Check if the current reranker type is Cross-Encoder.
   */
  isCrossEncoder(): boolean {
    return this.rerankerType === 'cross_encoder';
  }

  /**
   * Check if the current reranker type is RRF.
   */
  isRrf(): boolean {
    return this.rerankerType === 'rrf';
  }

  /**
   * Check if the current reranker type is Normalize.
   */
  isNormalize(): boolean {
    return this.rerankerType === 'normalize';
  }

  /**
   * Check if the current reranker type is MMR.
   */
  isMmr(): boolean {
    return this.rerankerType === 'mmr';
  }

  getTotalK(): number {
    if (this.searchType === 'hybrid') {
      return this.semanticK + this.keywordK;
    } else if (this.searchType === 'semantic') {
      return this.semanticK;
    } else {
      return this.keywordK;
    }
  }

  // ═══════════════════════════════════════════════════════════════════════════════
  // AGENT SERVICE
  // ═══════════════════════════════════════════════════════════════════════════════

  private loadAgents(): void {
    this.agentsLoading = true;
    this.agentsError = null;
    this.cdr.markForCheck();
    this.agentService.getChatHarnessAgents(false, this.agentWorkingDirectory(), this.sessionChat?.id).subscribe({
      next: (agents: AgentProvider[]) => {
        this.ngZone.run(() => {
          this.agents = agents;
          this.agentsLoading = false;

          // Preserve the session's harness persona, then fall back to the configured default.
          const sessionAgent = this.currentSession?.agentName;
          this.selectedAgent = (sessionAgent
            ? agents.find((a: AgentProvider) => a.name === sessionAgent && a.available)
            : undefined)
            || agents.find((a: AgentProvider) => a.isDefault && a.available)
            || agents.find((a: AgentProvider) => a.available)
            || null;
          if (this.selectedAgent) {
            this.loadAgentCapabilities(this.selectedAgent);
          }
          this.refreshContextBudget();
          // Deep link from the Connections page: open the CLI Session
          // Configuration dialog once a persona is selected.
          if (this.selectedAgent && window.location.search.includes('openCliConfig=1')) {
            window.history.replaceState(null, '', window.location.pathname);
            this.openCommandConfig();
          }
          this.cdr.detectChanges();
        });
      },
      error: (err: Error) => {
        this.ngZone.run(() => {
          this.agentsLoading = false;
          this.agentsError = err.message || 'Failed to load Kompile chat harness';
          this.agents = [];
          this.selectedAgent = null;
          this.refreshContextBudget();
          this.cdr.detectChanges();
        });
      }
    });
  }

  /**
   * Refresh the authoritative kompile-cli-main harness persona and role catalog.
   */
  refreshAgents(): void {
    if (this.managedEmbedding) { this.pinHostAgent(); return; }
    this.agentsLoading = true;
    this.agentsError = null;
    this.cdr.markForCheck();
    this.agentService.refreshChatHarnessAgents(this.agentWorkingDirectory(), this.sessionChat?.id).subscribe({
      next: (agents: AgentProvider[]) => {
        this.ngZone.run(() => {
          this.agents = agents;
          this.agentsLoading = false;

          const preferredAgent = this.selectedAgent?.name || this.currentSession?.agentName;
          const stillAvailable = preferredAgent
            ? agents.find((a: AgentProvider) => a.name === preferredAgent && a.available)
            : undefined;
          this.selectedAgent = stillAvailable
            || agents.find((a: AgentProvider) => a.isDefault && a.available)
            || agents.find((a: AgentProvider) => a.available)
            || null;
          if (this.selectedAgent) {
            this.loadAgentCapabilities(this.selectedAgent);
          }
          this.refreshContextBudget();
          this.cdr.detectChanges();
        });
      },
      error: (err: Error) => {
        this.ngZone.run(() => {
          this.agentsLoading = false;
          this.agentsError = err.message || 'Failed to load Kompile chat harness';
          this.agents = [];
          this.selectedAgent = null;
          this.refreshContextBudget();
          this.cdr.detectChanges();
        });
      }
    });
  }

  selectAgent(agent: AgentProvider): void {
    if (this.managedEmbedding) return;
    this.selectedAgent = agent;
    this.skipPermissions = agent.skipPermissions;
    if (this.currentSession) {
      this.currentSession.agentName = agent.name;
      this.saveSessions();
    }
    this.loadAgentCapabilities(agent);
    this.refreshContextBudget();
    this.cdr.detectChanges();
  }

  // ═══════════════════════════════════════════════════════════════════════════════
  // CONTEXT BUDGET & COMPACTION
  // ═══════════════════════════════════════════════════════════════════════════════

  /**
   * Fetch the context budget of the selected agent's model. The backend picks the
   * authoritative source per lane: live staging metadata for local models
   * (kompile-local / local-staging), the model catalogs for CLI/API agents.
   */
  private refreshContextBudget(refresh: boolean = false): void {
    if (this.managedEmbedding) {
      this.contextBudget = null;
      return;
    }
    const agent = this.selectedAgent;
    if (!agent) {
      this.contextBudget = null;
      return;
    }
    const sessionId = this.sessionChat?.id || this.currentSession?.id || this.workspaceChat?.id || this.agentSession?.id || undefined;
    this.agentChatService.getContextBudget(agent.name, this.agentWorkingDirectory(), sessionId, refresh).subscribe({
      next: budget => {
        this.contextBudget = budget;
        if (!this.showContextSettings) {
          this.syncContextSettingsDraftFromBudget(budget);
        }
        this.cdr.markForCheck();
      },
      error: () => {
        this.contextBudget = null;
        this.cdr.markForCheck();
      }
    });
  }

  private syncContextSettingsDraftFromBudget(budget: ContextBudget | null): void {
    if (!budget) return;
    const ctxOverride = budget.contextWindowOverride ?? 0;
    const outOverride = budget.maxOutputTokensOverride ?? 0;
    this.contextWindowDraft = ctxOverride > 0 ? String(ctxOverride) : '';
    this.maxOutputDraft = outOverride > 0 ? String(outOverride) : '';
    this.autoCompactEnabledDraft = budget.autoCompactEnabled !== false;
    const pct = Math.round((budget.compactTriggerRatio || DEFAULT_COMPACT_TRIGGER_RATIO) * 100);
    this.autoCompactThresholdDraft = Math.max(50, Math.min(95, pct));
    this.localCompactionModeDraft = budget.localCompactionMode === 'fast' ? 'fast' : 'tiered';
  }

  toggleContextSettings(): void {
    this.showContextSettings = !this.showContextSettings;
    this.contextSettingsError = null;
    if (this.showContextSettings) {
      this.syncContextSettingsDraftFromBudget(this.contextBudget);
    }
    this.cdr.markForCheck();
  }

  applyContextWindowPreset(tokens: number): void {
    this.contextWindowDraft = tokens > 0 ? String(tokens) : '';
    this.contextSettingsError = null;
    this.cdr.markForCheck();
  }

  async saveContextSettings(resetToAuto: boolean = false): Promise<void> {
    if (this.contextSettingsSaving || this.transcriptReadOnly || !this.selectedAgent) return;
    this.contextSettingsError = null;

    let contextWindowTokens = 0;
    let maxOutputTokens = 0;
    if (!resetToAuto) {
      const rawCtx = String(this.contextWindowDraft ?? '').trim();
      if (rawCtx && rawCtx.toLowerCase() !== 'auto') {
        const parsed = Number(rawCtx.replace(/[_,]/g, ''));
        if (!Number.isFinite(parsed) || parsed < 0 || !Number.isInteger(parsed)) {
          this.contextSettingsError = 'Context window must be a positive integer or empty for Auto.';
          this.cdr.markForCheck();
          return;
        }
        if (parsed > 0 && parsed < 512) {
          this.contextSettingsError = 'Context window must be at least 512 tokens (or empty for Auto).';
          this.cdr.markForCheck();
          return;
        }
        const maxSupported = this.modelMaxContextWindow;
        if (parsed > 0 && maxSupported > 0 && parsed > maxSupported) {
          this.contextSettingsError = `Context window (${this.formatTokenCount(parsed)}) exceeds this model's maximum (${this.formatTokenCount(maxSupported)}).`;
          this.cdr.markForCheck();
          return;
        }
        contextWindowTokens = parsed;
      }
      const rawOut = String(this.maxOutputDraft ?? '').trim();
      if (rawOut && rawOut.toLowerCase() !== 'auto') {
        const parsed = Number(rawOut.replace(/[_,]/g, ''));
        if (!Number.isFinite(parsed) || parsed < 0 || !Number.isInteger(parsed)) {
          this.contextSettingsError = 'Max output tokens must be a positive integer or empty for Auto.';
          this.cdr.markForCheck();
          return;
        }
        const effectiveWindow = contextWindowTokens > 0
          ? contextWindowTokens
          : (this.modelMaxContextWindow || this.contextBudget?.contextWindow || 0);
        if (parsed > 0 && effectiveWindow > 0 && parsed >= effectiveWindow) {
          this.contextSettingsError = `Max output (${this.formatTokenCount(parsed)}) must be smaller than the context window (${this.formatTokenCount(effectiveWindow)}).`;
          this.cdr.markForCheck();
          return;
        }
        maxOutputTokens = parsed;
      }
    }

    const thresholdPct = Math.max(50, Math.min(95, Math.round(Number(this.autoCompactThresholdDraft) || 85)));
    const sessionId = this.sessionChat?.id || this.currentSession?.id || this.workspaceChat?.id || this.agentSession?.id || undefined;
    const workingDirectory = this.agentWorkingDirectory();

    this.contextSettingsSaving = true;
    this.cdr.markForCheck();
    try {
      const response = await firstValueFrom(this.agentChatService.updateContextSettings({
        sessionId,
        workingDirectory,
        agentName: this.selectedAgent.name,
        contextWindowTokens,
        maxOutputTokens,
        autoCompactEnabled: resetToAuto ? true : this.autoCompactEnabledDraft,
        autoCompactThreshold: (resetToAuto ? 85 : thresholdPct) / 100,
        localCompactionMode: resetToAuto ? 'tiered' : this.localCompactionModeDraft,
        applyToLocalRuntime: true
      }));
      if (response?.ok) {
        if (response.budget) {
          this.contextBudget = response.budget;
          this.syncContextSettingsDraftFromBudget(response.budget);
        } else {
          this.refreshContextBudget(true);
        }
        this.showContextSettings = false;
        this.inputValidationError = null;
        this.snackBar?.open(
          resetToAuto
            ? 'Context & compaction settings reset to model defaults.'
            : `Saved context settings (${contextWindowTokens > 0 ? this.formatTokenCount(contextWindowTokens) + ' window' : 'auto window'}, auto-compact ${this.autoCompactEnabledDraft ? thresholdPct + '%' : 'off'}).`,
          'Dismiss',
          { duration: INFO_SNACKBAR_DURATION_MS }
        );
      } else {
        this.contextSettingsError = response?.error || 'Could not save context settings.';
      }
    } catch (error: unknown) {
      this.contextSettingsError = error instanceof Error ? error.message : 'Failed to save context settings.';
    } finally {
      this.contextSettingsSaving = false;
      this.cdr.markForCheck();
    }
  }

  /** Active auto-compact trigger threshold as a whole percentage (50–95). */
  get compactTriggerPercent(): number {
    return Math.round((this.contextBudget?.compactTriggerRatio || DEFAULT_COMPACT_TRIGGER_RATIO) * 100);
  }

  /** Number of explicit compaction dividers recorded in the current conversation. */
  get compactionCount(): number {
    return this.messages.filter(m => m.kind === 'compaction').length;
  }

  /** True when manual or automatic compaction is actively running right now. */
  get isCompactingLive(): boolean {
    return this.isCompacting || this.currentRunStatus?.phase === 'compacting';
  }

  /** ~Tokens the next request's history will carry (measured prompt tokens when available, else chars/4). */
  get estimatedContextTokens(): number {
    if (this.harnessCompactedTokens !== null) {
      return this.harnessCompactedTokens;
    }
    // Prefer exact measured prompt tokens from the latest completed assistant turn when available,
    // plus any subsequent turns sent after that measurement.
    for (let i = this.messages.length - 1; i >= 0; i--) {
      const m = this.messages[i];
      if (m.kind === 'compaction') {
        if (typeof m.compaction?.tokensAfter === 'number' && m.compaction.tokensAfter > 0) {
          let tailChars = 0;
          for (let j = i + 1; j < this.messages.length; j++) {
            const next = this.messages[j];
            if (!next.commandOnly && (next.role === 'user' || next.role === 'assistant')) {
              tailChars += (next.content || '').length;
            }
          }
          return m.compaction.tokensAfter + Math.round(tailChars / ESTIMATED_CHARS_PER_TOKEN);
        }
        break;
      }
      if (m.role === 'assistant' && !m.commandOnly && m.tokenMetrics && m.tokenMetrics.inputTokens > 0) {
        const measured = m.tokenMetrics.inputTokens + (m.tokenMetrics.outputTokens || 0);
        let tailChars = 0;
        for (let j = i + 1; j < this.messages.length; j++) {
          const next = this.messages[j];
          if (!next.commandOnly && (next.role === 'user' || next.role === 'assistant')) {
            tailChars += (next.content || '').length;
          }
        }
        return measured + Math.round(tailChars / ESTIMATED_CHARS_PER_TOKEN);
      }
    }
    const wireMsgs = this.agentSession?.messages;
    if (wireMsgs && wireMsgs.length > 0) {
      let chars = 0;
      for (const m of wireMsgs) {
        if (!m.commandOnly) chars += (m.content || '').length;
      }
      return Math.round(chars / ESTIMATED_CHARS_PER_TOKEN);
    }
    let chars = 0;
    for (const m of this.messages) {
      if (!m.commandOnly && m.kind !== 'compaction' && (m.role === 'user' || m.role === 'assistant')) {
        chars += (m.content || '').length;
      }
    }
    return Math.round(chars / ESTIMATED_CHARS_PER_TOKEN);
  }

  /** ~Tokens in the current unsent draft message plus pending attachments. */
  get draftEstimatedTokens(): number {
    let tokens = Math.ceil((this.userInput || '').length / ESTIMATED_CHARS_PER_TOKEN);
    for (const att of this.pendingAttachments || []) {
      if (att?.isImage || att?.mimeType?.startsWith('image/')) {
        tokens += 1000;
      } else {
        const text = att?.textContent || att?.content;
        if (text) {
          tokens += Math.ceil(text.length / ESTIMATED_CHARS_PER_TOKEN);
        }
      }
    }
    return tokens;
  }

  /** ~Total projected input tokens for history + current draft. */
  get projectedInputTokens(): number {
    return this.estimatedContextTokens + this.draftEstimatedTokens;
  }

  /** True when the draft message alone exceeds the active model's input token budget. */
  get inputExceedsContextWindow(): boolean {
    const budget = this.contextBudget;
    if (!budget || budget.inputBudgetTokens <= 0) return false;
    if ((this.userInput || '').trimStart().startsWith('/')) return false;
    return this.draftEstimatedTokens > budget.inputBudgetTokens;
  }

  /** Context usage as a percentage of the model's input budget, or null when unknown. */
  get contextUsagePercent(): number | null {
    if (!this.contextBudget || this.contextBudget.inputBudgetTokens <= 0) {
      return null;
    }
    return Math.min(100,
      Math.round(this.estimatedContextTokens * 100 / this.contextBudget.inputBudgetTokens));
  }

  /**
   * Synchronous threshold check for pre-send auto-compaction: true when the wire
   * history approaches the model's input budget and should be compacted before
   * the next request.
   */
  private needsCompactionBeforeSend(): boolean {
    const budget = this.contextBudget;
    if (!this.selectedAgent || !this.agentSession || !budget) return false;
    if (budget.source === 'kompile-cli-main') return false;
    const trigger = budget.inputBudgetTokens * (budget.compactTriggerRatio || DEFAULT_COMPACT_TRIGGER_RATIO);
    return this.estimatedContextTokens > trigger;
  }

  /**
   * Compact the conversation: the backend summarizes older messages through the same
   * lane this chat talks to and returns the compacted history (or compacts the durable
   * CLI harness ledger directly). The visible transcript stays intact — only what is
   * SENT to the model shrinks.
   */
  async compactContext(manual: boolean = true): Promise<void> {
    if (this.transcriptReadOnly || (manual && this.lifecycleBusy)) return;
    const agent = this.selectedAgent;
    const session = this.agentSession;
    if (!agent || this.isCompacting) return;
    const isHarnessLane = this.contextBudget?.source === 'kompile-cli-main';
    if (isHarnessLane && !manual) {
      return;
    }
    const history = (session?.messages ?? [])
      .filter(m => !m.commandOnly && (m.role === 'USER' || m.role === 'ASSISTANT') && (m.content || '').trim().length > 0)
      .map(m => ({ role: m.role, content: m.content }));
    if (!isHarnessLane && (!session || history.length === 0)) {
      if (manual) {
        this.addSystemNotice('Nothing to compact yet — send a few messages first.');
      }
      return;
    }
    if (isHarnessLane && this.messages.filter(m => !m.commandOnly && (m.role === 'user' || m.role === 'assistant')).length === 0) {
      if (manual) {
        this.addSystemNotice('Nothing to compact yet — send a few messages first.');
      }
      return;
    }

    const sessionId = this.sessionChat?.id || this.currentSession?.id || this.workspaceChat?.id || session?.id || undefined;
    const workingDirectory = this.agentWorkingDirectory();

    this.isCompacting = true;
    this.cdr.markForCheck();
    try {
      const result = await firstValueFrom(
        this.agentChatService.compactChat(agent.name, history, undefined, sessionId, workingDirectory));
      if (result?.compacted) {
        if (session && result.compactedHistory && result.compactedHistory.length > 0) {
          this.applyCompactedHistory(session, result);
          this.harnessCompactedTokens = null;
        } else if (typeof result.tokensAfter === 'number' && result.tokensAfter > 0) {
          this.harnessCompactedTokens = result.tokensAfter;
        }
        this.addCompactionNotice({
          tokensBefore: result.tokensBefore || 0,
          tokensAfter: result.tokensAfter || 0,
          contextWindow: result.contextWindow || this.contextBudget?.contextWindow || 0,
          model: result.model || this.contextBudget?.model || agent.name,
          summary: result.summary,
          usedFallback: result.usedFallback
        });
      } else if (manual) {
        this.addSystemNotice(result?.reason || 'Nothing to compact — the conversation already fits the context window.');
      }
    } catch (error: unknown) {
      if (manual) {
        this.addSystemNotice('⚠️ Compaction failed: '
          + (error instanceof Error ? error.message : 'backend unavailable'));
      }
    } finally {
      this.isCompacting = false;
      this.cdr.markForCheck();
    }
  }

  /**
   * Continue generating from an assistant message that stopped with more output available,
   * automatically merging the continuation seamlessly into that same assistant message.
   */
  continueAssistantMessage(messageIndex: number): void {
    if (this.isStreaming || this.isLoading || this.isCompacting || this.transcriptReadOnly || !this.selectedAgent) return;
    if (messageIndex < 0 || messageIndex >= this.messages.length) return;
    const target = this.messages[messageIndex];
    if (!target || target.role !== 'assistant') return;
    this.inputValidationError = null;
    const continuePrompt = 'Continue exactly where you stopped without repeating earlier text. If your response was already complete, reply DONE.';
    void this.sendAgentMessage(continuePrompt, undefined, false, messageIndex);
  }

  /**
   * Merge a continuation segment onto an existing assistant response without duplicating
   * overlapping boundary text, splicing <thinking> tags into open code fences, or leaking DONE.
   */
  mergeContinuationText(existing: string, continuation: string): string {
    if (!continuation) return existing || '';
    const trimmed = continuation.trim();
    if (!trimmed || trimmed.toUpperCase() === 'DONE' || trimmed.toUpperCase() === 'DONE.') {
      return existing || '';
    }
    if (!existing) return continuation;

    const splitThinking = (text: string): { thinking: string; unclosedThinking: boolean; body: string } => {
      if (!text.startsWith('<thinking>')) {
        return { thinking: '', unclosedThinking: false, body: text };
      }
      const closeIdx = text.indexOf('</thinking>');
      if (closeIdx < 0) {
        return { thinking: text.slice('<thinking>'.length), unclosedThinking: true, body: '' };
      }
      const thinking = text.slice('<thinking>'.length, closeIdx);
      const body = text.slice(closeIdx + '</thinking>'.length).replace(/^\r?\n+/, '');
      return { thinking, unclosedThinking: false, body };
    };

    const baseParts = splitThinking(existing);
    const nextParts = splitThinking(continuation);

    let mergedThinking = baseParts.thinking;
    if (nextParts.thinking.trim()) {
      mergedThinking = mergedThinking
        ? `${mergedThinking}\n\n${nextParts.thinking}`
        : nextParts.thinking;
    }
    const mergedThinkingUnclosed = nextParts.unclosedThinking && !baseParts.body && !nextParts.body;

    let baseBody = baseParts.body;
    let nextBody = nextParts.body;
    const nextBodyTrimmed = nextBody.trim();
    if (!nextBodyTrimmed || nextBodyTrimmed.toUpperCase() === 'DONE' || nextBodyTrimmed.toUpperCase() === 'DONE.') {
      nextBody = '';
    }

    // If baseBody ends inside an unclosed markdown code fence and the continuation repeats
    // an opening fence header (e.g. ```json), strip the duplicate fence so the block stays intact.
    if (baseBody && nextBody) {
      const fenceCount = (baseBody.match(/^```/gm) || []).length;
      if (fenceCount % 2 === 1) {
        nextBody = nextBody.replace(/^\s*```[a-zA-Z0-9_-]*\r?\n/, '');
      }
    }

    let mergedBody = baseBody;
    if (nextBody) {
      if (!baseBody) {
        mergedBody = nextBody;
      } else {
        let delta = nextBody;
        const maxOverlap = Math.min(256, baseBody.length, nextBody.length);
        let matched = false;
        for (let len = maxOverlap; len >= 8; len--) {
          if (baseBody.endsWith(nextBody.slice(0, len))) {
            delta = nextBody.slice(len);
            matched = true;
            break;
          }
        }
        if (!matched) {
          const shortMax = Math.min(7, maxOverlap);
          for (let len = shortMax; len >= 3; len--) {
            const start = baseBody.length - len;
            const atBoundary = start === 0 || /\s/.test(baseBody[start - 1]);
            if (atBoundary && baseBody.endsWith(nextBody.slice(0, len))) {
              delta = nextBody.slice(len);
              break;
            }
          }
        }
        if (delta) {
          const last = baseBody[baseBody.length - 1];
          const first = delta[0];
          if (/\s/.test(last) || /\s/.test(first)) {
            mergedBody = baseBody + delta;
          } else if ((last === '.' || last === '!' || last === '?') && (/[A-Z#\-*`]/.test(first))) {
            mergedBody = baseBody + '\n\n' + delta;
          } else {
            mergedBody = baseBody + delta;
          }
        }
      }
    }

    if (!mergedThinking) {
      return mergedBody;
    }
    if (mergedThinkingUnclosed) {
      return `<thinking>${mergedThinking}`;
    }
    return mergedBody
      ? `<thinking>${mergedThinking}</thinking>\n\n${mergedBody}`
      : `<thinking>${mergedThinking}</thinking>`;
  }

  /** Adopt the compacted history as the wire session the next requests are built from. */
  private applyCompactedHistory(session: LocalAgentSession, result: CompactChatResponse): void {
    session.messages = (result.compactedHistory || []).map(entry => ({
      id: this.generateId(),
      sessionId: session.id,
      role: (entry.role || 'ASSISTANT').toUpperCase() === 'USER' ? 'USER' as const : 'ASSISTANT' as const,
      content: entry.content,
      timestamp: new Date().toISOString(),
      streaming: false
    }));
  }

  /** Push an informational system message into the visible transcript. */
  private addSystemNotice(content: string): void {
    this.messages.push({
      id: this.generateId(),
      role: 'system',
      kind: 'notice',
      content,
      timestamp: new Date()
    });
    this.updateCurrentSession();
    this.shouldScrollToBottom = true;
    this.cdr.markForCheck();
  }

  /**
   * Push a compaction divider into the transcript. Rendered as a full-width in-flow
   * banner (not a chat bubble) with the token math and an expandable "summary sent to
   * the model" — the visible indication that compaction happened at this point.
   */
  private addCompactionNotice(info: NonNullable<UnifiedMessage['compaction']>): void {
    const notice: UnifiedMessage = {
      id: this.generateId(),
      role: 'system',
      kind: 'compaction',
      compaction: info,
      // Plain-text fallback for copy/export and older renderers.
      content: `Context compacted: ~${this.formatTokenCount(info.tokensBefore)} → `
        + `~${this.formatTokenCount(info.tokensAfter)} tokens`
        + (info.model ? ` (${info.model})` : ''),
      timestamp: new Date()
    };
    const last = this.messages[this.messages.length - 1];
    if (last && last.role === 'assistant' && last.isStreaming && !(last.content || '').trim()) {
      this.messages.splice(this.messages.length - 1, 0, notice);
    } else {
      this.messages.push(notice);
    }
    this.updateCurrentSession();
    this.shouldScrollToBottom = true;
    if (this.isDetached) {
      this.cdr.detectChanges();
    } else {
      this.cdr.markForCheck();
    }
  }

  private loadAgentCapabilities(agent: AgentProvider): void {
    if (agent.agentType === 'HARNESS') {
      this.agentSupportsVision = agent.supportsVision === true;
      this.cdr.markForCheck();
      return;
    }
    if (agent.agentType !== 'API') {
      // CLI agents (claude, codex) handle vision natively via passthrough
      this.agentSupportsVision = true;
      this.cdr.markForCheck();
      return;
    }
    this.http.get<any>(`${this.modelContextService.backendUrl}/agents/api-config/${encodeURIComponent(agent.name)}/capabilities`)
      .subscribe({
        next: (caps) => {
          this.agentSupportsVision = caps.supportsVision === true;
          this.cdr.markForCheck();
        },
        error: () => {
          this.agentSupportsVision = false;
          this.cdr.markForCheck();
        }
      });
  }

  onSkipPermissionsChange(): void {
    if (this.selectedAgent) {
      if (this.selectedAgent.agentType === 'HARNESS') {
        this.selectedAgent.skipPermissions = this.skipPermissions;
        this.saveSessions();
        return;
      }
      this.agentService.updateSkipPermissions(this.selectedAgent.name, this.skipPermissions)
        .subscribe({
          next: () => {
            if (this.selectedAgent) {
              this.selectedAgent.skipPermissions = this.skipPermissions;
            }
          },
          error: (err: any) => {
        console.error('Failed to persist skipPermissions:', err);
        this.snackBar.open('Failed to save permission setting', 'Dismiss', { duration: ERROR_SNACKBAR_DURATION_MS });
      }
        });
    }
  }

  getAgentIcon(agentName: string): string {
    const icons: { [key: string]: string } = {
      'claude': '🤖',
      'claude-cli': '🤖',
      'codex': '💻',
      'codex-cli': '💻',
      'gemini': '✨',
      'gemini-cli': '✨',
      'coder': '🛠️',
      'crawler': '🕸️',
      'planner': '🧭'
    };
    // For API agents, use a different icon
    const agent = this.agents.find(a => a.name === agentName);
    if (agent?.agentType === 'API') {
      return '🌐';
    }
    return icons[agentName] || '🔧';
  }

  getAvailableAgentCount(): number {
    return this.agents.filter(a => a.available).length;
  }

  isApiAgent(agent: AgentProvider | null): boolean {
    return agent?.agentType === 'API';
  }

  // ═══════════════════════════════════════════════════════════════════════════════
  // API AGENT CONFIGURATION
  // ═══════════════════════════════════════════════════════════════════════════════

  toggleApiAgentConfig(): void {
    this.showApiAgentConfig = !this.showApiAgentConfig;
    if (!this.showApiAgentConfig) {
      this.resetApiAgentForm();
    }
    this.cdr.detectChanges();
  }

  resetApiAgentForm(): void {
    this.apiAgentName = '';
    this.apiAgentDisplayName = '';
    this.apiAgentEndpointUrl = '';
    this.apiAgentApiKey = '';
    this.apiAgentModelName = '';
    this.apiAgentTemperature = DEFAULT_API_AGENT_TEMPERATURE;
    this.apiAgentMaxTokens = DEFAULT_API_AGENT_MAX_TOKENS;
    this.apiAgentTestResult = '';
    this.editingApiAgentName = null;
  }

  editApiAgent(agent: AgentProvider): void {
    this.showApiAgentConfig = true;
    this.editingApiAgentName = agent.name;
    this.apiAgentName = agent.name;
    this.apiAgentDisplayName = agent.displayName;
    this.apiAgentEndpointUrl = agent.endpointUrl || '';
    this.apiAgentApiKey = ''; // Don't show masked key
    this.apiAgentModelName = agent.modelName || '';
    this.apiAgentTemperature = agent.temperature ?? DEFAULT_API_AGENT_TEMPERATURE;
    this.apiAgentMaxTokens = agent.maxTokens ?? DEFAULT_API_AGENT_MAX_TOKENS;
    this.apiAgentTestResult = '';
    this.cdr.markForCheck();
  }

  saveApiAgent(): void {
    if (!this.apiAgentName || !this.apiAgentEndpointUrl || !this.apiAgentModelName) {
      this.apiAgentTestResult = 'Name, endpoint URL, and model name are required.';
      this.cdr.markForCheck();
      return;
    }

    this.apiAgentSaving = true;
    const config: ApiAgentConfigRequest = {
      name: this.apiAgentName,
      displayName: this.apiAgentDisplayName || this.apiAgentName,
      endpointUrl: this.apiAgentEndpointUrl,
      apiKey: this.apiAgentApiKey || undefined,
      modelName: this.apiAgentModelName,
      temperature: this.apiAgentTemperature,
      maxTokens: this.apiAgentMaxTokens
    };

    const obs = this.editingApiAgentName
      ? this.agentService.updateApiAgentConfig(this.editingApiAgentName, config)
      : this.agentService.addApiAgentConfig(config);

    obs.subscribe({
      next: (result: any) => {
        this.apiAgentSaving = false;
        this.apiAgentTestResult = result.message || 'Saved successfully';
        this.resetApiAgentForm();
        this.showApiAgentConfig = false;
        this.refreshAgents();
        this.cdr.markForCheck();
      },
      error: (err: any) => {
        this.apiAgentSaving = false;
        this.apiAgentTestResult = 'Error: ' + (err.error?.error || err.message || 'Failed to save');
        this.snackBar.open('Failed to save API agent', 'Dismiss', { duration: ERROR_SNACKBAR_DURATION_MS });
        this.cdr.markForCheck();
      }
    });
  }

  deleteApiAgent(agent: AgentProvider): void {
    if (!confirm(`Remove API agent "${agent.displayName}"?`)) return;

    this.agentService.deleteApiAgentConfig(agent.name).subscribe({
      next: () => {
        if (this.selectedAgent?.name === agent.name) {
          this.selectedAgent = null;
        }
        this.refreshAgents();
      },
      error: (err: any) => {
        console.error('Failed to delete API agent:', err);
      }
    });
  }

  testApiEndpoint(): void {
    if (!this.apiAgentEndpointUrl) {
      this.apiAgentTestResult = 'Enter an endpoint URL first.';
      this.cdr.markForCheck();
      return;
    }

    this.apiAgentTestLoading = true;
    this.apiAgentTestResult = 'Testing...';
    this.cdr.markForCheck();

    this.agentService.testApiEndpoint({
      endpointUrl: this.apiAgentEndpointUrl,
      apiKey: this.apiAgentApiKey || undefined
    }).subscribe({
      next: (result: any) => {
        this.apiAgentTestLoading = false;
        if (result.reachable) {
          const models = result.models ? result.models.slice(0, 5).join(', ') : '';
          this.apiAgentTestResult = 'Connected! ' + (models ? 'Models: ' + models : '');
        } else {
          this.apiAgentTestResult = 'Failed: ' + (result.error || 'Endpoint not reachable');
        }
        this.cdr.markForCheck();
      },
      error: (err: any) => {
        this.apiAgentTestLoading = false;
        this.apiAgentTestResult = 'Error: ' + (err.message || 'Connection failed');
        this.cdr.markForCheck();
      }
    });
  }

  // ═══════════════════════════════════════════════════════════════════════════════
  // FOLDER SERVICE
  // ═══════════════════════════════════════════════════════════════════════════════

  private loadFolders(): void {
    this.foldersLoading = true;
    this.cdr.markForCheck();

    this.folderService.getFolders().subscribe({
      next: (folders) => {
        this.folders = folders;
        this.foldersLoading = false;
        this.cdr.markForCheck();
      },
      error: () => {
        this.foldersLoading = false;
        this.cdr.markForCheck();
      }
    });
  }

  toggleFolderSidebar(): void {
    if (this.managedEmbedding) return;
    this.showFolderSidebar = !this.showFolderSidebar;
    this.cdr.detectChanges();
  }

  onFolderSelected(folder: ChatFolder | null): void {
    if (this.managedEmbedding) return;
    this.selectedFolder = folder;
    this.folderService.selectFolder(folder);
    this.cdr.markForCheck();
  }

  clearFolderSelection(): void {
    if (this.managedEmbedding) return;
    this.selectedFolder = null;
    this.folderService.clearSelection();
    this.cdr.markForCheck();
  }

  // ═══════════════════════════════════════════════════════════════════════════════
  // CLI TRANSCRIPT INTEGRATION
  // ═══════════════════════════════════════════════════════════════════════════════

  switchSidebarTab(tab: 'app' | 'cli'): void {
    this.sidebarTab = tab;
    if (tab === 'cli' && this.cliSessions.length === 0) {
      this.loadCliSessions();
      this.loadCliSources();
    }
    this.cdr.markForCheck();
  }

  loadCliSources(): void {
    this.cliTranscriptService.discoverSources().subscribe({
      next: (sources) => {
        this.cliSources = sources;
        this.cdr.markForCheck();
      },
      error: () => {
        this.cliSources = {};
        this.cdr.markForCheck();
      }
    });
  }

  loadCliSessions(): void {
    this.cliLoading = true;
    this.cdr.markForCheck();

    this.cliTranscriptService.listSessions(this.cliSourceFilter).subscribe({
      next: (sessions) => {
        this.cliSessions = sessions;
        this.cliLoading = false;
        this.cdr.markForCheck();
      },
      error: () => {
        this.cliSessions = [];
        this.cliLoading = false;
        this.cdr.markForCheck();
      }
    });
  }

  onCliSourceFilterChange(source: string): void {
    this.cliSourceFilter = source;
    this.loadCliSessions();
  }

  previewCliSession(session: CliSessionSummary): void {
    this.cliPreviewLoading = true;
    this.cliPreview = null;
    this.cdr.markForCheck();

    this.cliTranscriptService.getTranscript(session.sessionId, session.source).subscribe({
      next: (detail) => {
        this.cliPreview = detail;
        this.cliPreviewLoading = false;
        this.cdr.markForCheck();
      },
      error: () => {
        this.cliPreviewLoading = false;
        this.cdr.markForCheck();
      }
    });
  }

  importCliSession(session: CliSessionSummary): void {
    this.cliImporting = session.sessionId;
    this.cdr.markForCheck();

    this.cliTranscriptService.importTranscript(session.sessionId, session.source).subscribe({
      next: (imported) => {
        this.cliImporting = null;
        // Load the imported session into the main chat
        this.loadCliSessions(); // Refresh CLI list
        // Switch to app tab to see the imported session
        this.sidebarTab = 'app';
        this.loadSessions();
        this.cdr.markForCheck();
      },
      error: (err) => {
        this.cliImporting = null;
        const errorMsg = err?.error?.error || 'Import failed';
        console.error('CLI import failed:', errorMsg);
        this.snackBar.open('Import failed: ' + errorMsg, 'Dismiss', { duration: IMPORT_ERROR_SNACKBAR_DURATION_MS });
        this.cdr.markForCheck();
      }
    });
  }

  loadCliTranscriptIntoChat(detail: CliTranscriptDetail): void {
    if (this.lifecycleBusy) return;
    // Create a new session from the CLI transcript
    this.newChat();
    if (this.currentSession) {
      this.currentSession.name = detail.title || 'Imported: ' + detail.source;
    }

    // Load turns as messages
    for (const turn of detail.turns) {
      const msg: UnifiedMessage = {
        id: 'cli-' + Math.random().toString(36).substring(2),
        role: turn.role === 'user' ? 'user' : 'assistant',
        content: turn.content,
        timestamp: new Date()
      };
      this.messages.push(msg);
    }

    this.sidebarTab = 'app';
    this.shouldScrollToBottom = true;
    this.cdr.markForCheck();
  }

  exportCurrentSession(): void {
    if (!this.currentSession) return;

    // Try to find a backend session ID. If the current session is stored in the backend, use that.
    // Otherwise, we need to save it first.
    const sessionId = this.currentSession.id;

    // Save current messages to backend first, then export
    this.chatHistoryService.createSession(this.currentSession.name || 'Exported Chat').subscribe({
      next: (created) => {
        // The export API has no command metadata; omit command-only entries so
        // reimporting this transcript cannot turn command text into model context.
        const addMessages = this.messages.filter(msg => !msg.commandOnly).map(msg =>
          this.chatHistoryService.addMessage(created.sessionId, {
            role: msg.role === 'user' ? 'USER' : msg.role === 'assistant' ? 'ASSISTANT' : 'SYSTEM',
            content: msg.content
          }).toPromise()
        );

        Promise.all(addMessages).then(() => {
          // Now export
          this.cliTranscriptService.exportSession(created.sessionId).subscribe({
            next: (result) => {
              console.log('Exported to:', result.transcriptPath);
              this.cdr.markForCheck();
            },
            error: (err) => {
              console.error('Export failed:', err);
            }
          });
        });
      },
      error: (err) => {
        console.error('Failed to save session for export:', err);
      }
    });
  }

  getEffectiveSource(session: ChatSession): string | undefined {
    return session.source || this.agentNameToSource(session.agentName);
  }

  getSourceDisplayName(source: string): string {
    switch (source) {
      case 'kompile': return 'Kompile';
      case 'claude-code': return 'Claude';
      case 'opencode': return 'OpenCode';
      case 'codex': return 'Codex';
      case 'qwen': return 'Qwen';
      case 'gemini': return 'Gemini';
      case 'pi': return 'Pi';
      default: return source;
    }
  }

  getSourceColor(source: string): string {
    switch (source) {
      case 'kompile': return '#4CAF50';
      case 'claude-code': return '#D97706';
      case 'opencode': return '#2196F3';
      case 'codex': return '#9C27B0';
      case 'qwen': return '#F44336';
      case 'gemini': return '#1A73E8';
      case 'pi': return '#FF6F00';
      default: return '#757575';
    }
  }

  formatCliDate(timestamp: number): string {
    if (!timestamp) return '';
    const date = new Date(timestamp);
    const now = new Date();
    const diffMs = now.getTime() - date.getTime();
    const diffDays = Math.floor(diffMs / MILLISECONDS_PER_DAY);

    if (diffDays === 0) return 'Today';
    if (diffDays === 1) return 'Yesterday';
    if (diffDays < DAYS_PER_WEEK) return diffDays + 'd ago';
    return date.toLocaleDateString();
  }

  closeCliPreview(): void {
    this.cliPreview = null;
    this.cdr.markForCheck();
  }

  // ═══════════════════════════════════════════════════════════════════════════════
  // ATTACHMENT HANDLING
  // ═══════════════════════════════════════════════════════════════════════════════

  @ViewChild('fileInput') private fileInput!: ElementRef<HTMLInputElement>;

  onAttachClick(): void {
    this.fileInput?.nativeElement?.click();
  }

  onFileSelected(event: Event): void {
    const input = event.target as HTMLInputElement;
    if (input.files) {
      this.processFiles(Array.from(input.files));
      input.value = ''; // reset so same file can be re-selected
    }
  }

  onDragOver(event: DragEvent): void {
    event.preventDefault();
    event.stopPropagation();
    this.isDragOver = true;
  }

  onDragLeave(event: DragEvent): void {
    event.preventDefault();
    event.stopPropagation();
    this.isDragOver = false;
  }

  onDrop(event: DragEvent): void {
    event.preventDefault();
    event.stopPropagation();
    this.isDragOver = false;
    if (event.dataTransfer?.files) {
      this.processFiles(Array.from(event.dataTransfer.files));
    }
  }

  onPaste(event: ClipboardEvent): void {
    const items = event.clipboardData?.items;
    if (!items) return;
    const files: File[] = [];
    for (let i = 0; i < items.length; i++) {
      if (items[i].kind === 'file') {
        const file = items[i].getAsFile();
        if (file) files.push(file);
      }
    }
    if (files.length > 0) {
      this.processFiles(files);
    }
  }

  private processFiles(files: File[]): void {
    let reservedCount = this.pendingAttachments.length;
    let reservedBytes = this.pendingAttachments.reduce(
      (total, attachment) => total + (attachment.size || 0), 0);

    for (const file of files) {
      if (reservedCount >= MAX_ATTACHMENTS_PER_TURN) {
        this.snackBar.open(`A chat turn may include at most ${MAX_ATTACHMENTS_PER_TURN} attachments`, 'Dismiss', { duration: ERROR_SNACKBAR_DURATION_MS });
        break;
      }
      if (file.size > MAX_ATTACHMENT_BYTES) {
        this.snackBar.open(`${file.name} exceeds the ${MAX_ATTACHMENT_MIB} MiB attachment limit`, 'Dismiss', { duration: ERROR_SNACKBAR_DURATION_MS });
        continue;
      }
      if (reservedBytes + file.size > MAX_TOTAL_ATTACHMENT_BYTES) {
        this.snackBar.open(`Attachments exceed the ${MAX_TOTAL_ATTACHMENT_MIB} MiB total limit`, 'Dismiss', { duration: ERROR_SNACKBAR_DURATION_MS });
        break;
      }

      const lowerName = file.name.toLowerCase();
      // The CLI's attachment loader decides every route's types by extension: its four image
      // types go as images, an SVG is XML text, and any other image is refused.
      const imageExtension = UnifiedChatComponent.IMAGE_EXTENSIONS.get(file.type);
      const isImage = imageExtension !== undefined;
      const isPdf = file.type === 'application/pdf' || lowerName.endsWith('.pdf');
      const isText = file.type.startsWith('text/') || file.type === 'image/svg+xml' ||
        /\.(txt|md|markdown|json|jsonl|csv|tsv|xml|svg|ya?ml|log|properties|ini|java|kt|py|ts|tsx|js|jsx|html|css|scss|sql|sh|c|cc|cpp|cu|cuh|h|hpp|rs|go|toml|gradle)$/i.test(lowerName);
      if (!isImage && !isText && file.type.startsWith('image/')) {
        this.snackBar.open(
          `${file.name} is not a supported image type (attach PNG, JPEG, GIF or WebP)`,
          'Dismiss',
          { duration: ERROR_SNACKBAR_DURATION_MS });
        continue;
      }
      if (!isImage && !isPdf && !isText) {
        this.snackBar.open(
          `${file.name} is not a supported image, PDF, or text file`,
          'Dismiss',
          { duration: ERROR_SNACKBAR_DURATION_MS });
        continue;
      }
      if (isImage && !this.agentSupportsVision) {
        this.snackBar.open(
          'The active CLI provider does not accept image attachments',
          'Dismiss',
          { duration: ERROR_SNACKBAR_DURATION_MS });
        continue;
      }

      reservedCount++;
      reservedBytes += file.size;
      const reader = new FileReader();
      reader.onload = () => {
        const attachment: MessageAttachment = {
          // A pasted or dragged image can arrive without its extension, which would make
          // the CLI send it as an opaque file.
          filename: isImage && !/\.(png|jpe?g|gif|webp)$/i.test(file.name)
            ? `${file.name}.${imageExtension}` : file.name,
          mimeType: file.type || 'application/octet-stream',
          isImage,
          size: file.size
        };
        if (isImage || isPdf) {
          const dataUrl = reader.result as string;
          attachment.base64Data = dataUrl.split(',')[1];
          if (isImage) attachment.previewUrl = dataUrl;
        } else {
          attachment.textContent = reader.result as string;
        }
        this.pendingAttachments.push(attachment);
        this.cdr.markForCheck();
      };
      reader.onerror = () => {
        this.snackBar.open(`Could not read ${file.name}`, 'Dismiss', { duration: ERROR_SNACKBAR_DURATION_MS });
      };
      if (isImage || isPdf) {
        reader.readAsDataURL(file);
      } else {
        reader.readAsText(file);
      }
    }
  }

  removeAttachment(index: number): void {
    this.pendingAttachments.splice(index, 1);
    this.cdr.markForCheck();
  }

  get activeComputerSessionId(): string | undefined {
    return this.currentSession?.id || this.workspaceChat?.id || this.agentSession?.id || undefined;
  }

  get activeComputerWorkspace(): string | undefined {
    return this.agentWorkingDirectory();
  }

  get isAgentControllingScreen(): boolean {
    if (!this.isStreaming) return false;
    const lastMsg = this.messages[this.messages.length - 1];
    const uses = lastMsg?.role === 'assistant' && lastMsg.isStreaming ? lastMsg.toolUses : undefined;
    if (!uses || uses.length === 0) return false;
    return uses.some(call => {
      if (call.status !== 'started') return false;
      const name = (call.toolName || call.tool || '').trim().toLowerCase();
      if (name === 'computer' || name === 'browser' || name === 'phone') return true;
      if (name === 'peer') {
        return (call.input || '').toLowerCase().includes('host_computer');
      }
      return false;
    });
  }

  get computerPillLabel(): string {
    if (this.isAgentControllingScreen) return 'Screen: Controlling…';
    if (!this.computerStatus) return 'Screen';
    if (!this.computerStatus.available) return 'Screen: Off';
    return this.computerStatus.sandboxed ? 'Screen: Sandbox' : 'Screen: Ready';
  }

  get computerPillTooltip(): string {
    const parts: string[] = [];
    if (this.isAgentControllingScreen) {
      parts.push('Agent is actively controlling a screen');
    } else if (this.computerStatus?.available) {
      const dims = this.computerStatus.screenWidth && this.computerStatus.screenHeight
        ? ` (${this.computerStatus.screenWidth}×${this.computerStatus.screenHeight})`
        : '';
      parts.push(`Desktop ready: ${this.computerStatus.backend || 'local'}${dims}`);
    } else if (this.computerStatus) {
      parts.push(`Desktop unavailable: ${this.computerStatus.detail || this.computerStatus.backend || 'off'}`);
    } else {
      parts.push('Remote Screen');
    }
    parts.push(`Agent computer permission: ${this.computerPermission.toUpperCase()}`);
    parts.push('Click to toggle Remote Screen drawer');
    return parts.join(' · ');
  }

  refreshComputerStatus(): void {
    if (!this.harnessComputer || this.managedEmbedding) return;
    this.computerStatusSub?.unsubscribe();
    this.computerStatusSub = this.harnessComputer.status(undefined, true).subscribe({
      next: res => {
        this.computerStatus = res;
        this.cdr.markForCheck();
      },
      error: () => {
        // Optional probe — keep pill usable even if computer backend is not present.
      }
    });
  }

  refreshComputerPermission(force = false): void {
    if (!this.harnessComputer || this.managedEmbedding) return;
    const sessionId = this.activeComputerSessionId;
    const workspace = this.activeComputerWorkspace;
    const key = `${sessionId || ''}\0${workspace || ''}`;
    if (!force && key === this.lastComputerPermissionKey) return;
    this.lastComputerPermissionKey = key;
    if (!sessionId) {
      this.computerPermission = 'ask';
      this.cdr.markForCheck();
      return;
    }
    this.computerPermissionSub?.unsubscribe();
    this.computerPermissionSub = this.harnessComputer.getPermission(sessionId, workspace).subscribe({
      next: res => {
        if (res?.ok && (res.level === 'ask' || res.level === 'allow' || res.level === 'deny')) {
          this.computerPermission = res.level;
          this.cdr.markForCheck();
        }
      },
      error: () => {
        // Keep current permission display if endpoint is unavailable.
      }
    });
  }

  onRemoteComputerStatusChanged(status: RemoteComputerResponse): void {
    this.computerStatus = status;
    this.cdr.markForCheck();
  }

  onRemoteComputerPermissionChanged(level: ComputerPermissionLevel): void {
    this.computerPermission = level;
    this.cdr.markForCheck();
  }

  toggleRemoteComputer(): void {
    if (this.managedEmbedding) return;
    this.showRemoteComputer = !this.showRemoteComputer;
    this.cdr.markForCheck();
  }

  onAttachRemoteScreenshot(shot: {
    filename: string;
    mimeType: string;
    base64Data: string;
    previewUrl: string;
    size: number;
  }): void {
    if (this.pendingAttachments.length >= 8) {
      this.snackBar.open('Maximum 8 attachments per message', 'Dismiss', { duration: ERROR_SNACKBAR_DURATION_MS });
      return;
    }
    this.pendingAttachments.push({
      filename: shot.filename,
      mimeType: shot.mimeType,
      base64Data: shot.base64Data,
      previewUrl: shot.previewUrl,
      isImage: true,
      size: shot.size
    });
    this.cdr.markForCheck();
  }

  hasImageAttachments(): boolean {
    return this.pendingAttachments.some(a => a.isImage);
  }

  // ═══════════════════════════════════════════════════════════════════════════════
  // UI HELPERS
  // ═══════════════════════════════════════════════════════════════════════════════

  toggleSettings(): void {
    if (this.managedEmbedding) return;
    this.showSettings = !this.showSettings;
    if (this.showSettings && this.voicePlaybackEnabled && !this.voicePlaybackStatus) {
      this.refreshVoicePlaybackStatus();
    }
    this.cdr.detectChanges();
  }

  toggleHistorySidebar(): void {
    this.showHistorySidebar = !this.showHistorySidebar;
    this.cdr.detectChanges();
  }

  toggleShowArchived(): void {
    this.showArchivedChats = !this.showArchivedChats;
    this.cdr.detectChanges();
  }

  toggleDocuments(message: UnifiedMessage): void {
    message.documentsExpanded = !message.documentsExpanded;
    this.cdr.detectChanges();
  }

  /**
   * Build a Citation from a RetrievedDocument when doc.citation is absent.
   * Maps sourceId/pageNumber/chunkIndex/metadata onto the Citation shape.
   */
  toCitation(doc: RetrievedDocument): Citation {
    return {
      sourceId: doc.sourceId,
      pageNumber: doc.pageNumber,
      chunkIndex: doc.chunkIndex,
      ...(doc.metadata ? { provenance: doc.metadata } : {})
    };
  }

  toggleQueryInfo(message: UnifiedMessage): void {
    if (message.queryInfo) {
      message.queryInfo.expanded = !message.queryInfo.expanded;
    }
  }

  togglePromptContext(message: UnifiedMessage): void {
    if (message.promptContext) {
      message.promptContext.expanded = !message.promptContext.expanded;
      this.cdr.detectChanges();
    }
  }

  toggleSources(message: UnifiedMessage): void {
    message._sourcesExpanded = !message._sourcesExpanded;
    this.cdr.detectChanges();
  }

  /**
   * Navigate to a source document (opens in document manager or new tab)
   * @param source The source object with document information
   */
  navigateToSource(source: any): void {
    if (source?.documentId) {
      // Emit event to parent for document navigation or open in new tab
      const url = `/api/documents/${source.documentId}`;
      window.open(url, '_blank');
    } else if (source?.sourceUrl) {
      window.open(source.sourceUrl, '_blank');
    } else if (source?.sourceName) {
      // Search for document by name as fallback
      console.log('Navigate to source:', source.sourceName);
    }
    this.cdr.markForCheck();
  }

  /**
   * Scroll to a specific source in the expanded sources section
   * @param message The message containing sources
   * @param sourceIndex The index of the source to scroll to
   */
  scrollToSource(message: UnifiedMessage, sourceIndex: number): void {
    // First expand sources if collapsed
    if (!message._sourcesExpanded) {
      message._sourcesExpanded = true;
      this.cdr.markForCheck();
    }

    // Highlight the source briefly
    if (message.sources && message.sources[sourceIndex]) {
      message.sources[sourceIndex]._highlighted = true;
      this.cdr.markForCheck();

      // Remove highlight after animation
      setTimeout(() => {
        if (message.sources && message.sources[sourceIndex]) {
          message.sources[sourceIndex]._highlighted = false;
          this.cdr.markForCheck();
        }
      }, SOURCE_HIGHLIGHT_DURATION_MS);
    }
  }

  /**
   * Check if message content contains source references like [1], [2]
   * @param content The message content
   * @returns True if content has source references
   */
  hasSourceReferences(content: string): boolean {
    return /\[\d+\]/.test(content);
  }

  /**
   * Get source reference indices from message content
   * @param content The message content
   * @returns Array of source indices found in content
   */
  getSourceIndices(content: string): number[] {
    const matches = content.match(/\[(\d+)\]/g) || [];
    return [...new Set(matches.map(m => parseInt(m.replace(/[\[\]]/g, ''), 10)))];
  }

  /**
   * Copy source content to clipboard
   * @param source The source to copy
   * @param event Click event to stop propagation
   */
  copySourceContent(source: any, event: Event): void {
    event.stopPropagation();
    const content = source.content || source.preview || '';
    const sourceName = source.sourceName || 'Source';
    const fullText = `Source: ${sourceName}\n\n${content}`;

    navigator.clipboard.writeText(fullText).then(() => {
      source._copied = true;
      this.cdr.markForCheck();
      setTimeout(() => {
        source._copied = false;
        this.cdr.markForCheck();
      }, COPY_FEEDBACK_DURATION_MS);
    }).catch(err => {
      console.error('Failed to copy source:', err);
    });
  }

  /**
   * Open source in knowledge graph view, navigating to /knowledge-graph with the node
   * highlighted.  nodeId takes priority; falls back to documentId as a graph node lookup key.
   * @param source The source to view in graph
   */
  viewSourceInGraph(source: any): void {
    const nodeId = source?.nodeId || source?.documentId;
    if (nodeId) {
      this.router.navigate(['/knowledge-graph'], { queryParams: { nodeId } });
    }
  }

  /**
   * Transform message content to include clickable source reference links
   * Converts [1], [2], etc. into clickable spans that highlight the corresponding source
   * @param message The message containing content and sources
   * @returns SafeHtml with clickable source references
   */
  getContentWithSourceLinks(message: UnifiedMessage): SafeHtml {
    if (!message.sources || message.sources.length === 0 || !message.content) {
      return this.getRenderedMarkdown(message);
    }

    // Render markdown first, then inject source reference links
    let content = this.markdownRenderer.renderMarkdown(message.content);

    // Replace [n] patterns with clickable links (1-indexed)
    content = content.replace(/\[(\d+)\]/g, (match, num) => {
      const index = parseInt(num, 10) - 1; // Convert to 0-indexed
      if (index >= 0 && index < message.sources!.length) {
        const source = message.sources![index];
        const tooltip = source.sourceName || `Source ${index + 1}`;
        return `<span class="source-ref-link" data-message-id="${message.id}" data-source-index="${index}" title="${this.escapeHtml(tooltip)}">[${num}]</span>`;
      }
      return match; // Return unchanged if index is out of bounds
    });

    return this.markdownRenderer.sanitizeAndTrust(content);
  }

  /**
   * Escape HTML special characters to prevent XSS
   * @param text The text to escape
   * @returns Escaped text safe for innerHTML
   */
  private escapeHtml(text: string): string {
    const div = document.createElement('div');
    div.textContent = text;
    return div.innerHTML;
  }

  /**
   * Check if message has source references that can be linked
   * @param message The message to check
   * @returns True if message has both content with [n] references and sources
   */
  hasLinkableSourceRefs(message: UnifiedMessage): boolean {
    if (!message.content || !message.sources || message.sources.length === 0) {
      return false;
    }
    return /\[\d+\]/.test(message.content);
  }

  /**
   * Check if message content contains tool use blocks or thinking tags from CLI transcripts.
   */
  hasToolBlocks(message: UnifiedMessage): boolean {
    if (!message.content) return false;
    return /\[tool:[^\]]+\]/.test(message.content) || /<thinking>/.test(message.content);
  }

  // ═══════════════════════════════════════════════════════════════════════════════
  // MARKDOWN RENDERING
  // ═══════════════════════════════════════════════════════════════════════════════

  // Keep only the latest content per message, including during streaming.
  private renderedMarkdownCache = new Map<string, { content: string; html: SafeHtml }>();
  private segmentCache = new Map<string, { content: string; isStreaming: boolean; toolUses?: ToolUseEvent[]; segments: MessageSegment[] }>();

  getRenderedMarkdown(message: UnifiedMessage): SafeHtml {
    const content = message.content || '';
    const cached = this.renderedMarkdownCache.get(message.id);
    // Plain markdown rendering does not depend on stream state.
    if (cached?.content === content) return cached.html;
    const html = this.markdownRenderer.renderMarkdownSafe(content);
    this.cacheLatest(this.renderedMarkdownCache, message.id, { content, html });
    return html;
  }

  getMessageSegments(message: UnifiedMessage): MessageSegment[] {
    const content = message.content || '';
    const isStreaming = !!message.isStreaming;
    // Only harness calls carry a status; other lanes echo their calls into the answer text.
    const calls = message.toolUses?.some(call => call.status) ? message.toolUses : undefined;
    const cached = this.segmentCache.get(message.id);
    if (cached?.content === content && cached.isStreaming === isStreaming && cached.toolUses === calls) {
      return cached.segments;
    }

    const segments = calls ? this.interleaveToolCalls(content, calls, isStreaming)
      : this.markdownRenderer.parseMessageSegments(content, isStreaming);
    // Appending a chunk need not re-render earlier text/thinking blocks. Reuse
    // their SafeHtml too, so Angular does not replace unchanged innerHTML nodes.
    segments.forEach((segment, index) => {
      const previous = cached?.segments[index];
      if (previous?.type === segment.type && previous.content === segment.content) {
        segment.renderedContent = previous.renderedContent;
      }
    });
    this.renderSegments(segments);
    this.cacheLatest(this.segmentCache, message.id, { content, isStreaming, toolUses: calls, segments });
    return segments;
  }

  /**
   * The answer with each harness tool call's card at the point in the text where it ran, as the
   * CLI prints the call's row between the text before and after it. Offsets count answer text
   * only, so a leading reasoning block stays above every card.
   */
  private interleaveToolCalls(content: string, calls: ToolUseEvent[], isStreaming: boolean): MessageSegment[] {
    let answerStart = 0;
    if (content.startsWith('<thinking>')) {
      const close = content.indexOf('</thinking>');
      answerStart = close < 0 ? content.length : close + '</thinking>'.length;
      if (content.startsWith('\n\n', answerStart)) answerStart += 2;
    }
    const answer = content.substring(answerStart);
    const segments = this.markdownRenderer.parseMessageSegments(content.substring(0, answerStart), isStreaming);
    let cursor = 0;
    const unique: ToolUseEvent[] = [];
    const positions = new Map<string, number>();
    for (const call of calls) {
      const previous = call.callId ? positions.get(call.callId) : undefined;
      if (previous === undefined) {
        if (call.callId) positions.set(call.callId, unique.length);
        unique.push(call);
      } else if (call.status === 'completed') {
        unique[previous] = { ...call, textOffset: unique[previous].textOffset ?? call.textOffset };
      }
    }
    unique.map((call, index) => ({ call, index, at: Math.min(Math.max(call.textOffset ?? answer.length, 0), answer.length) }))
      .sort((a, b) => a.at - b.at || a.index - b.index)
      .forEach(({ call, at }) => {
        segments.push(...this.markdownRenderer.parseMessageSegments(answer.substring(cursor, at), false));
        segments.push({ type: 'tool_call', content: '', toolCall: this.toolCallView(call, isStreaming) });
        cursor = at;
      });
    segments.push(...this.markdownRenderer.parseMessageSegments(answer.substring(cursor), isStreaming));
    return segments;
  }

  /** Tool call views by event: a completed call's highlighted sections render once. */
  private toolCallViews = new WeakMap<ToolUseEvent, ToolCallView>();

  private toolCallView(call: ToolUseEvent, isStreaming: boolean): ToolCallView {
    const cached = this.toolCallViews.get(call);
    // A call still open when its run stops renders as stopped, not running.
    if (cached && (cached.state === 'running') === (call.status !== 'completed' && isStreaming)) return cached;
    const view = this.markdownRenderer.renderToolCall(call, isStreaming, this.hostContext
      ? { sessionId: this.hostContext.chat.id, registrations: this.presentationRegistrations } : undefined);
    this.toolCallViews.set(call, view);
    return view;
  }

  private cacheLatest<T>(cache: Map<string, T>, id: string, value: T): void {
    cache.delete(id);
    cache.set(id, value);
    // Keep the cache strictly larger than the currently rendered message list so
    // change detection never thrashes and re-renders every message on each pass.
    const limit = Math.min(MAX_RENDER_CACHE_CEILING, Math.max(MAX_RENDER_CACHE_ENTRIES, this.messages.length + 100));
    while (cache.size > limit) {
      const oldest = cache.keys().next().value;
      if (oldest === undefined) break;
      cache.delete(oldest);
    }
  }

  // Segment positions/types stay stable as a stream grows. Content is not an
  // identity: using it would recreate the view on every token.
  trackBySegment(index: number, segment: MessageSegment): string {
    return `${index}:${segment.type}`;
  }

  /**
   * Pre-render text/thinking segments to sanitized HTML once and store the
   * result on the segment. The chat re-renders frequently (a 2s sync poll plus
   * streaming updates); running marked + highlight.js for every segment on
   * every change-detection pass was the main cause of multi-second chat loads.
   */
  private renderSegments(segments: MessageSegment[]): void {
    for (const segment of segments) {
      if (segment.renderedContent === undefined &&
          (segment.type === 'text' || segment.type === 'thinking')) {
        segment.renderedContent = this.markdownRenderer.renderMarkdownSafe(segment.content);
      }
    }
  }

  /**
   * trackBy for the message list. Without a stable identity Angular tears down
   * and rebuilds every message row (and its rendered markdown) whenever the
   * `messages` array is reassigned, e.g. on session load.
   */
  trackByMessageId(_index: number, message: UnifiedMessage): string {
    return message.id;
  }

  // ═════════════════════════════════════════════════════════════════════════════
  // CLI command selection (Session Configuration modal in the settings sidebar)
  // ═════════════════════════════════════════════════════════════════════════════

  /**
   * Menu selection sends the raw CLI form through the SAME sendMessage path —
   * no separate command channel, no client-side parsing. The CLI re-resolves,
   * validates, and persists the id; the outcome streams to the modal bus.
   */
  selectModel(modelId: string): void {
    if (this.transcriptReadOnly || this.lifecycleBusy) return;
    if (modelId.toLowerCase().startsWith('browser-webgpu:')) {
      this.userExplicitlyPickedModel = true;
      this.activateBrowserWebGpuModel(modelId.slice('browser-webgpu:'.length));
      return;
    } else if (this.browserWebGpuModelId) {
      this.exitBrowserWebGpuMode(false);
    }
    this.userExplicitlyPickedModel = true;
    const colon = modelId.indexOf(':');
    const pickedVendor = colon > 0 ? modelId.slice(0, colon) : this.selectedRouteState?.vendor;
    const pickedModel = colon > 0 ? modelId.slice(colon + 1) : modelId;
    this.selectedRouteState = {
      ...this.selectedRouteState,
      vendor: pickedVendor,
      vendorDisplay: colon > 0 ? pickedVendor : this.selectedRouteState?.vendorDisplay,
      model: pickedModel
    };
    // Header selection must not consume an unfinished composer draft or its files.
    const draft = this.userInput;
    const attachments = this.pendingAttachments;
    this.pendingAttachments = [];
    this.selectCliCommand('/model', modelId);
    this.userInput = draft;
    this.pendingAttachments = attachments;
    this.cdr.markForCheck();
  }

  selectThinking(value: string): void {
    if (this.transcriptReadOnly || this.lifecycleBusy) return;
    this.userExplicitlyPickedModel = true;
    this.selectedRouteState = {
      ...this.selectedRouteState,
      thinking: value || 'default'
    };
    const draft = this.userInput;
    const attachments = this.pendingAttachments;
    this.pendingAttachments = [];
    this.selectCliCommand('/thinking', value || 'default');
    this.userInput = draft;
    this.pendingAttachments = attachments;
    this.cdr.markForCheck();
  }

  get modelSelectorOutcome(): CommandOutcome | null {
    for (let i = this.messages.length - 1; i >= 0; i--) {
      const outcome = this.messages[i].commandOutcome;
      if (outcome && (outcome.data?.menu === 'model' || outcome.data?.menu === 'thinking'
        || ['/model', '/thinking'].includes(outcome.command?.split(/\s+/)[0] || ''))) return outcome;
    }
    return null;
  }

  /**
   * Role selection sends the raw CLI form through the same path as /model:
   * the CLI re-resolves against its role roster, validates, and persists the
   * choice durably for this session id + working directory.
   */
  selectRole(roleName: string): void {
    this.selectCliCommand('/role', roleName);
  }

  /**
   * Fast-mode toggle sends the raw CLI form; the CLI validates eligibility
   * against the same provider capability table and persists the toggle.
   */
  toggleFastMode(enabled: boolean): void {
    this.selectCliCommand('/fast', enabled ? 'on' : 'off');
  }

  /**
   * Ultracode toggle sends the raw CLI form; the CLI gates it on the Claude
   * Code route and persists the toggle the same way as /fast.
   */
  toggleUltracode(enabled: boolean): void {
    this.selectCliCommand('/ultracode', enabled ? 'on' : 'off');
  }

  /** Shared guard + send path for every CLI menu selection (model/role/fast/ultracode). */
  private selectCliCommand(command: string, argument: string): void {
    if (!argument || this.isStreaming || this.isLoading) return;
    this.userInput = command + ' ' + argument;
    this.sendMessage();
  }

  /**
   * Vendor account usage, requested through the same CLI /usage command the
   * terminal runs. It never enters the composer: the draft and attachments stay
   * exactly as the user left them.
   */
  vendorUsage: { command: string; text: string; ok: boolean } | null = null;
  vendorUsageLoading = false;
  usageAlarms: UsageRegressionAlarm[] = [];
  private dismissedUsageAlarmIds = new Set<string>();
  private static readonly DISMISSED_USAGE_ALARMS_KEY = 'kompile.chat.usage-alarms.dismissed';

  get visibleUsageAlarms(): UsageRegressionAlarm[] {
    return this.usageAlarms.filter(alarm => !this.dismissedUsageAlarmIds.has(alarm.id));
  }

  dismissUsageAlarm(id: string): void {
    if (!id) return;
    this.dismissedUsageAlarmIds.add(id);
    this.persistDismissedUsageAlarms();
    this.cdr.markForCheck();
  }

  dismissAllUsageAlarms(): void {
    for (const alarm of this.usageAlarms) {
      this.dismissedUsageAlarmIds.add(alarm.id);
    }
    this.persistDismissedUsageAlarms();
    this.cdr.markForCheck();
  }

  private loadDismissedUsageAlarms(): void {
    try {
      const raw = localStorage.getItem(UnifiedChatComponent.DISMISSED_USAGE_ALARMS_KEY);
      if (!raw) return;
      const parsed = JSON.parse(raw);
      if (Array.isArray(parsed)) {
        this.dismissedUsageAlarmIds = new Set(parsed.filter((v): v is string => typeof v === 'string'));
      }
    } catch {
      this.dismissedUsageAlarmIds = new Set();
    }
  }

  private persistDismissedUsageAlarms(): void {
    try {
      // Bound stored dismissals to the newest 64 alarm ids so localStorage stays tiny.
      const kept = Array.from(this.dismissedUsageAlarmIds).slice(-64);
      localStorage.setItem(UnifiedChatComponent.DISMISSED_USAGE_ALARMS_KEY, JSON.stringify(kept));
    } catch {
      // Best-effort UI preference only.
    }
  }

  showUsageAlarms(): void {
    if (this.transcriptReadOnly || (this.lifecycleBusy && !this.isStreaming) || !this.selectedAgent) return;
    const draft = this.userInput;
    const attachments = this.pendingAttachments;
    this.pendingAttachments = [];
    this.userInput = '/cost alarms';
    try {
      this.sendMessage();
    } finally {
      this.pendingAttachments = attachments;
      this.userInput = draft;
    }
  }

  showVendorUsage(): void {
    if (this.vendorUsageLoading || this.transcriptReadOnly || this.lifecycleBusy && !this.isStreaming) return;
    const revision = this.lifecycleRevision;
    this.vendorUsageLoading = true;
    this.vendorUsage = null;
    // Send untouched, so the CLI resolves the current account and reports its
    // own errors. The draft is restored afterwards for a failed lookup only
    // when sendMessage() left it behind.
    const draft = this.userInput;
    const attachments = this.pendingAttachments;
    this.pendingAttachments = [];
    this.userInput = '/usage';
    try {
      this.sendMessage();
    } finally {
      this.pendingAttachments = attachments;
      this.userInput = draft;
    }
    if (this.liveControlsReady && this.isStreaming) return; // reply arrives via applyCommandReply
    // Between runs /usage resolves as a command-only turn.
    let settled = false;
    let timeoutId: number | undefined;
    const poll = window.setInterval(() => {
      if (this.harnessViewDestroyed || revision !== this.lifecycleRevision) {
        settled = true;
        window.clearInterval(poll);
        if (timeoutId !== undefined) window.clearTimeout(timeoutId);
        this.vendorUsageLoading = false;
        this.cdr.markForCheck();
        return;
      }
      const outcome = this.latestUsageOutcome();
      if (outcome) {
        settled = true;
        window.clearInterval(poll);
        if (timeoutId !== undefined) window.clearTimeout(timeoutId);
        this.vendorUsage = { command: '/usage', text: outcome.text ?? '', ok: outcome.ok };
        this.vendorUsageLoading = false;
        this.cdr.markForCheck();
      }
    }, 150);
    timeoutId = window.setTimeout(() => {
      if (settled) return;
      settled = true;
      window.clearInterval(poll);
      if (this.harnessViewDestroyed || revision !== this.lifecycleRevision) return;
      if (this.vendorUsageLoading && this.vendorUsage === null) {
        this.vendorUsage = { command: '/usage', text: 'Vendor usage lookup did not return in time. Try again.', ok: false };
        this.vendorUsageLoading = false;
        this.cdr.markForCheck();
      }
    }, 15000);
  }

  /** Latest persisted /usage outcome for this conversation; only this session's is shown. */
  private latestUsageOutcome(): CommandOutcome | null {
    for (let i = this.messages.length - 1; i >= 0; i--) {
      const outcome = this.messages[i].commandOutcome;
      if (outcome && (outcome.command === '/usage' || outcome.command?.split(/\s+/)[0] === '/usage')) return outcome;
    }
    return null;
  }

  /**
   * Run CLI /cost session (or /cost quota session) without touching the user's composer draft or
   * pending attachments, so the user can inspect this chat's session/model/subagent quota % in one click.
   */
  showSessionCostQuota(quotaOnly = false): void {
    if (this.transcriptReadOnly || (this.lifecycleBusy && !this.isStreaming) || !this.selectedAgent) return;
    const draft = this.userInput;
    const attachments = this.pendingAttachments;
    this.pendingAttachments = [];
    this.userInput = quotaOnly ? '/cost quota session' : '/cost session';
    try {
      this.sendMessage();
    } finally {
      this.pendingAttachments = attachments;
      this.userInput = draft;
    }
  }

  readonly isCostCommand = isCostCommand;
  readonly isDashboardCommand = isDashboardCommand;

  /** A CLI /cost outcome shown in the transcript: rendered as a report, not as raw system text. */
  isCostReport(message: UnifiedMessage): boolean {
    return message.role === 'system' && isCostCommand(message.commandOutcome?.command);
  }

  /** A CLI /dashboard or /timeline outcome shown in the transcript: rendered as a dashboard report. */
  isDashboardReport(message: UnifiedMessage): boolean {
    return message.role === 'system' && isDashboardCommand(message.commandOutcome?.command);
  }

  /** Keep the visible panel in step with a second /usage typed in the composer. */
  private trackUsageOutcomes(): void {
    const outcome = this.latestUsageOutcome();
    if (outcome && (!this.vendorUsage || this.vendorUsage.text !== outcome.text)) {
      this.vendorUsage = { command: '/usage', text: outcome.text ?? '', ok: outcome.ok };
      if (this.vendorUsageLoading) { this.vendorUsageLoading = false; }
    }
  }

  /** Welcome action focuses the model dropdown above the conversation. */
  openWelcomeModelPicker(): void {
    this.modelSelector?.focus();
  }

  /**
   * Reflect an applied CLI /model selection in the existing current-model
   * display (the header context-usage tooltip shows the budget's model).
   * Window/token numbers stay as last fetched until the next budget refresh.
   */
  private applySessionModel(model: string): void {
    if (!model) return;
    const changed = !this.contextBudget || this.contextBudget.model !== model;
    if (this.contextBudget && changed) {
      this.contextBudget = { ...this.contextBudget, model };
      this.cdr.markForCheck();
    }
    if (changed) {
      this.refreshContextBudget(true);
    }
  }

  /**
   * Latest menu snapshots per CLI menu kind, from the most recent command
   * outcome carrying that payload. Seeds the command-config modal. Scope
   * defaults to session when the CLI payload omits it.
   */
  private latestMenu(kind: 'model' | 'thinking' | 'role' | 'fast' | 'ultracode' | 'reminders' | 'loops' | 'queue' | 'continue' | 'judge',
                     scope?: 'project'): CommandEventData | null {
    for (let i = this.messages.length - 1; i >= 0; i--) {
      const data = this.messages[i].commandOutcome?.data;
      if (data?.menu !== kind) continue;
      if (scope === 'project' ? data.scope === 'project' : data.scope !== 'project') return data;
    }
    return null;
  }

  /**
   * Open the session configuration modal. View-state reads only — safe to open
   * mid-stream; the dialog's own busy() guard freezes actions while a turn runs.
   */
  openCommandConfig(): void {
    if (this.managedEmbedding) return; // This generic dialog allows role/tool/workspace changes.
    if (!this.selectedAgent) return;
    const data: CommandConfigDialogData = {
      modelMenu: this.latestMenu('model'),
      roleMenu: this.latestMenu('role'),
      fastMenu: this.latestMenu('fast'),
      ultracodeMenu: this.latestMenu('ultracode'),
      reminders: this.latestMenu('reminders'),
      remindersGlobal: this.latestMenu('reminders', 'project'),
      loops: this.latestMenu('loops'),
      loopsGlobal: this.latestMenu('loops', 'project'),
      queue: this.latestMenu('queue'),
      continueMenu: this.latestMenu('continue'),
      judgeMenu: this.latestMenu('judge'),
      sessionId: this.currentSession?.id,
      workingDirectory: this.agentWorkingDirectory(),
      busy: () => this.isStreaming || this.isLoading || this.lifecycleBusy || this.transcriptReadOnly || this.isCompacting,
      liveSession: () => this.liveControlsReady,
      dispatch: (commandLine: string) => {
        this.userInput = commandLine;
        this.sendMessage();
      },
      selectRole: (roleName: string) => this.selectRole(roleName),
      toggleFastMode: (enabled: boolean) => this.toggleFastMode(enabled),
      toggleUltracode: (enabled: boolean) => this.toggleUltracode(enabled),
      clearConversation: () => this.performConversationClear(),
      routeUpdated: () => this.modelSelector?.refreshModels()
    };
    this.dialog.open(CommandConfigDialogComponent, {
      width: '560px',
      autoFocus: 'first-tabbable',
      data
    });
  }

  /** Working directory passed to chat requests (project-scoped CLI state). */
  private agentWorkingDirectory(): string | undefined {
    return this.hostContext?.workingDirectory || this.workingDirectory;
  }
  /**
   * Header gear hook (app.component): the gear opens this dialog in place so the
   * stream is never torn down by clicking away.
   */
  private registerSessionConfigOpener(): void {
    if (this.managedEmbedding) return;
    if (this.viewActive !== false) (window as any).__kompileOpenSessionConfig = this.sessionConfigOpener;
  }

  private unregisterSessionConfigOpener(): void {
    if ((window as any).__kompileOpenSessionConfig === this.sessionConfigOpener)
      delete (window as any).__kompileOpenSessionConfig;
  }

  /**
   * Browser-side /clear hand-off: the CLI resolved the command; the browser
   * starts a fresh chat (new session id → clean durable state on the CLI side,
   * while queue and reminders persist by design).
   */
  private performConversationClear(): void {
    this.clearOutcomeArmed = true;
  }

  // Web-supported builtins from ChatCommandCatalog, not an execution allowlist. Unknown commands and skills
  // still go through sendMessage unchanged; the CLI owns validation and dispatch. Descriptions are the CLI's
  // ChatCompleter text, so a command reads the same in both front ends.
  readonly slashCommands = [
    { command: '/help', description: 'Show help message' },
    { command: '/usage', description: 'Show vendor account credits, usage windows and reset times' },
    { command: '/cost', description: 'Model requests and dollar cost (or quota windows), drillable by subagents/main and agent/model/vendor/account (default 24h)' },
    { command: '/model', description: 'Switch or show model' },
    { command: '/role', description: 'Show or assign role' },
    { command: '/fast', description: 'Toggle premium fast mode (supported models only)' },
    { command: '/ultracode', description: 'Toggle Claude Code ultracode workflows (Claude Code route only)' },
    { command: '/skills', description: 'List available skills' }
  ];
  // Process commands: the live harness answers them mid-run (WebHarnessControls.command); between runs the CLI
  // answers from the processes this session's runs recorded and those other sessions share (WebCommandResolver).
  readonly liveSlashCommands = [
    { command: '/processes', description: 'Show processes & subagents' },
    { command: '/activity', description: 'Show local work or the live project-agent dashboard' },
    { command: '/process-output', description: 'View process output' },
    { command: '/process-status', description: 'Show process or watcher status' },
    { command: '/process-kill', description: 'Kill a running process' },
    { command: '/process-monitors', description: 'List or cancel process monitors' },
    { command: '/jobs', description: 'List background jobs' },
    { command: '/jobs-remove', description: 'Remove a background job' },
    { command: '/jobs-clear', description: 'Clear all jobs' }
  ];
  // Task, progress and subagent reports: web-supported in ChatCommandCatalog and answered from the CLI's own
  // stores between runs. Autocomplete only (not welcome chips); descriptions are ChatCompleter's. Used, with the
  // two lists above, only when the harness capabilities carry no command catalog (an older CLI).
  readonly reportSlashCommands = [
    { command: '/todos', description: 'Show todo list' },
    { command: '/todos-ongoing', description: 'Show pending + in-progress tasks' },
    { command: '/todos-completed', description: 'Show completed tasks' },
    { command: '/todos-canceled', description: 'Show cancelled tasks' },
    { command: '/progress-reports', description: 'Show the last n agent progress reports (default 1)' },
    { command: '/progress-reports-subagents', description: 'Show the last n subagent progress reports (default 1)' },
    { command: '/dashboard-tasks', description: 'Task counts, the task list and the subagent runs this chat launched' },
    { command: '/subagents', description: 'Saved durable child conversations: saved, show <id>, resume <JSON>' },
    { command: '/subagent-config', description: 'Configure subagent concurrency, model bans and failover' },
    { command: '/process-enforcer', description: 'Configure process enforcer toggle and regex bans for process/shell commands' },
    { command: '/build-enforcer', description: 'Configure build enforcer toggle and regex bans for build commands' },
    { command: '/subagent-breakdown', description: "Where a subagent's tokens came from: startup, skills, tool loads, results" },
    { command: '/process-logs', description: 'Browse, tail, page, search, or grep managed process & runtime logs' },
    { command: '/test-milestones', description: 'Recent session test milestones (auto capture + agent records)' },
    { command: '/gc', description: 'Garbage-collect stores: report/run/compress/chats/purge/memory/pin/unpin/restore' },
    { command: '/dashboard-disk', description: 'Disk space breakdown under ~/.kompile and cache subdirectories' }
  ];
  slashMenuOpen = false;
  slashSelectedIndex = 0;

  get slashSuggestions(): Array<{ command: string; description: string; subcommands?: HarnessSlashSubcommand[]; isSubcommand?: boolean; parentCommand?: string }> {
    if (this.managedEmbedding || !this.slashMenuOpen || this.isLoading || !this.selectedAgent
        || (this.isStreaming && !this.liveControlsReady)) return [];
    if (/^\/[a-z-]*$/i.test(this.userInput)) {
      const prefix = this.userInput.toLowerCase();
      return this.slashMenuItems.filter(item => item.command.startsWith(prefix));
    }
    const subMatch = /^\/([a-z][a-z-]*)\s+([^\s]*)$/i.exec(this.userInput);
    if (!subMatch) return [];
    const cmdName = '/' + subMatch[1].toLowerCase();
    const argPrefix = subMatch[2].toLowerCase();
    const parent = this.slashMenuItems.find(item => item.command === cmdName);
    if (!parent?.subcommands?.length) return [];
    return parent.subcommands
      .filter(sub => sub.name.toLowerCase().startsWith(argPrefix))
      .map(sub => ({
        command: `${parent.command} ${sub.name}`,
        description: sub.description,
        isSubcommand: true,
        parentCommand: parent.command
      }));
  }

  /** Parent command name when the slash modal is currently showing subcommands (e.g. '/sources'). */
  get slashSubcommandParent(): string | null {
    const first = this.slashSuggestions[0];
    return first?.isSubcommand ? (first.parentCommand ?? null) : null;
  }

  /**
   * Every command the menu offers: the CLI's catalog from the harness capabilities (live controls first,
   * since they answer mid-run), else the built-in lists.
   */
  get slashMenuItems(): Array<{ command: string; description: string; subcommands?: HarnessSlashSubcommand[] }> {
    const catalog = this.agentService.harnessCommands ?? [];
    if (!catalog.length) return [...this.liveSlashCommands, ...this.slashCommands, ...this.reportSlashCommands];
    return [...catalog.filter(item => item.live), ...catalog.filter(item => !item.live)]
      .map(item => ({
        command: item.command,
        description: item.description,
        ...(item.subcommands?.length ? { subcommands: item.subcommands } : {})
      }));
  }

  dismissSlashMenu(): void {
    this.slashMenuOpen = false;
    this.graphMentionOpen = false;
    this.cdr.markForCheck();
  }

  private activeGraphMentionToken(): { sigil: '@' | '#'; query: string; start: number; end: number } | null {
    if (!this.oneOffMode || !this.graphMentionOpen || this.oneOffGraphItems.length === 0) return null;
    const text = this.userInput || '';
    const el = this.chatTextarea?.nativeElement;
    const cursor = el && typeof el.selectionStart === 'number' ? el.selectionStart : text.length;
    const before = text.slice(0, cursor);
    const match = /(^|[\s,(])([@#])([A-Za-z0-9_.:-]*)$/.exec(before);
    if (!match) return null;
    const sigil = match[2] as '@' | '#';
    const query = match[3] || '';
    const start = before.length - 1 - query.length;
    return { sigil, query, start, end: cursor };
  }

  get graphMentionSuggestions(): Array<{ kind: 'entity' | 'relation'; name: string; detail?: string; count?: number }> {
    if (this.slashSuggestions.length) return [];
    const token = this.activeGraphMentionToken();
    if (!token) return [];
    const wantKind = token.sigil === '@' ? 'entity' : 'relation';
    const q = token.query.toLowerCase();
    const pool = this.oneOffGraphItems.filter(item => item.kind === wantKind);
    if (!q) return pool.slice(0, 10);
    const starts: typeof pool = [];
    const contains: typeof pool = [];
    for (const item of pool) {
      const lower = item.name.toLowerCase();
      if (lower.startsWith(q)) starts.push(item);
      else if (lower.includes(q)) contains.push(item);
      if (starts.length >= 10) break;
    }
    return [...starts, ...contains].slice(0, 10);
  }

  selectGraphMention(item: { kind: 'entity' | 'relation'; name: string }): void {
    const token = this.activeGraphMentionToken();
    const text = this.userInput || '';
    if (token) {
      const before = text.slice(0, token.start);
      const after = text.slice(token.end);
      const spacer = after.startsWith(' ') ? '' : ' ';
      this.userInput = `${before}${item.name}${spacer}${after}`;
      const nextPos = before.length + item.name.length + spacer.length;
      setTimeout(() => {
        const el = this.chatTextarea?.nativeElement;
        if (el) {
          el.focus();
          el.setSelectionRange(nextPos, nextPos);
        }
      }, 0);
    } else {
      this.userInput = `${text}${item.name} `;
    }
    this.graphMentionOpen = false;
    this.graphMentionSelectedIndex = 0;
    this.cdr.markForCheck();
  }

  selectSlashCommand(command: string): void {
    if (this.managedEmbedding) return;
    this.userInput = command + ' ';
    this.dismissSlashMenu();
  }

  openSubcommands(command: string, event?: Event): void {
    event?.stopPropagation();
    if (this.managedEmbedding) return;
    this.userInput = command + ' ';
    this.slashMenuOpen = true;
    this.slashSelectedIndex = 0;
    this.cdr.markForCheck();
  }

  handleKeydown(event: KeyboardEvent): void {
    if (event.isComposing || event.repeat) return;
    const suggestions = this.slashSuggestions;
    if (suggestions.length && !event.shiftKey && !event.ctrlKey && !event.metaKey && !event.altKey) {
      if (event.key === 'Escape') {
        event.preventDefault();
        event.stopPropagation();
        this.dismissSlashMenu();
        return;
      }
      if (event.key === 'ArrowDown' || event.key === 'ArrowUp') {
        event.preventDefault();
        this.slashSelectedIndex = (this.slashSelectedIndex
          + (event.key === 'ArrowDown' ? 1 : -1) + suggestions.length) % suggestions.length;
        this.cdr.detectChanges();
        const input = event.target as HTMLElement | null;
        input?.parentElement?.querySelector('[role="option"][aria-selected="true"]')
          ?.scrollIntoView({ block: 'nearest' });
        return;
      }
      if (event.key === 'Enter' || event.key === 'Tab') {
        event.preventDefault();
        const selected = suggestions[this.slashSelectedIndex];
        if (event.key === 'Tab' && !selected.isSubcommand && selected.subcommands?.length) {
          this.openSubcommands(selected.command);
        } else {
          this.selectSlashCommand(selected.command);
        }
        return;
      }
    }
    const graphSuggestions = this.graphMentionSuggestions;
    if (graphSuggestions.length && !event.shiftKey && !event.ctrlKey && !event.metaKey && !event.altKey) {
      if (event.key === 'Escape') {
        event.preventDefault();
        event.stopPropagation();
        this.graphMentionOpen = false;
        this.cdr.markForCheck();
        return;
      }
      if (event.key === 'ArrowDown' || event.key === 'ArrowUp') {
        event.preventDefault();
        this.graphMentionSelectedIndex = (this.graphMentionSelectedIndex
          + (event.key === 'ArrowDown' ? 1 : -1) + graphSuggestions.length) % graphSuggestions.length;
        this.cdr.detectChanges();
        return;
      }
      if (event.key === 'Enter' || event.key === 'Tab') {
        event.preventDefault();
        const picked = graphSuggestions[this.graphMentionSelectedIndex];
        if (picked) this.selectGraphMention(picked);
        return;
      }
    }
    if (event.key === 'Enter' && !event.shiftKey && !event.ctrlKey && !event.metaKey && !event.altKey) {
      event.preventDefault();
      this.sendMessage();
    } else if (event.key === 'Escape' && this.isStreaming) {
      event.preventDefault();
      this.cancelStreaming();
    }
  }

  onUserInputChange(value: string): void {
    this.userInput = value;
    this.inputValidationError = null;
    this.slashMenuOpen = true;
    this.slashSelectedIndex = 0;
    if (this.oneOffMode && this.oneOffGraphItems.length > 0) {
      this.graphMentionOpen = true;
      this.graphMentionSelectedIndex = 0;
    }
    this.cdr.markForCheck();
  }

  private scrollToBottom(): void {
    const forcePin = this.scrollForcePin;
    this.scrollForcePin = false;
    try {
      if (this.stickyScroll) {
        if (forcePin) {
          this.stickyScroll.pinToBottom();
        } else {
          this.stickyScroll.scrollIfPinned();
        }
        return;
      }
      if (this.conversationArea?.nativeElement) {
        const element = this.conversationArea.nativeElement;
        element.scrollTop = element.scrollHeight;
      }
    } catch (err) {
      // Ignore scroll errors
    }
  }

  private generateSessionId(): string {
    // randomUUID requires a secure context; getRandomValues also works on plain-HTTP hosts.
    if (typeof crypto.randomUUID === 'function') return crypto.randomUUID();
    const bytes = crypto.getRandomValues(new Uint8Array(16));
    bytes[6] = (bytes[6] & 0x0f) | 0x40;
    bytes[8] = (bytes[8] & 0x3f) | 0x80;
    const hex = Array.from(bytes, byte => byte.toString(16).padStart(2, '0')).join('');
    return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`;
  }

  private generateId(): string {
    return Date.now().toString(36) + Math.random().toString(36).substring(2);
  }

  isMeasuredMetric(value: unknown): value is number {
    return typeof value === 'number' && Number.isFinite(value) && value >= 0;
  }

  formatDuration(ms?: number | null): string {
    if (!this.isMeasuredMetric(ms)) return 'Unknown';
    if (ms < MILLISECONDS_PER_SECOND) return `${ms}ms`;
    return `${(ms / MILLISECONDS_PER_SECOND).toFixed(1)}s`;
  }

  formatThroughput(tps: number): string {
    if (!this.isMeasuredMetric(tps)) return '';
    if (tps >= THOUSAND) return `${(tps / THOUSAND).toFixed(1)}k tok/s`;
    return `${tps.toFixed(1)} tok/s`;
  }

  getToolsDurationMs(message: UnifiedMessage): number | null {
    const explicit = message?.tokenMetrics?.toolsDurationMs;
    if (this.isMeasuredMetric(explicit) && explicit > 0) return explicit;
    if (!message?.toolUses?.length) return null;
    let total = 0;
    for (const call of message.toolUses) {
      if (this.isMeasuredMetric(call?.durationMs) && call.durationMs > 0) {
        total += call.durationMs;
      }
    }
    return total > 0 ? total : null;
  }

  private sumOptionalMetrics(a?: number, b?: number): number | undefined {
    const hasA = this.isMeasuredMetric(a);
    const hasB = this.isMeasuredMetric(b);
    if (!hasA && !hasB) return undefined;
    return (hasA ? a! : 0) + (hasB ? b! : 0);
  }

  getSessionTokenUsage(): { totalInput: number; totalOutput: number; totalTokens: number } {
    let totalInput = 0;
    let totalOutput = 0;
    for (const msg of this.messages) {
      if (msg.tokenMetrics) {
        totalInput += msg.tokenMetrics.inputTokens || 0;
        totalOutput += msg.tokenMetrics.outputTokens || 0;
      }
    }
    return { totalInput, totalOutput, totalTokens: totalInput + totalOutput };
  }

  formatTokenCount(count: number): string {
    if (count >= MILLION) return `${(count / MILLION).toFixed(1)}M`;
    if (count >= THOUSAND) return `${(count / THOUSAND).toFixed(1)}k`;
    return count.toString();
  }

  // ═══════════════════════════════════════════════════════════════════════════════
  // MESSAGE ACTIONS (Backend-Driven Pattern)
  // ═══════════════════════════════════════════════════════════════════════════════
  // All actions use message IDs to fetch full content from backend when available.
  // This ensures actions operate on complete content even if display is truncated.

  /**
   * Copy message content to clipboard.
   * If dbId is available, fetches full content from backend first.
   *
   * @param content Rendered content (fallback if no dbId or fetch fails)
   * @param index Message index for UI feedback
   * @param dbId Optional database message ID for fetching full content
   */
  copyMessage(content: string, index: number, dbId?: number): void {
    if (dbId && dbId > 0) {
      this.chatHistoryService.getMessageContent(dbId).subscribe({
        next: (fullContent) => this.copyToClipboard(fullContent, index),
        error: () => this.copyToClipboard(content, index) // Fallback
      });
    } else {
      this.copyToClipboard(content, index);
    }
  }

  get voicePlaybackSettings(): VoicePlaybackSettings {
    return this.realTimeAudioService?.settings ?? { ...DEFAULT_VOICE_PLAYBACK_SETTINGS };
  }

  get voicePlaybackEnabled(): boolean {
    return Boolean(this.realTimeAudioService?.enabled);
  }

  get voicePlaybackStatus(): VoicePlaybackStatus | null {
    return this.realTimeAudioService?.status ?? null;
  }

  get voicePlaybackStatusLoading(): boolean {
    return Boolean(this.realTimeAudioService?.statusLoading$.value);
  }

  get voiceModelsForSelectedEngine(): VoiceModelOption[] {
    const svc = this.realTimeAudioService;
    if (!svc) return [];
    return svc.getModelsForEngine(svc.settings.engine);
  }

  get kokoroVoiceOptions(): string[] {
    return this.realTimeAudioService?.getKokoroVoices() ?? [];
  }

  get voicePeerOptions(): VoicePeerOption[] {
    return this.realTimeAudioService?.status?.peers ?? [];
  }

  get voicePlaybackReadyForSelectedMode(): boolean {
    const status = this.voicePlaybackStatus;
    if (!status) return false;
    const mode = this.voicePlaybackSettings.executionMode;
    if (mode === 'peer') return Boolean(status.peerAvailable);
    if (mode === 'local') return Boolean(status.localRuntimeInstalled);
    if (mode === 'staging') return Boolean(status.stagingReachable);
    return Boolean(status.ready);
  }

  onVoiceExecutionModeChange(executionMode: VoiceExecutionMode): void {
    const svc = this.realTimeAudioService;
    if (!svc) return;
    const patch: Partial<VoicePlaybackSettings> = { executionMode };
    if (executionMode === 'peer' && !svc.settings.peer) {
      const firstPeer = this.voicePeerOptions[0]?.name || '';
      if (firstPeer) {
        patch.peer = firstPeer;
      }
    }
    svc.updateSettings(patch);
    this.cdr.markForCheck();
  }

  onVoicePeerChange(peer: string): void {
    this.realTimeAudioService?.updateSettings({ peer });
    this.cdr.markForCheck();
  }

  openPeersPage(): void {
    this.router?.navigate(['/sources'], { queryParams: { tab: 'peers' } });
  }

  onVoicePlaybackToggle(enabled: boolean): void {
    const svc = this.realTimeAudioService;
    if (!svc) return;
    svc.setEnabled(enabled);
    if (!enabled) {
      this.speakingMessageIndex = null;
    } else {
      void svc.refreshStatus().finally(() => this.cdr.markForCheck());
    }
    this.cdr.markForCheck();
  }

  onVoiceEngineChange(engine: VoicePlaybackEngine): void {
    this.realTimeAudioService?.setEngine(engine);
    this.cdr.markForCheck();
  }

  onVoiceModelChange(modelId: string): void {
    this.realTimeAudioService?.updateSettings({ model: modelId });
    this.cdr.markForCheck();
  }

  onVoiceNameChange(voice: string): void {
    this.realTimeAudioService?.updateSettings({ voice });
    this.cdr.markForCheck();
  }

  onVoiceSpeedChange(speed: number): void {
    const numeric = Number(speed);
    if (Number.isFinite(numeric)) {
      this.realTimeAudioService?.updateSettings({ speed: numeric });
      this.cdr.markForCheck();
    }
  }

  onVoiceAutoPlayToggle(autoPlay: boolean): void {
    this.realTimeAudioService?.updateSettings({ autoPlay });
    this.cdr.markForCheck();
  }

  refreshVoicePlaybackStatus(): void {
    const svc = this.realTimeAudioService;
    if (!svc) return;
    this.cdr.markForCheck();
    void svc.refreshStatus().finally(() => this.cdr.markForCheck());
  }

  openLocalRuntimeDownload(): void {
    this.router?.navigate(['/sources'], { queryParams: { tab: 'sources', kind: 'local-runtime' } });
  }

  openLocalModelsPage(): void {
    this.router?.navigate(['/models']);
  }

  testVoicePlayback(): void {
    const svc = this.realTimeAudioService;
    if (!svc || !svc.enabled) return;
    const id = 'voice-test';
    if (svc.isSpeaking(id)) {
      svc.stop();
      this.speakingMessageIndex = null;
      this.cdr.markForCheck();
      return;
    }
    this.speakingMessageIndex = -1;
    this.cdr.markForCheck();
    void svc.speak(id, 'Kompile local voice playback is ready.').then(() => {
      if (this.speakingMessageIndex === -1) {
        this.speakingMessageIndex = null;
      }
      if (svc.error$.value) {
        this.snackBar?.open(svc.error$.value, 'Dismiss', { duration: 5000 });
      }
      this.cdr.markForCheck();
    });
  }

  /**
   * Stream real-time TTS audio for an assistant message via the Kompile Web Harness audio endpoint.
   */
  toggleSpeakMessage(content: string, index: number): void {
    const svc = this.realTimeAudioService;
    if (!svc || !svc.enabled) {
      return;
    }
    const id = `msg-${index}`;
    if (this.speakingMessageIndex === index || svc.isSpeaking(id)) {
      svc.stop();
      this.speakingMessageIndex = null;
      this.cdr.markForCheck();
      return;
    }
    this.speakingMessageIndex = index;
    this.cdr.markForCheck();
    void svc.speak(id, content).then(() => {
      if (this.speakingMessageIndex === index) {
        this.speakingMessageIndex = null;
      }
      if (svc.error$.value) {
        this.snackBar?.open(svc.error$.value, 'Dismiss', { duration: 5000 });
      }
      this.cdr.markForCheck();
    });
  }

  isSpeakingMessage(index: number): boolean {
    return this.speakingMessageIndex === index;
  }

  /** Public alias so the template can call it directly (e.g. tool-use copy button) */
  copyToClipboardPublic(content: string, index: number): void {
    this.copyToClipboard(content, index);
  }

  private copyToClipboard(content: string, index: number): void {
    navigator.clipboard.writeText(content).then(() => {
      this.copiedIndex = index;
      setTimeout(() => this.copiedIndex = null, COPY_FEEDBACK_DURATION_MS);
    }).catch(err => {
      console.error('Failed to copy:', err);
    });
  }

  /**
   * Fork conversation from a specific message.
   * Creates a new session with all messages up to and including the fork point.
   *
   * @param messageIndex Index of message to fork from
   */
  forkFromMessage(messageIndex: number): void {
    if (this.lifecycleBusy || this.sessionChat || this.transcriptReadOnly) return;
    const revision = this.invalidateLifecycle();
    const message = this.messages[messageIndex];

    // Validate message has been saved
    if (!message.dbId || message.dbId === 0) {
      console.warn('Cannot fork: message not yet saved to database');
      // Fallback: use local messages
      this.createForkFromLocalMessages(messageIndex);
      return;
    }

    if (!this.currentSession) {
      console.warn('Cannot fork: no active session');
      return;
    }

    // Fetch full messages from backend up to fork point
    this.chatHistoryService.getMessagesUntil(this.currentSession.id, message.dbId).subscribe({
      next: (fullMessages) => {
        if (!this.lifecycleIsCurrent(revision)) return;
        this.createForkFromBackendMessages(fullMessages);
      },
      error: (err) => {
        console.error('Failed to fetch messages for fork:', err);
        if (!this.lifecycleIsCurrent(revision)) return;
        // Fallback to local messages
        this.createForkFromLocalMessages(messageIndex);
      }
    });
  }

  private createForkFromBackendMessages(backendMessages: ChatMessageDto[]): void {
    this.invalidateLifecycle();
    // Create new session with messages from backend
    const forkSession: ChatSession = {
      id: this.generateSessionId(),
      name: `Fork: ${this.currentSession?.name || 'Chat'}`,
      messages: backendMessages.map(msg => ({
        id: this.generateId(),
        dbId: msg.id,
        role: msg.role.toLowerCase() as 'user' | 'assistant' | 'system',
        content: msg.content,
        timestamp: msg.createdAt ? new Date(msg.createdAt) : new Date()
      })),
      createdAt: new Date().toISOString(),
      updatedAt: new Date().toISOString(),
      agentName: this.currentSession?.agentName
    };

    this.sessions.unshift(forkSession);
    this.currentSession = forkSession;
    this.messages = [...forkSession.messages];
    this.agentSession = null; // Reset agent session for forked chat
    this.saveSessions();
    this.shouldScrollToBottom = true;
    this.updateMonitorSubscription();
  }

  private createForkFromLocalMessages(messageIndex: number): void {
    this.invalidateLifecycle();
    // Fork using local messages up to the specified index
    const forkedMessages = this.messages.slice(0, messageIndex + 1).map(msg => ({
      ...msg,
      id: this.generateId() // Generate new client IDs
    }));

    const forkSession: ChatSession = {
      id: this.generateSessionId(),
      name: `Fork: ${this.currentSession?.name || 'Chat'}`,
      messages: forkedMessages,
      createdAt: new Date().toISOString(),
      updatedAt: new Date().toISOString(),
      agentName: this.currentSession?.agentName
    };

    this.sessions.unshift(forkSession);
    this.currentSession = forkSession;
    this.messages = [...forkedMessages];
    this.agentSession = null;
    this.saveSessions();
    this.shouldScrollToBottom = true;
    this.updateMonitorSubscription();
  }

  /**
   * Regenerate a message (send the preceding user message again).
   * Creates a new assistant response.
   *
   * @param messageIndex Index of assistant message to regenerate
   */
  regenerateMessage(messageIndex: number): void {
    if (this.lifecycleBusy || this.transcriptReadOnly) return;
    const message = this.messages[messageIndex];

    if (message.role !== 'assistant') {
      console.warn('Can only regenerate assistant messages');
      return;
    }

    // Find the preceding user message
    let userMessageIndex = messageIndex - 1;
    while (userMessageIndex >= 0 && this.messages[userMessageIndex].role !== 'user') {
      userMessageIndex--;
    }

    if (userMessageIndex < 0) {
      console.warn('No user message found to regenerate from');
      return;
    }

    const userMessage = this.messages[userMessageIndex];

    // Remove messages from the regeneration point onwards
    this.messages = this.messages.slice(0, messageIndex);
    this.updateCurrentSession();

    // Resend the user message to get a new response
    this.sendAgentMessage(userMessage.content);
  }

  /**
   * Edit and resend a user message.
   * Removes subsequent messages and creates a new conversation branch.
   *
   * @param messageIndex Index of user message to edit
   * @param newContent New content for the message
   */
  editMessage(messageIndex: number, newContent: string): void {
    if (this.lifecycleBusy || this.transcriptReadOnly) return;
    newContent = newContent.trim();
    const message = this.messages[messageIndex];

    if (message.role !== 'user') {
      console.warn('Can only edit user messages');
      return;
    }

    if (!newContent.trim()) {
      console.warn('Cannot set empty content');
      return;
    }

    // Remove messages from this point onwards
    this.messages = this.messages.slice(0, messageIndex);

    // Add edited message
    const editedMessage: UnifiedMessage = {
      id: this.generateId(),
      role: 'user',
      content: newContent,
      timestamp: new Date()
    };

    this.messages.push(editedMessage);
    this.updateCurrentSession();
    this.shouldScrollToBottom = true;

    // Send to get new response
    this.sendAgentMessage(newContent);
  }

  /**
   * Export message content (download as text file).
   * If dbId is available, fetches full content from backend first.
   *
   * @param content Rendered content (fallback if no dbId or fetch fails)
   * @param dbId Optional database message ID for fetching full content
   */
  exportMessage(content: string, dbId?: number): void {
    if (dbId && dbId > 0) {
      this.chatHistoryService.getMessageContent(dbId).subscribe({
        next: (fullContent) => this.downloadAsTextFile(fullContent),
        error: () => this.downloadAsTextFile(content) // Fallback
      });
    } else {
      this.downloadAsTextFile(content);
    }
  }

  private downloadAsTextFile(content: string): void {
    const blob = new Blob([content], { type: 'text/plain' });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = `message-${new Date().toISOString().slice(0, 19).replace(/[:]/g, '-')}.txt`;
    document.body.appendChild(a);
    a.click();
    document.body.removeChild(a);
    URL.revokeObjectURL(url);
  }

  // ═══════════════════════════════════════════════════════════════════════════════
  // ACTIVE MODEL CONTEXT
  // ═══════════════════════════════════════════════════════════════════════════════

  private initModelContext(): void {
    this.subscriptions.push(
      this.modelContextService.context$.subscribe(ctx => {
        this.activeModelContext = ctx;
        this.cdr.markForCheck();
      })
    );
    this.subscriptions.push(
      this.modelContextService.loading$.subscribe(loading => {
        this.modelContextLoading = loading;
        this.cdr.markForCheck();
      })
    );
    this.modelContextService.refresh();
  }

  refreshModelContext(): void {
    this.modelContextService.refresh();
  }

  switchEmbeddingModel(modelId: string): void {
    if (!modelId || this.embeddingSwitchLoading) return;
    if (modelId === this.activeModelContext?.embedding?.modelId) {
      this.showModelSwitchDropdown = false;
      return;
    }
    this.embeddingSwitchLoading = true;
    this.showModelSwitchDropdown = false;

    // Use the existing /api/models/embedding/switch/{modelId} endpoint
    const url = `${this.modelContextService.backendUrl}/models/embedding/switch/${encodeURIComponent(modelId)}`;
    this.http.post(url, {}).subscribe({
      next: () => {
        this.embeddingSwitchLoading = false;
        this.modelContextService.refresh();
        this.cdr.markForCheck();
      },
      error: (err: any) => {
        console.error('Failed to switch embedding model:', err);
        this.embeddingSwitchLoading = false;
        this.cdr.markForCheck();
      }
    });
  }

  openStagingModelCard(modelId: string): void {
    const url = this.modelContextService.getStagingModelCardUrl(modelId);
    if (url) {
      window.open(url, '_blank');
    }
  }

  openStagingApp(): void {
    const ctx = this.activeModelContext;
    if (ctx?.staging?.uiUrl) {
      window.open(siblingUrlForBrowser(ctx.staging.uiUrl), '_blank', 'noopener');
    }
  }

  toggleModelSwitchDropdown(): void {
    this.showModelSwitchDropdown = !this.showModelSwitchDropdown;
    this.cdr.detectChanges();
  }

  /**
   * Export entire conversation as a text file.
   */
  exportConversation(): void {
    if (this.messages.length === 0) {
      console.warn('No messages to export');
      return;
    }

    const content = this.messages.map(msg => {
      const role = msg.role.charAt(0).toUpperCase() + msg.role.slice(1);
      const timestamp = msg.timestamp.toLocaleString();
      return `[${timestamp}] ${role}:\n${msg.content}\n`;
    }).join('\n---\n\n');

    const filename = `${this.currentSession?.name || 'conversation'}-${new Date().toISOString().slice(0, 10)}.txt`;

    const blob = new Blob([content], { type: 'text/plain' });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = filename;
    document.body.appendChild(a);
    a.click();
    document.body.removeChild(a);
    URL.revokeObjectURL(url);
  }

  /**
   * Check if a message has been saved to the database.
   */
  isMessageSaved(message: UnifiedMessage): boolean {
    return !!(message.dbId && message.dbId > 0);
  }
}

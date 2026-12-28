/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import { ComponentFixture, TestBed } from '@angular/core/testing';
import { CUSTOM_ELEMENTS_SCHEMA } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { NoopAnimationsModule } from '@angular/platform-browser/animations';
import { HttpClientTestingModule } from '@angular/common/http/testing';
import { of, Subject } from 'rxjs';

import { UnifiedChatComponent } from './unified-chat.component';
import { ConversationalRagService } from '@shared/services/conversational-rag.service';
import { LocalAgentChatService, CompactionEvent } from '@shared/services/local-agent-chat.service';
import { AgentService } from '@shared/services/agent.service';
import { ChatStorageService } from '@shared/services/chat-storage.service';
import { ChatHistoryService } from '@shared/services/chat-history.service';
import { CliTranscriptService } from '@shared/services/cli-transcript.service';
import { FolderService } from '@shared/services/folder.service';
import { ModelContextService } from '@shared/services/model-context.service';
import { WebSocketService } from '@shared/services/websocket.service';
import { MatDialog } from '@angular/material/dialog';
import { MatMenuModule } from '@angular/material/menu';
import { RagServiceStatus } from '@shared/models/api-models';

// ═══════════════════════════════════════════════════════════════════════════════
// Test helpers
// ═══════════════════════════════════════════════════════════════════════════════

function createTestBed(compactionSubject: Subject<CompactionEvent>) {
  const ragServiceSpy = jasmine.createSpyObj('ConversationalRagService', [
    'getStatus', 'chat', 'chatStream', 'getHistory', 'clearConversation', 'buildOptions'
  ]);
  const agentChatServiceSpy = jasmine.createSpyObj('LocalAgentChatService', [
    'getStreamingContent', 'getStreamingComplete', 'getStreamingError',
    'getChatStats', 'getSources', 'getFilesModified', 'sendMessage',
    'cancelStreaming', 'createSession', 'getToolUse', 'getCompaction',
    'getContextBudget', 'compactChat', 'updateContextSettings'
  ]);
  const agentServiceSpy = jasmine.createSpyObj('AgentService', [
    'getAllAgents', 'getAvailableAgents', 'getChatHarnessAgents',
    'refreshChatHarnessAgents', 'getKompileLocalStatus'
  ], { agents$: new Subject<any[]>().asObservable() });
  const chatStorageServiceSpy = jasmine.createSpyObj('ChatStorageService', [
    'getSessions', 'saveSession', 'deleteSession', 'getSession'
  ]);
  const chatHistoryServiceSpy = jasmine.createSpyObj('ChatHistoryService', [
    'getSessions', 'createSession', 'getSession', 'addMessage',
    'getSessionMessages', 'deleteSession', 'updateSessionTitle',
    'getMessageContent'
  ]);
  const cliTranscriptServiceSpy = jasmine.createSpyObj('CliTranscriptService', [
    'listSessions', 'discoverSources', 'getTranscript', 'getSyncStatus'
  ]);
  const folderServiceSpy = jasmine.createSpyObj('FolderService', [
    'getFolders', 'getFolderFiles', 'associateSession', 'disassociateSession'
  ], {
    folders$: new Subject<any[]>().asObservable(),
    selectedFolder$: new Subject<any>().asObservable()
  });
  const modelContextServiceSpy = jasmine.createSpyObj('ModelContextService', [
    'refresh', 'getStagingModelCardUrl'
  ], {
    context$: new Subject<any>().asObservable(),
    loading$: new Subject<boolean>().asObservable(),
    backendUrl: '/api'
  });
  const webSocketServiceSpy = jasmine.createSpyObj('WebSocketService', [
    'getMonitorEvents', 'connect', 'disconnect', 'subscribeToMonitor', 'unsubscribeFromMonitor'
  ]);
  webSocketServiceSpy.subscribeToMonitor.and.returnValue(new Subject<any>().asObservable());
  const dialogSpy = jasmine.createSpyObj('MatDialog', ['open']);

  // Default return values
  ragServiceSpy.getStatus.and.returnValue(of({ available: true, service: 'rag' } as RagServiceStatus));
  ragServiceSpy.buildOptions.and.returnValue({});
  agentServiceSpy.getAllAgents.and.returnValue(of([]));
  agentServiceSpy.getAvailableAgents.and.returnValue(of([]));
  agentServiceSpy.getChatHarnessAgents.and.returnValue(of([]));
  agentServiceSpy.refreshChatHarnessAgents.and.returnValue(of([]));
  agentServiceSpy.getKompileLocalStatus.and.returnValue(of({
    connected: false, modelLoaded: false, stagingUrl: null
  } as any));
  chatStorageServiceSpy.getSessions.and.returnValue([]);
  chatHistoryServiceSpy.getSessions.and.returnValue(of([]));
  cliTranscriptServiceSpy.listSessions.and.returnValue(of([]));
  cliTranscriptServiceSpy.discoverSources.and.returnValue(of({}));
  cliTranscriptServiceSpy.getSyncStatus.and.returnValue(of({
    running: false, sourceIndex: 0, totalSources: 0, sourcePending: 0, sourceImported: 0
  } as any));
  folderServiceSpy.getFolders.and.returnValue(of([]));

  // Streaming observables
  agentChatServiceSpy.getStreamingContent.and.returnValue(new Subject<string>().asObservable());
  agentChatServiceSpy.getStreamingComplete.and.returnValue(new Subject<any>().asObservable());
  agentChatServiceSpy.getStreamingError.and.returnValue(new Subject<string>().asObservable());
  agentChatServiceSpy.getChatStats.and.returnValue(new Subject<any>().asObservable());
  agentChatServiceSpy.getSources.and.returnValue(new Subject<any>().asObservable());
  agentChatServiceSpy.getFilesModified.and.returnValue(new Subject<any>().asObservable());
  agentChatServiceSpy.getToolUse.and.returnValue(new Subject<any>().asObservable());
  agentChatServiceSpy.getCompaction.and.returnValue(compactionSubject.asObservable());
  agentChatServiceSpy.getContextBudget.and.returnValue(new Subject<any>().asObservable());
  agentChatServiceSpy.sendMessage.and.returnValue(Promise.resolve());

  return {
    agentChatServiceSpy,
    providers: [
      { provide: ConversationalRagService, useValue: ragServiceSpy },
      { provide: LocalAgentChatService, useValue: agentChatServiceSpy },
      { provide: AgentService, useValue: agentServiceSpy },
      { provide: ChatStorageService, useValue: chatStorageServiceSpy },
      { provide: ChatHistoryService, useValue: chatHistoryServiceSpy },
      { provide: CliTranscriptService, useValue: cliTranscriptServiceSpy },
      { provide: FolderService, useValue: folderServiceSpy },
      { provide: ModelContextService, useValue: modelContextServiceSpy },
      { provide: WebSocketService, useValue: webSocketServiceSpy },
      { provide: MatDialog, useValue: dialogSpy }
    ]
  };
}

// ═══════════════════════════════════════════════════════════════════════════════
// TESTS — the transcript must visibly indicate when compaction happened
// ═══════════════════════════════════════════════════════════════════════════════

describe('UnifiedChatComponent - Compaction indicator', () => {
  let component: UnifiedChatComponent;
  let fixture: ComponentFixture<UnifiedChatComponent>;
  let compactionSubject: Subject<CompactionEvent>;
  let agentChatServiceSpy: jasmine.SpyObj<LocalAgentChatService>;

  beforeEach(async () => {
    localStorage.removeItem('unified_chat_sessions');
    localStorage.removeItem('unified_chat_sessions:active');
    compactionSubject = new Subject<CompactionEvent>();
    const spies = createTestBed(compactionSubject);
    agentChatServiceSpy = spies.agentChatServiceSpy;

    await TestBed.configureTestingModule({
      imports: [FormsModule, NoopAnimationsModule, HttpClientTestingModule, MatMenuModule],
      declarations: [UnifiedChatComponent],
      providers: spies.providers,
      schemas: [CUSTOM_ELEMENTS_SCHEMA]
    }).compileComponents();

    fixture = TestBed.createComponent(UnifiedChatComponent);
    component = fixture.componentInstance;
    fixture.detectChanges();
  });

  afterEach(() => {
    localStorage.removeItem('unified_chat_sessions');
    localStorage.removeItem('unified_chat_sessions:active');
  });

  function pushCompactionMessage(): void {
    component.messages = [
      { id: 'u1', role: 'user', content: 'long question', timestamp: new Date() },
      {
        id: 'c1', role: 'system', kind: 'compaction',
        content: 'Context compacted: ~45.0k → ~8.0k tokens',
        compaction: {
          tokensBefore: 45000, tokensAfter: 8000, contextWindow: 200000,
          model: 'claude-sonnet-4', summary: 'They discussed the build pipeline.'
        },
        timestamp: new Date()
      },
      { id: 'a1', role: 'assistant', content: 'answer', timestamp: new Date() }
    ] as any[];
    fixture.detectChanges();
  }

  describe('divider banner rendering', () => {
    it('should render a compaction divider with the token math', () => {
      pushCompactionMessage();

      const divider = fixture.nativeElement.querySelector('[data-testid="compaction-divider"]');
      expect(divider).toBeTruthy();
      const text = divider.textContent;
      expect(text).toContain('Context compacted');
      expect(text).toContain('45.0k');
      expect(text).toContain('8.0k');
      expect(text).toContain('claude-sonnet-4');
      expect(text).toContain('200.0k');
    });

    it('should not render a chat bubble for the compaction message', () => {
      pushCompactionMessage();

      const wrappers = fixture.nativeElement.querySelectorAll('[data-testid="message-wrapper"]');
      expect(wrappers.length).toBe(3);
      const compactionWrapper = Array.from(wrappers as NodeListOf<HTMLElement>)
        .find(w => w.querySelector('[data-testid="compaction-divider"]'));
      expect(compactionWrapper).toBeTruthy();
      expect(compactionWrapper!.querySelector('[data-testid="message-bubble"]')).toBeNull();
    });

    it('should expose the summary sent to the model in an expandable block', () => {
      pushCompactionMessage();

      const summary = fixture.nativeElement.querySelector('.compaction-summary');
      expect(summary).toBeTruthy();
      expect(summary.textContent).toContain('View summary sent to the model');
      expect(summary.textContent).toContain('They discussed the build pipeline.');
    });

    it('should note when the deterministic digest fallback was used', () => {
      component.messages = [
        {
          id: 'c1', role: 'system', kind: 'compaction',
          content: 'Context compacted: ~45.0k → ~8.0k tokens',
          compaction: {
            tokensBefore: 45000, tokensAfter: 8000, contextWindow: 200000,
            model: 'claude-sonnet-4', summary: 'digest text', usedFallback: true
          },
          timestamp: new Date()
        }
      ] as any[];
      fixture.detectChanges();

      const note = fixture.nativeElement.querySelector('.compaction-divider-note');
      expect(note.textContent).toContain('deterministic digest');
    });
  });

  describe('server-side compaction SSE event', () => {
    it('should append a compaction divider when the backend reports it compacted', () => {
      expect(component.messages.length).toBe(0);

      compactionSubject.next({
        tokensBefore: 30000, tokensAfter: 5000, contextWindow: 32768,
        model: 'local/lfm2', summary: 'compact summary', usedFallback: false
      });
      fixture.detectChanges();

      const compactionMessages = component.messages.filter(m => (m as any).kind === 'compaction');
      expect(compactionMessages.length).toBe(1);
      expect((compactionMessages[0] as any).compaction.tokensBefore).toBe(30000);
      expect((compactionMessages[0] as any).compaction.model).toBe('local/lfm2');

      const divider = fixture.nativeElement.querySelector('[data-testid="compaction-divider"]');
      expect(divider).toBeTruthy();
      expect(divider.textContent).toContain('local/lfm2');
    });
  });

  describe('system message labels', () => {
    it('should label plain notices as System and monitor wake-ups as Monitor', () => {
      component.messages = [
        { id: 'n1', role: 'system', kind: 'notice', content: 'plain notice', timestamp: new Date() },
        { id: 'm1', role: 'system', kind: 'monitor', content: 'monitor fired', timestamp: new Date() }
      ] as any[];
      fixture.detectChanges();

      const bubbles = fixture.nativeElement.querySelectorAll('[data-testid="message-bubble"]');
      expect(bubbles.length).toBe(2);
      expect(bubbles[0].textContent).toContain('System');
      expect(bubbles[0].textContent).not.toContain('Monitor');
      expect(bubbles[1].textContent).toContain('Monitor');
    });
  });

  describe('input length validation and continue-output merging', () => {
    it('blocks sending a draft that exceeds the local model input budget and preserves draft text', () => {
      component.selectedAgent = { name: 'coder', agentType: 'HARNESS' } as any;
      component.contextBudget = {
        agentName: 'coder',
        model: 'local/qwen3-4b',
        contextWindow: 4096,
        maxOutputTokens: 1024,
        inputBudgetTokens: 2560,
        source: 'kompile-cli-main',
        compactTriggerRatio: 0.85
      };
      const hugeDraft = 'x'.repeat(12000); // ~3000 tokens > 2560 input budget
      component.userInput = hugeDraft;
      fixture.detectChanges();

      expect(component.inputExceedsContextWindow).toBeTrue();
      const warning = fixture.nativeElement.querySelector('[data-testid="input-length-warning"]');
      expect(warning).toBeTruthy();

      component.sendMessage();
      expect(component.inputValidationError).toContain('too long');
      expect(component.userInput).toBe(hugeDraft);
      expect(component.messages.length).toBe(0);

      // Editing clears validation error
      component.onUserInputChange('short question');
      expect(component.inputValidationError).toBeNull();
      expect(component.inputExceedsContextWindow).toBeFalse();
    });

    it('merges continuation segments cleanly without duplicating overlap or leaking DONE', () => {
      expect(component.mergeContinuationText('Hello brave', 'brave world!')).toBe('Hello brave world!');
      expect(component.mergeContinuationText('All done.', 'DONE')).toBe('All done.');
      expect(component.mergeContinuationText('First paragraph.', 'Second paragraph.'))
        .toBe('First paragraph.\n\nSecond paragraph.');
    });

    it('renders Continue button when an assistant message hasMoreOutput', () => {
      component.messages = [
        { id: 'u1', role: 'user', content: 'write a long guide', timestamp: new Date() },
        { id: 'a1', role: 'assistant', content: 'Part 1...', hasMoreOutput: true, timestamp: new Date() }
      ] as any[];
      fixture.detectChanges();

      const btn = fixture.nativeElement.querySelector('[data-testid="continue-output-btn"]');
      expect(btn).toBeTruthy();
      expect(btn.textContent).toContain('Continue');
    });

    it('keeps thinking-only assistant output expanded instead of collapsing it away', () => {
      component.messages = [
        { id: 'a-think-only', role: 'assistant', content: '<thinking>Detailed reasoning that hit output limit</thinking>', isStreaming: false, timestamp: new Date() },
        { id: 'a-with-text', role: 'assistant', content: '<thinking>Hidden reasoning</thinking>\n\nVisible final answer.', isStreaming: false, timestamp: new Date() }
      ] as any[];
      fixture.detectChanges();

      const blocks = fixture.nativeElement.querySelectorAll('details.thinking-block') as NodeListOf<HTMLDetailsElement>;
      expect(blocks.length).toBe(2);
      expect(blocks[0].hasAttribute('open')).toBeTrue();
      expect(blocks[0].querySelector('[data-testid="thinking-only-badge"]')).toBeTruthy();
      expect(blocks[1].hasAttribute('open')).toBeFalse();
    });

    it('hoists continuation thinking blocks and preserves open markdown code fences when merging', () => {
      const existing = '<thinking>Pass 1 plan</thinking>\n\n```json\n[{"id":"p1"}';
      const continuation = '<thinking>Pass 2 plan</thinking>\n\n```json\n,{"id":"p2"}]\n```';
      const merged = component.mergeContinuationText(existing, continuation);
      expect(merged).toContain('<thinking>Pass 1 plan\n\nPass 2 plan</thinking>');
      expect(merged).toContain('```json\n[{"id":"p1"},{"id":"p2"}]\n```');
      expect((merged.match(/```json/g) || []).length).toBe(1);
    });

    it('restores persisted compaction dividers and folds synthetic continuation pairs in mapTranscriptTurns', () => {
      const turns = [
        { role: 'user', content: 'Translate chapter 6' },
        { role: 'assistant', content: 'Paragraph 1.' },
        { role: 'user', content: 'Continue exactly where you stopped without repeating earlier text. If your response was already complete, reply DONE.' },
        { role: 'assistant', content: 'Paragraph 2.' },
        { role: 'compaction', content: JSON.stringify({ tokensBefore: 24000, tokensAfter: 5000, contextWindow: 32768, model: 'EXAONE-3.5-32B' }) }
      ];
      const mapped = (component as any).mapTranscriptTurns(turns);
      expect(mapped.length).toBe(3);
      expect(mapped[1].role).toBe('assistant');
      expect(mapped[1].content).toBe('Paragraph 1.\n\nParagraph 2.');
      expect(mapped[2].kind).toBe('compaction');
      expect(mapped[2].compaction.tokensBefore).toBe(24000);
      expect(mapped[2].compaction.tokensAfter).toBe(5000);
    });

    it('shows only model-supported presets, blocks invalid context overrides, and saves valid settings', async () => {
      component.selectedAgent = { name: 'coder', agentType: 'HARNESS' } as any;
      component.contextBudget = {
        agentName: 'coder',
        provider: 'kompile-local',
        model: 'EXAONE-3.5-32B',
        contextWindow: 32768,
        modelMaxContextWindow: 32768,
        maxOutputTokens: 8192,
        inputBudgetTokens: 23552,
        source: 'kompile-cli-main',
        compactTriggerRatio: 0.85,
        autoCompactEnabled: true,
        contextWindowOverride: 0,
        localCompactionMode: 'tiered'
      };
      component.messages = [
        { id: 'u1', role: 'user', content: 'hello', timestamp: new Date() },
        { id: 'a1', role: 'assistant', content: 'world', tokenMetrics: { inputTokens: 10000, outputTokens: 1000 }, timestamp: new Date() }
      ] as any[];
      fixture.detectChanges();

      const bar = fixture.nativeElement.querySelector('[data-testid="chat-context-bar"]');
      expect(bar).toBeTruthy();
      expect(bar.textContent).toContain('32.8k window');
      expect(component.estimatedContextTokens).toBe(11000);

      // Open inline settings panel: 32K model must NOT show 64K / 128K / 256K presets at all
      component.toggleContextSettings();
      fixture.detectChanges();
      expect(fixture.nativeElement.querySelector('[data-testid="context-settings-panel"]')).toBeTruthy();
      expect(fixture.nativeElement.querySelector('[data-testid="context-preset-auto"]')).toBeTruthy();
      expect(fixture.nativeElement.querySelector('[data-testid="context-preset-8k"]')).toBeTruthy();
      expect(fixture.nativeElement.querySelector('[data-testid="context-preset-16k"]')).toBeTruthy();
      expect(fixture.nativeElement.querySelector('[data-testid="context-preset-32k"]')).toBeTruthy();
      expect(fixture.nativeElement.querySelector('[data-testid="context-preset-64k"]')).toBeNull();
      expect(fixture.nativeElement.querySelector('[data-testid="context-preset-128k"]')).toBeNull();
      expect(fixture.nativeElement.querySelector('[data-testid="context-preset-256k"]')).toBeNull();

      // Custom value exceeding the 32K model ceiling is rejected client-side without calling backend
      agentChatServiceSpy.updateContextSettings.calls.reset();
      component.contextWindowDraft = '65536';
      await component.saveContextSettings(false);
      fixture.detectChanges();
      expect(agentChatServiceSpy.updateContextSettings).not.toHaveBeenCalled();
      expect(component.contextSettingsError).toContain('exceeds this model');

      // Valid preset within the 32K model ceiling saves cleanly
      const updatedBudget = { ...component.contextBudget, contextWindow: 16384, inputBudgetTokens: 11264, contextWindowOverride: 16384 };
      agentChatServiceSpy.updateContextSettings.and.returnValue(of({ ok: true, budget: updatedBudget }));
      component.applyContextWindowPreset(16384);
      await component.saveContextSettings(false);
      fixture.detectChanges();

      expect(agentChatServiceSpy.updateContextSettings).toHaveBeenCalledWith(jasmine.objectContaining({
        contextWindowTokens: 16384,
        autoCompactEnabled: true,
        autoCompactThreshold: 0.85
      }));
      expect(component.contextBudget?.contextWindow).toBe(16384);
      expect(component.showContextSettings).toBeFalse();
    });

    it('does not clamp a streaming long thinking message with .large-message so outer auto-scroll keeps following', () => {
      const longThinking = '<thinking>' + 'Reasoning step line.\n'.repeat(250) + '</thinking>';
      expect(longThinking.length).toBeGreaterThan(component.LARGE_MESSAGE_THRESHOLD);
      const streamingMsg: any = {
        id: 'a-stream-think',
        role: 'assistant',
        content: longThinking,
        isStreaming: true,
        timestamp: new Date()
      };
      component.messages = [streamingMsg];
      fixture.detectChanges();

      expect(component.isLargeMessage(streamingMsg)).toBeFalse();
      const contentEl = fixture.nativeElement.querySelector('[data-testid="message-content"]') as HTMLElement;
      expect(contentEl.classList.contains('large-message')).toBeFalse();

      // Once streaming completes, large-message optimization applies normally
      const completedMsg = { ...streamingMsg, isStreaming: false };
      component.messages = [completedMsg];
      (component as any).cdr.markForCheck();
      fixture.detectChanges();
      expect(component.isLargeMessage(completedMsg)).toBeTrue();
      const updatedEl = fixture.nativeElement.querySelector('[data-testid="message-content"]') as HTMLElement;
      expect(updatedEl.classList.contains('large-message')).toBeTrue();
    });
  });
});

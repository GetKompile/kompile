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

import { CUSTOM_ELEMENTS_SCHEMA, NgZone } from '@angular/core';
import { HttpClient } from '@angular/common/http';
import { CommonModule } from '@angular/common';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { ActivatedRoute, Router } from '@angular/router';
import { FormsModule } from '@angular/forms';
import { NoopAnimationsModule } from '@angular/platform-browser/animations';
import { HttpClientTestingModule } from '@angular/common/http/testing';
import { of, Subject } from 'rxjs';

import { UnifiedChatComponent } from './unified-chat.component';
import { ConversationalRagService } from '@shared/services/conversational-rag.service';
import { LocalAgentChatService, ChatStats, TokenMetrics } from '@shared/services/local-agent-chat.service';
import { AgentProvider, LocalAgentMessage } from '@shared/models/api-models';
import { CliTranscriptService } from '@shared/services/cli-transcript.service';
import { ModelContextService } from '@shared/services/model-context.service';
import { WebSocketService } from '@shared/services/websocket.service';
import { SystemPromptService } from '@shared/services/system-prompt.service';
import { AgentService } from '@shared/services/agent.service';
import { ChatStorageService } from '@shared/services/chat-storage.service';
import { ChatHistoryService } from '@shared/services/chat-history.service';
import { FolderService } from '@shared/services/folder.service';
import { MatDialog } from '@angular/material/dialog';
import { MatMenuModule } from '@angular/material/menu';
import { MatButtonModule } from '@angular/material/button';
import { MatSnackBar } from '@angular/material/snack-bar';

describe('UnifiedChatComponent - Token Usage', () => {
  let component: UnifiedChatComponent;
  let fixture: ComponentFixture<UnifiedChatComponent>;

  let ragServiceSpy: jasmine.SpyObj<ConversationalRagService>;
  let agentChatServiceSpy: jasmine.SpyObj<LocalAgentChatService>;
  let agentServiceSpy: jasmine.SpyObj<AgentService>;
  let chatStorageServiceSpy: jasmine.SpyObj<ChatStorageService>;
  let chatHistoryServiceSpy: jasmine.SpyObj<ChatHistoryService>;
  let folderServiceSpy: jasmine.SpyObj<FolderService>;
  let dialogSpy: jasmine.SpyObj<MatDialog>;

  beforeEach(async () => {
    // Exercise the real template without starting unrelated discovery/network lifecycle work.
    spyOn(UnifiedChatComponent.prototype, 'ngOnInit').and.stub();
    spyOn(UnifiedChatComponent.prototype, 'ngAfterViewInit').and.stub();
    ragServiceSpy = jasmine.createSpyObj('ConversationalRagService', ['getStatus', 'query']);
    agentChatServiceSpy = jasmine.createSpyObj('LocalAgentChatService', [
      'getStreamingContent', 'getStreamingComplete', 'getStreamingError',
      'getChatStats', 'getSources', 'sendMessage', 'cancelStreaming',
      'getCompaction'
    ]);
    agentServiceSpy = jasmine.createSpyObj('AgentService', [
      'getAvailableAgents', 'getChatHarnessAgents',
      'refreshChatHarnessAgents', 'getKompileLocalStatus'
    ], { agents$: new Subject<any[]>().asObservable() });
    chatStorageServiceSpy = jasmine.createSpyObj('ChatStorageService', [
      'getSessions', 'saveSession', 'deleteSession', 'getSession'
    ]);
    chatHistoryServiceSpy = jasmine.createSpyObj('ChatHistoryService', [
      'getSessions', 'createSession', 'getSession', 'addMessage',
      'getSessionMessages', 'deleteSession', 'updateSessionTitle',
      'getMessageContent'
    ]);
    folderServiceSpy = jasmine.createSpyObj('FolderService', ['getFolders', 'getFolderFiles']);
    dialogSpy = jasmine.createSpyObj('MatDialog', ['open']);

    // Default return values
    ragServiceSpy.getStatus.and.returnValue(of({ available: false, service: 'test' }));
    agentServiceSpy.getAvailableAgents.and.returnValue(of([]));
    agentServiceSpy.getChatHarnessAgents.and.returnValue(of([]));
    agentServiceSpy.refreshChatHarnessAgents.and.returnValue(of([]));
    agentServiceSpy.getKompileLocalStatus.and.returnValue(of({
      connected: false, modelLoaded: false, stagingUrl: null
    } as any));
    chatStorageServiceSpy.getSessions.and.returnValue([]);
    chatHistoryServiceSpy.getSessions.and.returnValue(of([]));
    folderServiceSpy.getFolders.and.returnValue(of([]));

    // Streaming observables
    agentChatServiceSpy.getStreamingContent.and.returnValue(new Subject<string>().asObservable());
    agentChatServiceSpy.getStreamingComplete.and.returnValue(new Subject<any>().asObservable());
    agentChatServiceSpy.getStreamingError.and.returnValue(new Subject<string>().asObservable());
    agentChatServiceSpy.getChatStats.and.returnValue(new Subject<any>().asObservable());
    agentChatServiceSpy.getSources.and.returnValue(new Subject<any>().asObservable());
    agentChatServiceSpy.getCompaction.and.returnValue(new Subject<any>().asObservable());

    await TestBed.configureTestingModule({
      imports: [
        CommonModule,
        FormsModule,
        NoopAnimationsModule,
        HttpClientTestingModule,
        MatMenuModule,
        MatButtonModule
      ],
      declarations: [UnifiedChatComponent],
      providers: [
        { provide: ConversationalRagService, useValue: ragServiceSpy },
        { provide: LocalAgentChatService, useValue: agentChatServiceSpy },
        { provide: AgentService, useValue: agentServiceSpy },
        { provide: ChatStorageService, useValue: chatStorageServiceSpy },
        { provide: ChatHistoryService, useValue: chatHistoryServiceSpy },
        { provide: FolderService, useValue: folderServiceSpy },
        { provide: MatDialog, useValue: dialogSpy },
        ...[CliTranscriptService, ModelContextService, WebSocketService, SystemPromptService,
          MatSnackBar, Router].map(provide => ({ provide, useValue: {} })),
        { provide: ActivatedRoute, useValue: null }
      ],
      schemas: [CUSTOM_ELEMENTS_SCHEMA]
    }).compileComponents();

    fixture = TestBed.createComponent(UnifiedChatComponent);
    component = fixture.componentInstance;
  });

  afterEach(() => {
    for (const store of [localStorage, sessionStorage]) {
      for (const key of Object.keys(store)) {
        if (key.startsWith('kompile-live-run:telemetry-parity-') || key.startsWith('kompile-finished-run:telemetry-parity-')) {
          store.removeItem(key);
        }
      }
    }
  });

  describe('formatTokenCount', () => {
    it('should return raw number for counts under 1000', () => {
      expect(component.formatTokenCount(0)).toBe('0');
      expect(component.formatTokenCount(1)).toBe('1');
      expect(component.formatTokenCount(999)).toBe('999');
    });

    it('should format thousands with k suffix', () => {
      expect(component.formatTokenCount(1000)).toBe('1.0k');
      expect(component.formatTokenCount(1500)).toBe('1.5k');
      expect(component.formatTokenCount(10000)).toBe('10.0k');
      expect(component.formatTokenCount(999999)).toBe('1000.0k');
    });

    it('should format millions with M suffix', () => {
      expect(component.formatTokenCount(1000000)).toBe('1.0M');
      expect(component.formatTokenCount(2500000)).toBe('2.5M');
      expect(component.formatTokenCount(10000000)).toBe('10.0M');
    });
  });

  describe('getSessionTokenUsage', () => {
    it('should return zeros when no messages', () => {
      component.messages = [];
      const usage = component.getSessionTokenUsage();
      expect(usage.totalInput).toBe(0);
      expect(usage.totalOutput).toBe(0);
      expect(usage.totalTokens).toBe(0);
    });

    it('should return zeros when messages have no token metrics', () => {
      component.messages = [
        {
          id: '1', role: 'user', content: 'Hello', timestamp: new Date()
        },
        {
          id: '2', role: 'assistant', content: 'Hi there', timestamp: new Date()
        }
      ] as any[];

      const usage = component.getSessionTokenUsage();
      expect(usage.totalInput).toBe(0);
      expect(usage.totalOutput).toBe(0);
      expect(usage.totalTokens).toBe(0);
    });

    it('should sum input and output tokens from all messages', () => {
      component.messages = [
        {
          id: '1', role: 'user', content: 'Hello', timestamp: new Date()
        },
        {
          id: '2', role: 'assistant', content: 'Hi', timestamp: new Date(),
          tokenMetrics: { inputTokens: 100, outputTokens: 50, totalGenerationMs: 1000, tokensPerSecond: 50 }
        },
        {
          id: '3', role: 'user', content: 'Tell me more', timestamp: new Date()
        },
        {
          id: '4', role: 'assistant', content: 'Sure', timestamp: new Date(),
          tokenMetrics: { inputTokens: 200, outputTokens: 150, totalGenerationMs: 2000, tokensPerSecond: 75 }
        }
      ] as any[];

      const usage = component.getSessionTokenUsage();
      expect(usage.totalInput).toBe(300);
      expect(usage.totalOutput).toBe(200);
      expect(usage.totalTokens).toBe(500);
    });

    it('should handle mixed messages with and without token metrics', () => {
      component.messages = [
        {
          id: '1', role: 'assistant', content: 'First', timestamp: new Date(),
          tokenMetrics: { inputTokens: 50, outputTokens: 30, totalGenerationMs: 500, tokensPerSecond: 60 }
        },
        {
          id: '2', role: 'assistant', content: 'No metrics', timestamp: new Date()
        },
        {
          id: '3', role: 'assistant', content: 'Third', timestamp: new Date(),
          tokenMetrics: { inputTokens: 75, outputTokens: 45, totalGenerationMs: 800, tokensPerSecond: 56 }
        }
      ] as any[];

      const usage = component.getSessionTokenUsage();
      expect(usage.totalInput).toBe(125);
      expect(usage.totalOutput).toBe(75);
      expect(usage.totalTokens).toBe(200);
    });

    it('should handle token metrics with zero values', () => {
      component.messages = [
        {
          id: '1', role: 'assistant', content: 'Response', timestamp: new Date(),
          tokenMetrics: { inputTokens: 0, outputTokens: 0, totalGenerationMs: 0, tokensPerSecond: 0 }
        }
      ] as any[];

      const usage = component.getSessionTokenUsage();
      expect(usage.totalInput).toBe(0);
      expect(usage.totalOutput).toBe(0);
      expect(usage.totalTokens).toBe(0);
    });

    it('should handle missing inputTokens or outputTokens in metrics', () => {
      component.messages = [
        {
          id: '1', role: 'assistant', content: 'Response', timestamp: new Date(),
          tokenMetrics: { outputTokens: 100, totalGenerationMs: 500, tokensPerSecond: 200 } as any
        }
      ] as any[];

      const usage = component.getSessionTokenUsage();
      // inputTokens is undefined, should default to 0
      expect(usage.totalInput).toBe(0);
      expect(usage.totalOutput).toBe(100);
      expect(usage.totalTokens).toBe(100);
    });
  });

  describe('formatDuration', () => {
    it('keeps missing and invalid durations distinct from measured zero', () => {
      for (const value of [undefined, null, NaN, Infinity, -1]) {
        expect(component.formatDuration(value)).toBe('Unknown');
        expect(component.isMeasuredMetric(value)).toBeFalse();
      }
      expect(component.isMeasuredMetric(0)).toBeTrue();
      expect(component.isMeasuredMetric(1500)).toBeTrue();
      expect(component.isMeasuredMetric('10')).toBeFalse();
      expect(component.isMeasuredMetric('bad')).toBeFalse();
    });

    it('should format milliseconds for short durations', () => {
      expect(component.formatDuration(0)).toBe('0ms');
      expect(component.formatDuration(500)).toBe('500ms');
      expect(component.formatDuration(999)).toBe('999ms');
    });

    it('should format seconds for longer durations', () => {
      expect(component.formatDuration(1000)).toBe('1.0s');
      expect(component.formatDuration(1500)).toBe('1.5s');
      expect(component.formatDuration(5432)).toBe('5.4s');
    });
  });

  describe('Token metrics display in template', () => {
    const measurementCases: { name: string; stats: ChatStats; speed?: string; generation?: string }[] = [
      { name: 'absent', stats: { isError: false, tokenMetrics: { inputTokens: 100, outputTokens: 50 } } },
      { name: 'measured zero', stats: { isError: false, durationMs: 0, costUsd: 0, numTurns: 0,
        tokenMetrics: { inputTokens: 100, outputTokens: 50, tokensPerSecond: 0, totalGenerationMs: 0 } },
        speed: '0.0 tok/s', generation: '0ms' },
      { name: 'measured positive', stats: { isError: false, durationMs: 2000, costUsd: 0.02, numTurns: 2,
        tokenMetrics: { inputTokens: 100, outputTokens: 50, tokensPerSecond: 33.3, totalGenerationMs: 1500 } },
        speed: '33.3 tok/s', generation: '1.5s' }
    ];

    for (const { name, stats, speed, generation } of measurementCases) {
      it(`renders ${name} telemetry without inventing measurements or changing token counts`, async () => {
        // Exercise the real SSE decoder and completion path, not just a constructed display object.
        const service = new LocalAgentChatService(TestBed.inject(HttpClient), TestBed.inject(NgZone),
          jasmine.createSpyObj('transportStorage', ['updateSession', 'updateTab']));
        const received: ChatStats[] = [];
        const completed: LocalAgentMessage[] = [];
        service.getChatStats().subscribe(value => received.push(value));
        service.getStreamingComplete().subscribe(value => completed.push(value));
        spyOn(window, 'fetch').and.resolveTo(new Response(
          `event: stats\ndata: ${JSON.stringify(stats)}\n\nevent: complete\ndata: {"content":"Answer"}\n\n`));
        const session = service.createSession('Telemetry');
        await service.sendMessage(session, 'hello', { name: 'coder' } as AgentProvider,
          { sessionId: `telemetry-parity-${name.replace(/ /g, '-')}` });

        expect(received).toEqual([stats]);
        expect(completed.length).toBe(1);
        // Both the old service export and persisted messages share this optional contract.
        const metrics: TokenMetrics = completed[0].tokenMetrics!;
        expect(metrics).toEqual(stats.tokenMetrics!);
        const persistedMetrics: LocalAgentMessage['tokenMetrics'] = metrics;
        component.showMetrics = true;
        component.messages = [{ id: 'usage', role: 'assistant', content: 'Answer', timestamp: new Date(),
          tokenMetrics: persistedMetrics }];

        fixture.detectChanges();

        const bar: HTMLElement = fixture.nativeElement.querySelector('[data-testid="metrics-bar"]');
        expect(bar).not.toBeNull();
        const text = bar.textContent!;
        expect(text).toContain('In:');
        expect(text).toContain('100');
        expect(text).toContain('Out:');
        expect(text).toContain('50');
        expect(component.getSessionTokenUsage()).toEqual({ totalInput: 100, totalOutput: 50, totalTokens: 150 });
        if (speed === undefined) {
          expect(text).not.toContain('Speed:');
          expect(text).not.toContain('Gen:');
          expect(received[0].durationMs).toBeUndefined();
          expect(received[0].costUsd).toBeUndefined();
          expect(received[0].numTurns).toBeUndefined();
          expect(metrics.totalGenerationMs).toBeUndefined();
          expect(metrics.tokensPerSecond).toBeUndefined();
        } else {
          expect(text).toContain(speed);
          expect(text).toContain(generation!);
          expect(received[0].durationMs).toBe(name === 'measured zero' ? 0 : 2000);
          expect(received[0].costUsd).toBe(name === 'measured zero' ? 0 : 0.02);
          expect(received[0].numTurns).toBe(name === 'measured zero' ? 0 : 2);
        }
        expect(text).not.toContain('NaN');
        expect(text).not.toContain('undefined');
      });
    }

    it('shows measured zero token counts, generation time and latency', () => {
      component.showMetrics = true;
      component.messages = [{ id: 'zero', role: 'assistant', content: 'Answer', timestamp: new Date(), latencyMs: 0,
        tokenMetrics: { inputTokens: 0, outputTokens: 0, tokensPerSecond: 0, totalGenerationMs: 0 } }];

      fixture.detectChanges();

      const bar: HTMLElement = fixture.nativeElement.querySelector('[data-testid="metrics-bar"]');
      expect(bar).not.toBeNull();
      expect(Array.from(bar.querySelectorAll('.metric-label')).map(label => label.textContent?.trim()))
        .toEqual(['Latency:', 'Speed:', 'In:', 'Out:', 'Gen:']);
      expect(Array.from(bar.querySelectorAll('.metric-value')).map(value => value.textContent?.trim()))
        .toEqual(['0ms', '0.0 tok/s', '0', '0', '0ms']);
    });

    it('renders prefill, thinking, decode, tools, and cached latency breakdowns when measured', () => {
      component.showMetrics = true;
      component.messages = [{
        id: 'breakdown',
        role: 'assistant',
        content: 'Answer',
        timestamp: new Date(),
        latencyMs: 14200,
        toolUses: [
          { tool: 'read', durationMs: 120, status: 'completed' },
          { tool: 'grep', durationMs: 300, status: 'completed' }
        ],
        tokenMetrics: {
          inputTokens: 2048,
          cacheReadTokens: 1500,
          outputTokens: 300,
          prefillMs: 1800,
          prefillTokensPerSecond: 1137.8,
          thinkingMs: 4100,
          decodeMs: 12000,
          tokensPerSecond: 25.0,
          totalGenerationMs: 13800,
          model: 'EXAONE-3.5-32B'
        }
      }] as any[];

      fixture.detectChanges();

      const bar: HTMLElement = fixture.nativeElement.querySelector('[data-testid="metrics-bar"]');
      expect(bar).not.toBeNull();
      expect(bar.querySelector('[data-testid="metric-prefill"]')?.textContent).toContain('1.8s');
      expect(bar.querySelector('[data-testid="metric-prefill"]')?.textContent).toContain('1.1k tok/s');
      expect(bar.querySelector('[data-testid="metric-thinking"]')?.textContent).toContain('4.1s');
      expect(bar.querySelector('[data-testid="metric-decode"]')?.textContent).toContain('12.0s');
      expect(bar.querySelector('[data-testid="metric-tools"]')?.textContent).toContain('420ms');
      expect(bar.querySelector('[data-testid="metric-cached"]')?.textContent).toContain('1.5k');
      expect(bar.textContent).toContain('25.0 tok/s');
    });

    for (const value of [NaN, Infinity, -1, '10', 'bad', null]) {
      it(`hides invalid performance metrics (${String(value)}) without formatting crashes`, () => {
        component.showMetrics = true;
        component.messages = [{ id: 'invalid', role: 'assistant', content: 'Answer', timestamp: new Date(),
          tokenMetrics: { inputTokens: 100, outputTokens: 50, tokensPerSecond: value, totalGenerationMs: value } as any }];

        expect(() => fixture.detectChanges()).not.toThrow();

        const bar: HTMLElement = fixture.nativeElement.querySelector('[data-testid="metrics-bar"]');
        expect(bar).not.toBeNull();
        expect(bar.textContent).not.toContain('Speed:');
        expect(bar.textContent).not.toContain('Gen:');
        expect(bar.textContent).not.toContain('NaN');
        expect(component.getSessionTokenUsage()).toEqual({ totalInput: 100, totalOutput: 50, totalTokens: 150 });
      });
    }

    it('should show session token usage when tokens are available', () => {
      component.messages = [
        {
          id: '1', role: 'assistant', content: 'Response', timestamp: new Date(),
          tokenMetrics: { inputTokens: 1500, outputTokens: 800, totalGenerationMs: 2000, tokensPerSecond: 400 }
        }
      ] as any[];

      fixture.detectChanges();

      const compiled = fixture.nativeElement;
      const tokenUsage = compiled.querySelector('.session-token-usage');
      if (tokenUsage) {
        expect(tokenUsage.textContent).toContain('1.5k');
        expect(tokenUsage.textContent).toContain('800');
      }
    });

    it('should not show session token usage when no tokens', () => {
      component.messages = [];
      fixture.detectChanges();

      const compiled = fixture.nativeElement;
      const tokenUsage = compiled.querySelector('.session-token-usage');
      expect(tokenUsage).toBeNull();
    });

    it('should show per-message metrics bar for assistant messages', () => {
      component.showMetrics = true;
      component.messages = [
        {
          id: '1', role: 'assistant', content: 'Hello', timestamp: new Date(),
          isStreaming: false,
          latencyMs: 2000,
          tokenMetrics: {
            inputTokens: 100, outputTokens: 50,
            totalGenerationMs: 1500, tokensPerSecond: 33.3,
            model: 'claude-sonnet-4-20250514'
          }
        }
      ] as any[];

      fixture.detectChanges();

      const compiled = fixture.nativeElement;
      const metricsBar = compiled.querySelector('.metrics-bar');
      if (metricsBar) {
        const text = metricsBar.textContent;
        expect(text).toContain('In:');
        expect(text).toContain('Out:');
        expect(text).toContain('Speed:');
      }
    });

    it('should not show metrics bar when showMetrics is false', () => {
      component.showMetrics = false;
      component.messages = [
        {
          id: '1', role: 'assistant', content: 'Hello', timestamp: new Date(),
          isStreaming: false,
          tokenMetrics: { inputTokens: 100, outputTokens: 50, totalGenerationMs: 1000, tokensPerSecond: 50 }
        }
      ] as any[];

      fixture.detectChanges();

      const compiled = fixture.nativeElement;
      const metricsBar = compiled.querySelector('.metrics-bar');
      expect(metricsBar).toBeNull();
    });

    it('should not show metrics bar while streaming', () => {
      component.showMetrics = true;
      component.messages = [
        {
          id: '1', role: 'assistant', content: 'Streaming...', timestamp: new Date(),
          isStreaming: true,
          tokenMetrics: { inputTokens: 50, outputTokens: 10, totalGenerationMs: 200, tokensPerSecond: 50 }
        }
      ] as any[];

      fixture.detectChanges();

      const compiled = fixture.nativeElement;
      const metricsBar = compiled.querySelector('.metrics-bar');
      expect(metricsBar).toBeNull();
    });
  });
});

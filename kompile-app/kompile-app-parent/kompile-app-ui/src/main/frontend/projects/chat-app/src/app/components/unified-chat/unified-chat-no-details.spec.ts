/*
 * Copyright 2026 Kompile Inc.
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
import { MatButtonModule } from '@angular/material/button';
import { MatDialog } from '@angular/material/dialog';
import { MatIconModule } from '@angular/material/icon';
import { MatMenuModule } from '@angular/material/menu';
import { of, Subject } from 'rxjs';

import { UnifiedChatComponent } from './unified-chat.component';
import { StickyBottomScrollDirective } from './sticky-bottom-scroll.directive';
import { ConversationalRagService } from '@shared/services/conversational-rag.service';
import { LocalAgentChatService } from '@shared/services/local-agent-chat.service';
import { AgentService } from '@shared/services/agent.service';
import { ChatStorageService } from '@shared/services/chat-storage.service';
import { ChatHistoryService } from '@shared/services/chat-history.service';
import { CliTranscriptService } from '@shared/services/cli-transcript.service';
import { FolderService } from '@shared/services/folder.service';
import { ModelContextService } from '@shared/services/model-context.service';
import { WebSocketService } from '@shared/services/websocket.service';
import { ToolUseEvent } from '@shared/models/api-models';

describe('UnifiedChatComponent - no details mode', () => {
  let component: UnifiedChatComponent;
  let fixture: ComponentFixture<UnifiedChatComponent>;

  beforeEach(async () => {
    localStorage.removeItem(UnifiedChatComponent.NO_DETAILS_MODE_KEY);
    localStorage.removeItem('unified_chat_sessions');
    localStorage.removeItem('unified_chat_sessions:active');

    const agentChat = jasmine.createSpyObj('LocalAgentChatService', [
      'getStreamingContent', 'getStreamingComplete', 'getStreamingError', 'getChatStats', 'getSources',
      'getFilesModified', 'sendMessage', 'cancelStreaming', 'createSession', 'getToolUse', 'getCompaction',
      'getContextBudget'
    ]);
    for (const stream of ['getStreamingContent', 'getStreamingComplete', 'getStreamingError', 'getChatStats',
      'getSources', 'getFilesModified', 'getToolUse', 'getCompaction', 'getContextBudget']) {
      agentChat[stream].and.returnValue(new Subject<any>().asObservable());
    }
    const rag = jasmine.createSpyObj('ConversationalRagService', ['getStatus', 'buildOptions']);
    rag.getStatus.and.returnValue(of({ available: false }));
    rag.buildOptions.and.returnValue({});
    const agents = jasmine.createSpyObj('AgentService', [
      'getAllAgents', 'getAvailableAgents', 'getChatHarnessAgents', 'refreshChatHarnessAgents', 'getKompileLocalStatus'
    ], { agents$: new Subject<any[]>().asObservable() });
    for (const list of ['getAllAgents', 'getAvailableAgents', 'getChatHarnessAgents', 'refreshChatHarnessAgents']) {
      agents[list].and.returnValue(of([]));
    }
    agents.getKompileLocalStatus.and.returnValue(of({ connected: false, modelLoaded: false, stagingUrl: null }));
    const storage = jasmine.createSpyObj('ChatStorageService', ['getSessions', 'saveSession', 'deleteSession', 'getSession']);
    storage.getSessions.and.returnValue([]);
    const history = jasmine.createSpyObj('ChatHistoryService', [
      'getSessions', 'createSession', 'getSession', 'addMessage', 'getSessionMessages', 'deleteSession',
      'updateSessionTitle', 'getMessageContent'
    ]);
    history.getSessions.and.returnValue(of([]));
    const transcripts = jasmine.createSpyObj('CliTranscriptService', [
      'listSessions', 'discoverSources', 'getTranscript', 'getSyncStatus'
    ]);
    transcripts.listSessions.and.returnValue(of([]));
    transcripts.discoverSources.and.returnValue(of({}));
    transcripts.getSyncStatus.and.returnValue(of({ running: false }));
    const folders = jasmine.createSpyObj('FolderService', ['getFolders', 'getFolderFiles'], {
      folders$: new Subject<any[]>().asObservable(),
      selectedFolder$: new Subject<any>().asObservable()
    });
    folders.getFolders.and.returnValue(of([]));
    const modelContext = jasmine.createSpyObj('ModelContextService', ['refresh', 'getStagingModelCardUrl'], {
      context$: new Subject<any>().asObservable(),
      loading$: new Subject<boolean>().asObservable(),
      backendUrl: '/api'
    });
    const webSocket = jasmine.createSpyObj('WebSocketService', ['subscribeToMonitor', 'unsubscribeFromMonitor']);
    webSocket.subscribeToMonitor.and.returnValue(new Subject<any>().asObservable());

    await TestBed.configureTestingModule({
      imports: [
        FormsModule,
        NoopAnimationsModule,
        HttpClientTestingModule,
        MatButtonModule,
        MatIconModule,
        MatMenuModule,
        StickyBottomScrollDirective
      ],
      declarations: [UnifiedChatComponent],
      providers: [
        { provide: ConversationalRagService, useValue: rag },
        { provide: LocalAgentChatService, useValue: agentChat },
        { provide: AgentService, useValue: agents },
        { provide: ChatStorageService, useValue: storage },
        { provide: ChatHistoryService, useValue: history },
        { provide: CliTranscriptService, useValue: transcripts },
        { provide: FolderService, useValue: folders },
        { provide: ModelContextService, useValue: modelContext },
        { provide: WebSocketService, useValue: webSocket },
        { provide: MatDialog, useValue: jasmine.createSpyObj('MatDialog', ['open']) }
      ],
      schemas: [CUSTOM_ELEMENTS_SCHEMA]
    }).compileComponents();

    fixture = TestBed.createComponent(UnifiedChatComponent);
    component = fixture.componentInstance;
    fixture.detectChanges();
  });

  afterEach(() => {
    localStorage.removeItem(UnifiedChatComponent.NO_DETAILS_MODE_KEY);
    localStorage.removeItem('unified_chat_sessions');
    localStorage.removeItem('unified_chat_sessions:active');
    fixture.destroy();
  });

  function renderToolCallAnswer(): HTMLDetailsElement {
    const call: ToolUseEvent = {
      tool: 'bash',
      input: '{"command":"echo hi"}',
      callId: 'call-1',
      status: 'completed',
      ok: true,
      textOffset: 0,
      detail: {
        displayName: 'Bash',
        title: 'echo hi',
        sections: [{ label: 'output', runs: [{ text: 'hi' }] }]
      }
    };
    component.messages = [
      { id: 'u1', role: 'user', content: 'Run echo hi', timestamp: new Date() },
      {
        id: 'a1',
        role: 'assistant',
        content: 'Done.',
        isStreaming: false,
        timestamp: new Date(),
        toolUses: [call]
      }
    ] as any[];
    (component as any).cdr.markForCheck();
    fixture.detectChanges();
    return fixture.nativeElement.querySelector('[data-testid="tool-call-card"]') as HTMLDetailsElement;
  }

  it('expands tool call cards with sections by default and collapses them when No details mode is enabled', () => {
    const card = renderToolCallAnswer();
    expect(component.noDetailsMode).toBeFalse();
    expect(card.hasAttribute('open')).toBeTrue();

    const toggleBtn = fixture.nativeElement.querySelector('[data-testid="no-details-toggle-btn"]') as HTMLButtonElement;
    expect(toggleBtn).not.toBeNull();
    toggleBtn.click();
    fixture.detectChanges();

    expect(component.noDetailsMode).toBeTrue();
    expect(card.hasAttribute('open')).toBeFalse();
    expect(localStorage.getItem(UnifiedChatComponent.NO_DETAILS_MODE_KEY)).toBe('true');

    // Toggling off restores expanded tool results and clears persistence.
    toggleBtn.click();
    fixture.detectChanges();
    expect(component.noDetailsMode).toBeFalse();
    expect(card.hasAttribute('open')).toBeTrue();
    expect(localStorage.getItem(UnifiedChatComponent.NO_DETAILS_MODE_KEY)).toBeNull();
  });

  it('restores No details mode from localStorage on init so new tool calls start collapsed', () => {
    localStorage.setItem(UnifiedChatComponent.NO_DETAILS_MODE_KEY, 'true');
    const freshFixture = TestBed.createComponent(UnifiedChatComponent);
    const freshComponent = freshFixture.componentInstance;
    freshFixture.detectChanges();
    try {
      expect(freshComponent.noDetailsMode).toBeTrue();
      freshComponent.messages = [
        {
          id: 'a2',
          role: 'assistant',
          content: 'Finished.',
          isStreaming: false,
          timestamp: new Date(),
          toolUses: [{
            tool: 'read',
            input: '{"path":"a.txt"}',
            callId: 'call-2',
            status: 'completed',
            ok: true,
            textOffset: 0,
            detail: {
              displayName: 'Read',
              sections: [{ label: 'output', runs: [{ text: 'file contents' }] }]
            }
          }]
        }
      ] as any[];
      (freshComponent as any).cdr.markForCheck();
      freshFixture.detectChanges();
      const card = freshFixture.nativeElement.querySelector('[data-testid="tool-call-card"]') as HTMLDetailsElement;
      expect(card).not.toBeNull();
      expect(card.hasAttribute('open')).toBeFalse();
    } finally {
      freshFixture.destroy();
    }
  });
});

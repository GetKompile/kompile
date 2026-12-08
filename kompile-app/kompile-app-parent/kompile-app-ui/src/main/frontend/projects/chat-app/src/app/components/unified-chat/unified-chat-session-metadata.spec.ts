import { ChangeDetectorRef, CUSTOM_ELEMENTS_SCHEMA } from '@angular/core';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { FormsModule } from '@angular/forms';
import { NoopAnimationsModule } from '@angular/platform-browser/animations';
import { HttpClientTestingModule, HttpTestingController } from '@angular/common/http/testing';
import { MatDialog } from '@angular/material/dialog';
import { MatMenuModule } from '@angular/material/menu';
import { MatSnackBar } from '@angular/material/snack-bar';
import { of, Subject } from 'rxjs';
import { LocalAgentChatService } from '@shared/services/local-agent-chat.service';
import { ChatStorageService } from '@shared/services/chat-storage.service';
import { ConversationalRagService } from '@shared/services/conversational-rag.service';
import { AgentService } from '@shared/services/agent.service';
import { ChatHistoryService } from '@shared/services/chat-history.service';
import { CliTranscriptService } from '@shared/services/cli-transcript.service';
import { FolderService } from '@shared/services/folder.service';
import { ModelContextService } from '@shared/services/model-context.service';
import { WebSocketService } from '@shared/services/websocket.service';
import { AgentProvider } from '@shared/models/api-models';
import { UnifiedChatComponent } from './unified-chat.component';
import { ChatModelSelectorComponent } from '../chat-model-selector/chat-model-selector.component';
import { CostReportComponent } from '../cost-report/cost-report.component';
import { DashboardReportComponent } from '../dashboard-report/dashboard-report.component';

describe('UnifiedChat 3rd-party session metadata dropdown', () => {
  let fixture: ComponentFixture<UnifiedChatComponent>;
  let component: UnifiedChatComponent;

  beforeEach(async () => {
    const agentChatServiceSpy = jasmine.createSpyObj('LocalAgentChatService', [
      'getStreamingContent', 'getStreamingComplete', 'getStreamingError',
      'getChatStats', 'getSources', 'getFilesModified', 'sendMessage',
      'cancelStreaming', 'createSession', 'getToolUse', 'getCompaction', 'getContextBudget',
      'getCommandOutcomes', 'getSessionConfig'
    ]);
    agentChatServiceSpy.backendUrl = '/api';
    agentChatServiceSpy.getSessionConfig.and.returnValue(of({
      menu: 'config',
      available: true,
      model: {
        menu: 'model',
        provider: 'openai',
        currentModel: 'm1',
        vendors: [{ vendor: 'openai', display: 'OpenAI', current: true }, { vendor: 'anthropic', display: 'Anthropic' }],
        models: [{ id: 'm1', current: true }, { id: 'm2' }]
      }
    }));
    agentChatServiceSpy.getStreamingContent.and.returnValue(new Subject<string>().asObservable());
    agentChatServiceSpy.getStreamingComplete.and.returnValue(new Subject<any>().asObservable());
    agentChatServiceSpy.getStreamingError.and.returnValue(new Subject<string>().asObservable());
    agentChatServiceSpy.getChatStats.and.returnValue(new Subject<any>().asObservable());
    agentChatServiceSpy.getSources.and.returnValue(new Subject<any>().asObservable());
    agentChatServiceSpy.getFilesModified.and.returnValue(new Subject<any>().asObservable());
    agentChatServiceSpy.getToolUse.and.returnValue(new Subject<any>().asObservable());
    agentChatServiceSpy.getCompaction.and.returnValue(new Subject<any>().asObservable());
    agentChatServiceSpy.getCommandOutcomes.and.returnValue(new Subject<any>().asObservable());
    agentChatServiceSpy.getContextBudget.and.returnValue(of(null));
    agentChatServiceSpy.sendMessage.and.returnValue(Promise.resolve());
    agentChatServiceSpy.createSession.and.returnValue({
      id: 'native-session-1', name: 'Claude Code Session', messages: [], createdAt: new Date().toISOString()
    });

    const agentServiceSpy = jasmine.createSpyObj('AgentService', [
      'getAllAgents', 'getAvailableAgents', 'getChatHarnessAgents',
      'refreshChatHarnessAgents', 'getKompileLocalStatus', 'getUsageAlarms'
    ], { agents$: new Subject<AgentProvider[]>().asObservable() });
    agentServiceSpy.getAllAgents.and.returnValue(of([]));
    agentServiceSpy.getAvailableAgents.and.returnValue(of([]));
    agentServiceSpy.getChatHarnessAgents.and.returnValue(of([
      { name: 'coder', displayName: 'Coder', available: true, agentType: 'HARNESS' } as AgentProvider
    ]));
    agentServiceSpy.refreshChatHarnessAgents.and.returnValue(of([]));
    agentServiceSpy.getUsageAlarms.and.returnValue(of([]));

    const chatStorageServiceSpy = jasmine.createSpyObj('ChatStorageService', [
      'getSessions', 'saveSession', 'deleteSession', 'getSession'
    ]);
    chatStorageServiceSpy.getSessions.and.returnValue([]);
    const chatHistoryServiceSpy = jasmine.createSpyObj('ChatHistoryService', [
      'getSessions', 'createSession', 'getSession', 'addMessage',
      'getSessionMessages', 'deleteSession', 'updateSessionTitle', 'getMessageContent'
    ]);
    chatHistoryServiceSpy.getSessions.and.returnValue(of([]));
    const cliTranscriptServiceSpy = jasmine.createSpyObj('CliTranscriptService', [
      'listSessions', 'discoverSources', 'getTranscript', 'getSyncStatus'
    ]);
    cliTranscriptServiceSpy.listSessions.and.returnValue(of([]));
    cliTranscriptServiceSpy.discoverSources.and.returnValue(of({}));
    cliTranscriptServiceSpy.getSyncStatus.and.returnValue(of({
      running: false, sourceIndex: 0, totalSources: 0, sourcePending: 0, sourceImported: 0
    } as any));
    const folderServiceSpy = jasmine.createSpyObj('FolderService', [
      'getFolders', 'getFolderFiles', 'associateSession', 'disassociateSession'
    ], {
      folders$: new Subject<any[]>().asObservable(),
      selectedFolder$: new Subject<any>().asObservable()
    });
    folderServiceSpy.getFolders.and.returnValue(of([]));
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
    const ragServiceSpy = jasmine.createSpyObj('ConversationalRagService', ['getStatus']);
    ragServiceSpy.getStatus.and.returnValue(of({ available: false, service: '' }));

    await TestBed.configureTestingModule({
      declarations: [UnifiedChatComponent],
      imports: [
        FormsModule,
        NoopAnimationsModule,
        HttpClientTestingModule,
        MatMenuModule,
        ChatModelSelectorComponent,
        CostReportComponent,
        DashboardReportComponent
      ],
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
        { provide: MatDialog, useValue: jasmine.createSpyObj('MatDialog', ['open']) },
        { provide: MatSnackBar, useValue: jasmine.createSpyObj('MatSnackBar', ['open']) }
      ],
      schemas: [CUSTOM_ELEMENTS_SCHEMA]
    }).compileComponents();

    const httpMock = TestBed.inject(HttpTestingController);
    fixture = TestBed.createComponent(UnifiedChatComponent);
    component = fixture.componentInstance;
    component.workingDirectory = '/workspace/demo';
    component.workspaceChat = {
      id: 'native-claude-1',
      name: 'Claude Code Session',
      nativeSource: 'claude-code',
      framework: 'standard'
    };
    fixture.detectChanges();
    const transcriptReqs = httpMock.match(req => req.url.includes('/agents/chat/workspace/transcript'));
    expect(transcriptReqs.length).toBeGreaterThan(0);
    for (const req of transcriptReqs) {
      req.flush({
        sessionId: 'native-claude-1',
        turns: [{ role: 'user', content: 'Hello', timestamp: 1 }],
        totalTurns: 1,
        startIndex: 0,
        hasMore: false,
        externallyActive: false,
        metadata: {
          source: 'claude-code',
          sourceDisplayName: 'Claude Code',
          framework: 'standard',
          provider: 'anthropic',
          model: 'claude-opus-4-6',
          thinkingLevel: 'high',
          route: 'Claude Code · claude-opus-4-6 · high',
          gitBranch: 'feat/metadata-dropdown'
        }
      });
    }
    fixture.debugElement.injector.get(ChangeDetectorRef).markForCheck();
    fixture.detectChanges();
    await fixture.whenStable();
    fixture.detectChanges();
  });

  afterEach(() => fixture.destroy());

  it('renders all 3rd-party session metadata in the header dropdown and feeds the model selector dropdowns', () => {
    const summary = fixture.nativeElement.querySelector('[data-testid="active-chat-model-badge"]') as HTMLElement;
    expect(summary).toBeTruthy();
    expect(summary.textContent).toContain('Claude Code · claude-opus-4-6 · high');

    const panel = fixture.nativeElement.querySelector('[data-testid="session-metadata-dropdown-panel"]') as HTMLElement;
    expect(panel).toBeTruthy();
    expect(panel.textContent).toContain('Claude Code (claude-code)');
    expect(panel.textContent).toContain('claude-opus-4-6');
    expect(panel.textContent).toContain('anthropic');
    expect(panel.textContent).toContain('high');
    expect(panel.textContent).toContain('standard');
    expect(panel.textContent).toContain('feat/metadata-dropdown');
    expect(panel.textContent).toContain('native-claude-1');
    expect(panel.textContent).toContain('/workspace/demo');

    const vendorSelect = fixture.nativeElement.querySelector('[data-testid="model-vendor-select"]') as HTMLSelectElement;
    const modelSelect = fixture.nativeElement.querySelector('[data-testid="chat-model-select"]') as HTMLSelectElement;
    const thinkingSelect = fixture.nativeElement.querySelector('[data-testid="chat-thinking-select"]') as HTMLSelectElement;
    expect(vendorSelect.value).toBe('anthropic');
    expect(modelSelect.value).toBe('claude-opus-4-6');
    expect(thinkingSelect.value).toBe('high');
  });
});

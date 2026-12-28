import { ComponentFixture, TestBed } from '@angular/core/testing';
import { ChangeDetectorRef, CUSTOM_ELEMENTS_SCHEMA } from '@angular/core';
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
import { AgentProvider, CommandEventData, CommandOutcome, LocalAgentSession } from '@shared/models/api-models';
import { UnifiedChatComponent } from './unified-chat.component';
import { CommandConfigDialogComponent, CommandConfigDialogData } from '../command-config-dialog/command-config-dialog.component';
import { ChatModelSelectorComponent } from '../chat-model-selector/chat-model-selector.component';
import { CostReportComponent } from '../cost-report/cost-report.component';
import { DashboardReportComponent } from '../dashboard-report/dashboard-report.component';

/** Fixture-mounted TestBed harness (mirrors unified-chat-rag.spec.ts) for DOM assertions. */
function createMenuTestBed() {
  const agentChatServiceSpy = jasmine.createSpyObj('LocalAgentChatService', [
    'getStreamingContent', 'getStreamingComplete', 'getStreamingError',
    'getChatStats', 'getSources', 'getFilesModified', 'sendMessage',
    'cancelStreaming', 'createSession', 'getToolUse', 'getCompaction', 'getContextBudget',
    'getCommandOutcomes', 'getSessionConfig'
  ]);
  const agentServiceSpy = jasmine.createSpyObj('AgentService', [
    'getAllAgents', 'getAvailableAgents', 'getChatHarnessAgents',
    'refreshChatHarnessAgents', 'getKompileLocalStatus'
  ], { agents$: new Subject<AgentProvider[]>().asObservable() });
  const chatStorageServiceSpy = jasmine.createSpyObj('ChatStorageService', [
    'getSessions', 'saveSession', 'deleteSession', 'getSession'
  ]);
  const chatHistoryServiceSpy = jasmine.createSpyObj('ChatHistoryService', [
    'getSessions', 'createSession', 'getSession', 'addMessage',
    'getSessionMessages', 'deleteSession', 'updateSessionTitle', 'getMessageContent'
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
  const ragServiceSpy = jasmine.createSpyObj('ConversationalRagService', ['getStatus']);
  ragServiceSpy.getStatus.and.returnValue(of({ available: false, service: '' }));
  const dialogSpy = jasmine.createSpyObj('MatDialog', ['open']);

  agentChatServiceSpy.getSessionConfig.and.returnValue(of({ menu: 'config', available: true, model: {
    menu: 'model', provider: 'openai', currentModel: 'm1',
    vendors: [{ vendor: 'openai', current: true }], models: [{ id: 'm1', current: true }, { id: 'm2' }]
  } }));
  agentChatServiceSpy.getStreamingContent.and.returnValue(new Subject<string>().asObservable());
  agentChatServiceSpy.getStreamingComplete.and.returnValue(new Subject<any>().asObservable());
  agentChatServiceSpy.getStreamingError.and.returnValue(new Subject<string>().asObservable());
  agentChatServiceSpy.getChatStats.and.returnValue(new Subject<any>().asObservable());
  agentChatServiceSpy.getSources.and.returnValue(new Subject<any>().asObservable());
  agentChatServiceSpy.getFilesModified.and.returnValue(new Subject<any>().asObservable());
  agentChatServiceSpy.getToolUse.and.returnValue(new Subject<any>().asObservable());
  agentChatServiceSpy.getCompaction.and.returnValue(new Subject<any>().asObservable());
  agentChatServiceSpy.sendMessage.and.returnValue(Promise.resolve());
  agentChatServiceSpy.createSession.and.returnValue({
    id: 'agent-session-1', name: 'Test Session', messages: [],
    createdAt: new Date().toISOString()
  });
  agentServiceSpy.getAllAgents.and.returnValue(of([]));
  agentServiceSpy.getAvailableAgents.and.returnValue(of([]));
  agentServiceSpy.getChatHarnessAgents.and.returnValue(of([
    { name: 'coder', displayName: 'Coder', available: true, agentType: 'HARNESS' } as AgentProvider
  ]));
  agentChatServiceSpy.getContextBudget.and.returnValue(of(null));
  agentServiceSpy.refreshChatHarnessAgents.and.returnValue(of([]));
  chatStorageServiceSpy.getSessions.and.returnValue([]);
  chatHistoryServiceSpy.getSessions.and.returnValue(of([]));
  cliTranscriptServiceSpy.listSessions.and.returnValue(of([]));
  cliTranscriptServiceSpy.discoverSources.and.returnValue(of({}));
  cliTranscriptServiceSpy.getSyncStatus.and.returnValue(of({
    running: false, sourceIndex: 0, totalSources: 0, sourcePending: 0, sourceImported: 0
  } as any));
  folderServiceSpy.getFolders.and.returnValue(of([]));

  return {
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

// Real component send/completion subscriptions and real SSE transport; no lifecycle polling.
describe('UnifiedChat command outcomes', () => {
  let component: UnifiedChatComponent;
  let service: LocalAgentChatService;
  let send: jasmine.Spy;
  let fetchSpy: jasmine.Spy;
  let savedStorage: string | null;
  let savedActive: string | null;
  const agent = { name: 'coder', displayName: 'Coder' } as AgentProvider;
  const event = (name: string, data: unknown) => `event: ${name}\ndata: ${JSON.stringify(data)}\n\n`;
  const response = (events: string) => new Response(new ReadableStream<Uint8Array>({
    start(controller) {
      const bytes = new TextEncoder().encode(events);
      controller.enqueue(bytes.slice(0, 37));
      controller.enqueue(bytes.slice(37));
      controller.close();
    }
  }), { status: 200 });

  beforeEach(() => {
    savedStorage = localStorage.getItem('unified_chat_sessions');
    savedActive = localStorage.getItem('unified_chat_sessions:active');
    localStorage.removeItem('unified_chat_sessions');
    localStorage.removeItem('unified_chat_sessions:active');
    TestBed.configureTestingModule({
      imports: [HttpClientTestingModule],
      providers: [LocalAgentChatService, {
        provide: ChatStorageService,
        useValue: jasmine.createSpyObj('storage', ['updateSession', 'updateTab'])
      }]
    });
    service = TestBed.inject(LocalAgentChatService);
    const unused = null as any;
    const cdr = jasmine.createSpyObj('cdr', ['detach', 'reattach', 'detectChanges', 'markForCheck']);
    // dialog is ctor param 16 (ragService..sanitizer then dialog): a spy so
    // /clear hand-off assertions can observe closeAll.
    const dialogSpy = jasmine.createSpyObj('MatDialog', ['open', 'closeAll']);
    component = new UnifiedChatComponent(
      unused, service, unused, unused, unused, unused, unused, unused, unused,
      unused, unused, unused, cdr, unused, unused, dialogSpy, unused, unused, unused
    );
    spyOn<any>(component, 'updateMonitorSubscription');
    spyOn<any>(component, 'refreshContextBudget');
    // These tests supply command SSE, not the independent ongoing-run discovery endpoint.
    spyOn(component, 'resumeSavedRun');
    component.selectedAgent = agent;
    component.agents = [agent];
    component.newChat();
    send = spyOn(service, 'sendMessage').and.callThrough();
    fetchSpy = spyOn(window, 'fetch');
  });

  afterEach(() => {
    (component as any).cleanupStreaming();
    (component as any).unsubscribeStreamingSubs();
    if (savedStorage === null) localStorage.removeItem('unified_chat_sessions');
    else localStorage.setItem('unified_chat_sessions', savedStorage);
    if (savedActive === null) localStorage.removeItem('unified_chat_sessions:active');
    else localStorage.setItem('unified_chat_sessions:active', savedActive);
  });

  it('renders and persists each live turn separately without duplicating terminal text', async () => {
    fetchSpy.and.resolveTo(response(event('start', { processId: 'harness-turns' })
      + event('turn_started', { turnId: 1, source: 'initial', text: '' })
      + event('chunk', 'first answer') + event('turn_complete', { turnId: 1, text: 'first answer' })
      + event('turn_started', { turnId: 2, source: 'user', text: 'follow up' })
      + event('chunk', 'second answer') + event('turn_complete', { turnId: 2, text: 'second answer' })
      + event('complete', { content: 'second answer' })));
    component.userInput = 'original'; component.sendMessage();
    await send.calls.mostRecent().returnValue;
    expect(component.messages.map(message => message.content)).toEqual(['original', 'first answer', 'follow up', 'second answer']);
    expect(component.messages.map(message => message.role)).toEqual(['user', 'assistant', 'user', 'assistant']);
    expect(component.messages.every(message => !message.isStreaming)).toBeTrue();
    expect(component.currentSession?.messages.length).toBe(4);
  });

  for (const [command, status] of [
    ['/help', 'COMPLETED'], ['/usage', 'COMPLETED'], ['/missing', 'UNKNOWN_COMMAND'],
    ['/login', 'TERMINAL_REQUIRED'], ['/resume', 'LIVE_SESSION_REQUIRED'],
    ['/unsupported', 'NOT_YET_SUPPORTED']
  ]) {
    it(`persists ${command} ${status} as system output and excludes it from subsequent context`, async () => {
      const outcome: CommandOutcome = {
        command, status, text: `CLI ${status}`, ok: status === 'COMPLETED',
        exit: status === 'COMPLETED' ? 0 : 2
      };
      fetchSpy.and.resolveTo(response(event('command', outcome)
        + event('complete', { content: outcome.text, commandOutcome: outcome })));
      component.userInput = command;
      component.sendMessage();
      await send.calls.mostRecent().returnValue;
      expect(component.isStreaming).toBeFalse();
      expect(component.messages.length).toBe(2);
      const [input, output] = component.messages;
      expect(input.commandOnly).toBeTrue();
      expect(input.commandOutcome).toEqual(outcome);
      expect(output.role).toBe('system');
      expect(output.kind).toBe('notice');
      expect(output.content).toBe(outcome.text);
      expect(output.commandOnly).toBeTrue();
      expect(output.commandOutcome).toEqual(outcome);
      expect(output.agent).toBeUndefined();
      expect(output.tokenMetrics).toBeUndefined();
      expect(output.isStreaming).toBeFalse();
      expect(output.error).not.toBeTrue();
      expect(component.estimatedContextTokens).toBe(0);
      const compact = spyOn(service, 'compactChat');
      await component.compactContext(false);
      expect(compact).not.toHaveBeenCalled();

      // Reload the persisted visible transcript and the independently stored wire session.
      const wire = JSON.parse(JSON.stringify(component['agentSession'])) as LocalAgentSession;
      const sessions = JSON.parse(localStorage.getItem('unified_chat_sessions')!);
      component.loadSession(sessions[0]);
      expect(component.messages[0].commandOnly).toBeTrue();
      expect(component.messages[1].commandOutcome).toEqual(outcome);
      expect(component.messages[1].role).toBe('system');
      expect(component.messages[1].agent).toBeUndefined();
      component['agentSession'] = wire;
      const raw = '  /custom-skill  first\n second  \n';
      fetchSpy.and.resolveTo(response(event('complete', { content: 'model answer' })));
      component.userInput = raw;
      component.sendMessage();
      await send.calls.mostRecent().returnValue;
      let request = JSON.parse(String(fetchSpy.calls.mostRecent().args[1].body));
      expect(request.message).toBe(raw);
      expect(request.chatHistory).toEqual([]);
      expect(component.messages[2].content).toBe(raw);
      expect(component.messages[2].commandOnly).not.toBeTrue();
      expect(component.messages[3].role).toBe('assistant');
      expect(component.messages[3].agent).toBe(agent);
      fetchSpy.and.resolveTo(response(event('complete', { content: 'next answer' })));
      component.userInput = 'follow up';
      component.sendMessage();
      await send.calls.mostRecent().returnValue;
      request = JSON.parse(String(fetchSpy.calls.mostRecent().args[1].body));
      expect(request.chatHistory).toEqual([
        { role: 'USER', content: raw }, { role: 'ASSISTANT', content: 'model answer' }
      ]);
    });
  }

  it('uses trim only to reject blank input', () => {
    component.userInput = ' \n\t ';
    component.sendMessage();
    expect(send).not.toHaveBeenCalled();
    expect(component.messages).toEqual([]);
  });

  describe('/usage panel', () => {
    const usageOutcome: CommandOutcome = {
      command: '/usage', status: 'COMPLETED',
      text: 'Vendor usage — OpenAI Codex\n5-hour window: 40% used, 60% remaining; resets 2026-10-17T01:00:00Z',
      ok: true, exit: 0
    };

    it('the header button requests usage without consuming the composer draft or attachments', async () => {
      component.userInput = 'Unfinished draft';
      const attachments = [{ name: 'draft.txt' }] as any;
      component.pendingAttachments = attachments;
      fetchSpy.and.resolveTo(response(event('command', usageOutcome)
        + event('complete', { content: usageOutcome.text, commandOutcome: usageOutcome })));
      component.showVendorUsage();
      await send.calls.mostRecent().returnValue;
      expect(component.userInput).toBe('Unfinished draft');
      expect(component.pendingAttachments).toBe(attachments);
      // It went through the same sendMessage path, as the CLI command itself does.
      expect(send).toHaveBeenCalled();
      expect(component.vendorUsage?.text).toContain('5-hour window');
      expect(component.vendorUsage?.ok).toBeTrue();
      expect(component.vendorUsageLoading).toBeFalse();
    });

    it('a failed lookup renders its vendor guidance as a failure, without deleting the draft', async () => {
      const failed: CommandOutcome = {
        command: '/usage', status: 'COMPLETED',
        text: 'Vendor usage — Anthropic\nAnthropic does not expose remaining API credit through an inference API key.',
        ok: true, exit: 0
      };
      component.userInput = 'Keep me';
      fetchSpy.and.resolveTo(response(event('command', failed)
        + event('complete', { content: failed.text, commandOutcome: failed })));
      component.showVendorUsage();
      await send.calls.mostRecent().returnValue;
      expect(component.vendorUsage?.text).toContain('does not expose remaining API credit');
      expect(component.userInput).toBe('Keep me');
    });
  });

  describe('/model menu', () => {
    const modelMenu: CommandEventData = {
      menu: 'model',
      provider: 'custom',
      currentModel: 'm-large',
      liveListingAvailable: true,
      note: 'offline snapshot',
      models: [
        { id: 'm-small', display: 'Small', contextLimit: 8192 },
        { id: 'm-large', contextLimit: 32768, current: true }
      ]
    };
    const menuOutcome: CommandOutcome = {
      command: '/model', status: 'INTERACTION_REQUIRED',
      text: 'Available models for provider \'custom\'.', ok: true, exit: 0,
      data: modelMenu
    };
    const appliedOutcome: CommandOutcome = {
      command: '/model', status: 'INTERACTION_REQUIRED',
      text: 'Model selection saved for this session: m-small', ok: true, exit: 0,
      data: { state: { sessionId: 'web-abc', workingDirectory: '/project', model: 'm-small' } }
    };
    const invalidOutcome: CommandOutcome = {
      command: '/model', status: 'INVALID',
      text: "Unknown model: 'nope' is not in the provider's known catalog.",
      ok: false, exit: 2
    };

    it('renders the picker from a mocked command SSE and labels entries with id, display, and context', async () => {
      fetchSpy.and.resolveTo(response(event('command', menuOutcome)
        + event('complete', { content: menuOutcome.text, commandOutcome: menuOutcome })));
      component.userInput = '/model';
      component.sendMessage();
      await send.calls.mostRecent().returnValue;

      expect(component.messages.length).toBe(2);
      expect(component.messages[1].commandOutcome?.data).toEqual(modelMenu);
      expect(component.messages[1].commandOutcome?.data?.menu).toBe('model');
      // Entries carry the full menu payload; the current one is flagged.
      expect(component.messages[1].commandOutcome?.data?.models!.map(m => m.display || m.id))
        .toEqual(['Small', 'm-large']);
      expect(component.messages[1].commandOutcome?.data?.models!.find(m => m.id === 'm-large')?.current)
        .toBeTrue();
    });

    it('selecting an option sends the raw "/model <id>" text through the same send path', async () => {
      fetchSpy.and.resolveTo(response(event('command', menuOutcome)
        + event('complete', { content: menuOutcome.text, commandOutcome: menuOutcome })));
      component.userInput = '/model';
      component.sendMessage();
      await send.calls.mostRecent().returnValue;

      fetchSpy.and.resolveTo(response(event('command', appliedOutcome)
        + event('complete', { content: appliedOutcome.text, commandOutcome: appliedOutcome })));
      component.selectModel('m-small');
      expect(component.userInput).toBe(''); // consumed by sendMessage()
      await send.calls.mostRecent().returnValue;

      const request = JSON.parse(String(fetchSpy.calls.mostRecent().args[1].body));
      expect(request.message).toBe('/model m-small');
      const outcome = component.messages[3].commandOutcome!;
      expect(outcome.status).toBe('INTERACTION_REQUIRED');
      expect(outcome.data?.state?.model).toBe('m-small');
      // The raw command line stays in the visible transcript...
      expect(component.messages[2].content).toBe('/model m-small');
      // ...but never becomes model context.
      expect(component.estimatedContextTokens).toBe(0);
    });

    it('marks command turns command-only so they cannot pollute model history', async () => {
      fetchSpy.and.resolveTo(response(event('complete', { content: 'warm up' })));
      component.userInput = 'warm up';
      component.sendMessage();
      await send.calls.mostRecent().returnValue;

      fetchSpy.and.resolveTo(response(event('command', menuOutcome)
        + event('complete', { content: menuOutcome.text, commandOutcome: menuOutcome })));
      component.userInput = '/model';
      component.sendMessage();
      await send.calls.mostRecent().returnValue;

      fetchSpy.and.resolveTo(response(event('command', appliedOutcome)
        + event('complete', { content: appliedOutcome.text, commandOutcome: appliedOutcome })));
      component.selectModel('m-small');
      await send.calls.mostRecent().returnValue;

      // Only the genuine model turn survives in the wire history.
      const history = JSON.parse(String(fetchSpy.calls.mostRecent().args[1].body)).chatHistory;
      expect(history).toEqual([
        { role: 'USER', content: 'warm up' }, { role: 'ASSISTANT', content: 'warm up' }
      ]);
      // Both command turns carry the commandOnly markers (user + system each).
      const prior = component.messages.slice(0, -2);
      expect(prior.filter(m => m.role === 'user' && m.commandOnly).length).toBe(1);
      expect(prior.filter(m => m.role === 'system' && m.commandOnly).length).toBe(1);
      expect(component.messages[4].commandOnly).toBeTrue();
      expect(component.messages[5].commandOnly).toBeTrue();
    });

    it('INVALID outcomes show status text only, with no picker', async () => {
      fetchSpy.and.resolveTo(response(event('command', invalidOutcome)
        + event('complete', { content: invalidOutcome.text, commandOutcome: invalidOutcome })));
      component.userInput = '/model nope';
      component.sendMessage();
      await send.calls.mostRecent().returnValue;

      expect(component.messages.length).toBe(2);
      expect(component.messages[1].role).toBe('system');
      expect(component.messages[1].content).toContain("Unknown model: 'nope'");
      expect(component.messages[1].commandOutcome?.data?.menu).toBeUndefined();
    });

    it('/config and /provider answers open Session configuration once the answer completes', async () => {
      const open = spyOn(component, 'openCommandConfig');
      const configOutcome: CommandOutcome = {
        command: '/config', status: 'COMPLETED', text: 'Chat configuration', ok: true, exit: 0,
        data: { menu: 'session-config', section: 'route' }
      };
      fetchSpy.and.resolveTo(response(event('command', configOutcome)
        + event('complete', { content: configOutcome.text, commandOutcome: configOutcome })));
      component.userInput = '/config';
      component.sendMessage();
      await send.calls.mostRecent().returnValue;
      expect(open).toHaveBeenCalledTimes(1);

      // Other menus keep their inline pickers and open nothing.
      fetchSpy.and.resolveTo(response(event('command', menuOutcome)
        + event('complete', { content: menuOutcome.text, commandOutcome: menuOutcome })));
      component.userInput = '/model';
      component.sendMessage();
      await send.calls.mostRecent().returnValue;
      expect(open).toHaveBeenCalledTimes(1);
    });

    it('/title <text> renames the chat like a chat-list rename; reading the title renames nothing', async () => {
      const read: CommandOutcome = {
        command: '/title', status: 'COMPLETED', text: 'Session title: Old name', ok: true, exit: 0,
        data: { title: 'Old name' }
      };
      fetchSpy.and.resolveTo(response(event('command', read)
        + event('complete', { content: read.text, commandOutcome: read })));
      component.userInput = '/title';
      component.sendMessage();
      await send.calls.mostRecent().returnValue;
      const session = component.currentSession!;
      expect(session).toBeTruthy();
      expect(session.name).not.toBe('Old name');
      expect(session.titleManuallySet).toBeFalsy();

      const renamed: CommandOutcome = {
        command: '/title', status: 'COMPLETED', text: 'Session title updated: Release checklist', ok: true, exit: 0,
        data: { title: 'Release checklist', renamed: true }
      };
      fetchSpy.and.resolveTo(response(event('command', renamed)
        + event('complete', { content: renamed.text, commandOutcome: renamed })));
      component.userInput = '/title Release checklist';
      component.sendMessage();
      await send.calls.mostRecent().returnValue;
      expect(component.currentSession!.name).toBe('Release checklist');
      expect(component.currentSession!.titleManuallySet).toBeTrue();
      expect(component.activeChatTitle()).toBe('Release checklist');
    });

    it('selection is refused while a turn streams', async () => {
      let release!: (r: Response) => void;
      const pending = new Promise<Response>(resolve => { release = resolve; });
      fetchSpy.and.returnValue(pending);

      component.userInput = '/model';
      component.sendMessage();
      expect(component.isStreaming).toBeTrue();
      component.selectModel('m-small'); // must be ignored by the streaming guard
      expect(send).toHaveBeenCalledTimes(1);

      release(response(event('command', menuOutcome)
        + event('complete', { content: menuOutcome.text, commandOutcome: menuOutcome })));
      await send.calls.mostRecent().returnValue;
      expect(component.isStreaming).toBeFalse();
      // A second fetch needs a fresh body; reusing the consumed response hid a stream failure.
      fetchSpy.and.resolveTo(response(event('command', appliedOutcome)
        + event('complete', { content: appliedOutcome.text, commandOutcome: appliedOutcome })));
      component.selectModel('m-small'); // streaming done → dispatches now
      expect(send).toHaveBeenCalledTimes(2);
      await send.calls.mostRecent().returnValue;
    });

    it('applies data.state.model to the existing current-model display', async () => {
      (component as any).contextBudget = {
        agentName: 'coder', model: 'm-large', contextWindow: 32768,
        maxOutputTokens: 4096, inputBudgetTokens: 24576,
        source: 'kompile-cli-main', compactTriggerRatio: 0.85
      };
      fetchSpy.and.resolveTo(response(event('command', appliedOutcome)
        + event('complete', { content: appliedOutcome.text, commandOutcome: appliedOutcome })));
      component.userInput = '/model m-small';
      component.sendMessage();
      await send.calls.mostRecent().returnValue;

      expect((component as any).contextBudget.model).toBe('m-small');
    });

    it('armed /clear dispatch resolves and starts a fresh chat', async () => {
      const clearOutcome: CommandOutcome = {
        command: '/clear', status: 'INTERACTION_REQUIRED', text: 'Starting a new conversation.',
        ok: true, exit: 0, data: { menu: 'clear', sessionId: 'web-abc' }
      };
      fetchSpy.and.resolveTo(response(event('command', clearOutcome)
        + event('complete', { content: clearOutcome.text, commandOutcome: clearOutcome })));
      const newChat = spyOn(component, 'newChat');
      // closeAll is already a jasmine spy from the ctor's createSpyObj.
      const closeAll = (component as any).dialog.closeAll as jasmine.Spy;
      (component as any).performConversationClear();
      expect(component.clearOutcomeArmed).toBeTrue();
      component.userInput = '/clear';
      component.sendMessage();
      await send.calls.mostRecent().returnValue;

      expect(component.clearOutcomeArmed).toBeFalse();
      expect(closeAll).toHaveBeenCalled();
      expect(newChat).toHaveBeenCalled();
    });

    it('an unarmed clear outcome does not restart the chat', async () => {
      const clearOutcome: CommandOutcome = {
        command: '/clear', status: 'INTERACTION_REQUIRED', text: 'Starting a new conversation.',
        ok: true, exit: 0, data: { menu: 'clear' }
      };
      fetchSpy.and.resolveTo(response(event('command', clearOutcome)
        + event('complete', { content: clearOutcome.text, commandOutcome: clearOutcome })));
      const newChat = spyOn(component, 'newChat');
      component.userInput = '/clear';
      component.sendMessage();
      await send.calls.mostRecent().returnValue;
      expect(newChat).not.toHaveBeenCalled();
    });
  });
});

// DOM-level checks: the menu renders inside a real fixture and its select
// honors the streaming disable. Harness mirrors unified-chat-rag.spec.ts.
describe('UnifiedChat session configuration modal', () => {
  let fixture: ComponentFixture<UnifiedChatComponent>;
  let component: UnifiedChatComponent;
  let spies: ReturnType<typeof createMenuTestBed>;
  let savedStorage: string | null;
  let savedActive: string | null;

  beforeEach(async () => {
    savedStorage = localStorage.getItem('unified_chat_sessions');
    savedActive = localStorage.getItem('unified_chat_sessions:active');
    localStorage.removeItem('unified_chat_sessions');
    localStorage.removeItem('unified_chat_sessions:active');
    spies = createMenuTestBed();
    await TestBed.configureTestingModule({
      imports: [FormsModule, NoopAnimationsModule, HttpClientTestingModule, MatMenuModule, ChatModelSelectorComponent,
        CostReportComponent, DashboardReportComponent],
      declarations: [UnifiedChatComponent],
      providers: spies.providers,
      schemas: [CUSTOM_ELEMENTS_SCHEMA]
    }).compileComponents();
    fixture = TestBed.createComponent(UnifiedChatComponent);
    component = fixture.componentInstance;
    // The agent-list mock also supplies this persona, so ngOnInit keeps the
    // composer enabled rather than clearing selectedAgent on an empty list.
    component.selectedAgent = { name: 'coder', displayName: 'Coder' } as AgentProvider;
  });

  afterEach(() => {
    if (savedStorage === null) localStorage.removeItem('unified_chat_sessions');
    else localStorage.setItem('unified_chat_sessions', savedStorage);
    if (savedActive === null) localStorage.removeItem('unified_chat_sessions:active');
    else localStorage.setItem('unified_chat_sessions:active', savedActive);
  });

  it('places model/vendor dropdowns below the composer and reuses CLI dispatch without consuming a draft', async () => {
    fixture.detectChanges();
    await fixture.whenStable();
    const element: HTMLElement = fixture.nativeElement;
    const conversation = element.querySelector('[data-testid="conversation-area"]')!;
    const inputArea = element.querySelector('.input-area')!;
    const bottomConfig = element.querySelector('[data-testid="chat-bottom-config"]')!;
    expect(conversation.previousElementSibling?.classList.contains('active-chat-title')).toBeTrue();
    expect(inputArea.nextElementSibling).toBe(bottomConfig);
    expect(bottomConfig.querySelector('app-chat-model-selector')).not.toBeNull();
    expect(element.querySelector('select[aria-label="Model vendor"]')).not.toBeNull();
    const modelSelect = element.querySelector('select[aria-label="Chat model"]') as HTMLSelectElement;
    component.userInput = 'Unfinished draft';
    const attachments = [{ name: 'draft.txt' }] as any;
    component.pendingAttachments = attachments;
    const send = spyOn(component, 'sendMessage').and.callFake(() => {
      expect(component.userInput).toBe('/model m2');
      expect(component.pendingAttachments).toEqual([]);
      component.userInput = '';
    });
    modelSelect.value = 'm2';
    modelSelect.dispatchEvent(new Event('change'));
    expect(send).toHaveBeenCalledTimes(1);
    expect(component.userInput).toBe('Unfinished draft');
    expect(component.pendingAttachments).toBe(attachments);
    component.openWelcomeModelPicker();
    expect(document.activeElement).toBe(modelSelect);
  });

  it('dispatches thinking choices without consuming the composer draft or attachments', () => {
    component.userInput = 'Unfinished draft';
    const attachments = [{ name: 'draft.txt' }] as any;
    component.pendingAttachments = attachments;
    const send = spyOn(component, 'sendMessage').and.callFake(() => {
      expect(component.userInput).toBe('/thinking high');
      expect(component.pendingAttachments).toEqual([]);
    });
    component.selectThinking('high');
    expect(send).toHaveBeenCalledTimes(1);
    expect(component.userInput).toBe('Unfinished draft');
    expect(component.pendingAttachments).toBe(attachments);
    const select = spyOn(component as any, 'selectCliCommand');
    component.selectThinking('');
    expect(select).toHaveBeenCalledWith('/thinking', 'default');
    spyOnProperty(component, 'transcriptReadOnly', 'get').and.returnValue(true);
    component.selectThinking('low');
    expect(select).toHaveBeenCalledTimes(1);
    component.messages = [{ commandOutcome: { command: '/thinking high', status: 'INTERACTION_REQUIRED',
      text: 'saved', ok: true, exit: 0, data: { menu: 'thinking', currentThinking: 'high' } } }] as any;
    expect(component.modelSelectorOutcome?.data?.currentThinking).toBe('high');
  });

  it('binds document Ctrl+B and renders safe process activity controls while the composer is live', () => {
    fixture.detectChanges();
    component.isStreaming = true;
    const service = TestBed.inject(LocalAgentChatService);
    service.liveControlsReady = true;
    service.harnessActivity = { backgroundable: true, turnActive: true,
      tasks: [], processes: [{ id: 'proc-1', description: 'build', state: 'RUNNING', output: '<script>unsafe</script>' }] };
    const send = spyOn(component, 'sendHarnessControl').and.resolveTo();
    (component as any).cdr.markForCheck();
    fixture.detectChanges();
    const input = fixture.nativeElement.querySelector('[data-testid="chat-input"]') as HTMLTextAreaElement;
    expect(input.disabled).toBeFalse();
    const event = new KeyboardEvent('keydown', { key: 'b', ctrlKey: true, bubbles: true, cancelable: true });
    document.dispatchEvent(event);
    expect(event.defaultPrevented).toBeTrue();
    expect(send).toHaveBeenCalledOnceWith('background');
    const panel = fixture.nativeElement.querySelector('[data-testid="harness-activity"]');
    expect(panel.textContent).toContain('<script>unsafe</script>');
    expect(panel.querySelector('script')).toBeNull();
    const stop = Array.from(panel.querySelectorAll('button')).find((b: any) => b.textContent.includes('Stop process')) as HTMLButtonElement;
    stop.click();
    expect(send).toHaveBeenCalledWith('process_kill', 'proc-1');
  });

  it('lays processes out as the terminal /processes panel with details, wake-ups and opened logs', async () => {
    fixture.detectChanges();
    component.isStreaming = true;
    const service = TestBed.inject(LocalAgentChatService) as any;
    service.liveControlsReady = true;
    service.harnessActivity = { backgroundable: false, turnActive: true, tasks: [], processes: [
      { id: 'proc-2', description: 'tests', command: 'mvn test', state: 'FAILED', output: 'tail', exitCode: 1,
        startedAt: '2026-10-10T10:00:00Z', endedAt: '2026-10-10T10:00:04.200Z', durationMs: 4200, logFile: '/tmp/proc-2.log' },
      { id: 'proc-1', description: 'build', command: 'make', state: 'RUNNING', output: 'recent tail', pid: 4242,
        startedAt: '2026-10-10T10:00:00Z', durationMs: 187000, logFile: '/tmp/proc-1.log', details: { cwd: '/repo' },
        monitor: { message: 'check the build', armedAt: '2026-10-10T10:00:00Z' } },
      { id: 'judge-1', description: 'judge', state: 'RUNNING', kind: 'judge' }
    ] };
    const send = jasmine.createSpy('sendHarnessControl').and.callFake(async (action: string, targetId?: string) =>
      ({ ok: true, message: 'ok', ...(action === 'process_output' ? { output: `full log of ${targetId}` } : {}) }));
    service.sendHarnessControl = send;
    (component as any).cdr.markForCheck();
    fixture.detectChanges();

    const panel: HTMLElement = fixture.nativeElement.querySelector('[data-testid="harness-activity"]');
    expect(panel.querySelector('[data-testid="process-summary"]')!.textContent).toContain('1 running · 1 watching · 1 finished');
    expect(Array.from(panel.querySelectorAll('.process-group')).map(group => group.getAttribute('data-testid')))
      .toEqual(['process-group-watchers', 'process-group-running', 'process-group-recent']);
    const failed = panel.querySelector('[data-testid="process-group-recent"] summary')!.textContent!;
    expect(failed).toContain('✗');
    expect(failed).toContain('exit=1');
    expect(failed).toContain('took 4.2s');
    const running = panel.querySelector('[data-testid="process-group-running"] [data-testid="process-activity"]') as HTMLElement;
    expect(running.querySelector('summary')!.textContent).toContain('wakes agent on exit');
    const details = running.querySelector('[data-testid="process-details"]')!.textContent!;
    for (const value of ['4242', '/tmp/proc-1.log', 'cwd', '/repo']) expect(details).toContain(value);
    expect(running.querySelector('[data-testid="process-monitor"]')!.textContent).toContain('check the build');
    expect(running.textContent).toContain('recent tail');

    const button = (label: string) =>
      Array.from(running.querySelectorAll('button')).find(b => b.textContent!.includes(label)) as HTMLButtonElement;
    button('Cancel wake-up').click();
    await fixture.whenStable();
    expect(send).toHaveBeenCalledWith('process_unmonitor', 'proc-1', undefined);
    button('Open log').click();
    await fixture.whenStable();
    fixture.detectChanges();
    expect(send).toHaveBeenCalledWith('process_output', 'proc-1', undefined);
    expect(running.querySelector('[data-testid="process-log"]')!.textContent).toBe('full log of proc-1');
    expect(button('Reload log')).toBeTruthy();
    expect(component.processLogs['proc-2']).toBeUndefined();

    running.querySelector('summary')!.dispatchEvent(new KeyboardEvent('keydown', { key: 'Delete', bubbles: true, cancelable: true }));
    await fixture.whenStable();
    expect(send).toHaveBeenCalledWith('process_kill', 'proc-1', undefined);
    send.calls.reset();
    const finished = panel.querySelector('[data-testid="process-group-recent"] summary')!;
    finished.dispatchEvent(new KeyboardEvent('keydown', { key: 'Delete', bubbles: true, cancelable: true }));
    expect(send).not.toHaveBeenCalled();
  });

  it('retains child input DOM across snapshots and sends only to the selected child', () => {
    fixture.detectChanges();
    component.isStreaming = true;
    const service = TestBed.inject(LocalAgentChatService);
    service.liveControlsReady = true;
    const child = { id: 'child-1', type: 'coder', description: 'review', state: 'thinking', running: true, canSend: true, canCancel: true,
      durationMs: 4200, details: { vendor: 'anthropic', model: 'child-model', authentication: 'oauth', thinking: 'high',
        stream_output_tokens: '12', cache_read_tokens: '0', cache_creation_tokens: '0', tool_uses: '2', context_tokens: '100' } };
    service.harnessActivity = { backgroundable: false, turnActive: false, tasks: [], processes: [], subagents: [child] };
    (component as any).cdr.markForCheck(); fixture.detectChanges();
    const input = fixture.nativeElement.querySelector('[data-testid="subagent-activity"] textarea') as HTMLTextAreaElement;
    input.value = 'child follow-up';
    input.dispatchEvent(new Event('input', { bubbles: true }));
    const viewer = fixture.nativeElement.querySelector('[data-testid="subagent-activity"]');
    expect(viewer.textContent).toContain('anthropic / child-model');
    expect(viewer.textContent).toContain('~12 streaming out (estimated)');
    for (const label of ['Authentication', 'oauth', 'Thinking', 'high', 'Cache read tokens', 'Tool uses', 'Last input tokens', '4.2s'])
      expect(viewer.textContent).toContain(label);
    const details = viewer.querySelector('.agent-telemetry details') as HTMLDetailsElement;
    details.open = true;
    service.harnessActivity = { ...service.harnessActivity, subagents: [{ ...child, output: 'updated output',
      details: { ...child.details, input_tokens: '120', output_tokens: '42', stream_output_tokens: '0' } }] };
    (component as any).cdr.markForCheck(); fixture.detectChanges();
    expect(fixture.nativeElement.querySelector('[data-testid="subagent-activity"] textarea')).toBe(input);
    expect(input.value).toBe('child follow-up');
    expect(viewer.textContent).toContain('↑120 in · ↓42 out');
    expect(viewer.textContent).not.toContain('streaming out (estimated)');
    expect(viewer.querySelector('.agent-telemetry details')).toBe(details);
    expect(details.open).toBeTrue();
    const send = spyOn(component, 'sendHarnessControl').and.resolveTo();
    input.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', bubbles: true, cancelable: true }));
    expect(send).toHaveBeenCalledWith('subagent_input', 'child-1', 'child follow-up');
    const summary = fixture.nativeElement.querySelector('[data-testid="subagent-activity"] summary');
    summary.dispatchEvent(new KeyboardEvent('keydown', { key: 'Delete', bubbles: true, cancelable: true }));
    expect(send).toHaveBeenCalledWith('subagent_cancel', 'child-1');
  });

  it('renders typed native child prose, thinking and tools without parsing raw process logs as HTML', () => {
    fixture.detectChanges();
    const service = TestBed.inject(LocalAgentChatService);
    service.harnessActivity = { backgroundable: false, turnActive: false, tasks: [], processes: [
      { id: 'native-child', description: 'review', state: 'COMPLETED', details: { kind: 'subagent', vendor: 'openai', model: 'child-model',
        input_tokens: '100', output_tokens: '20' }, transcript: [
        { key: 'prompt', kind: 'user', toolName: '', summary: '', error: false, running: false,
          sections: [{ id: 'body', kind: 'user', title: '', content: '**User prompt** with `code` <script>bad()</script>' }] },
        { key: 'thought', kind: 'thinking', toolName: '', summary: '', error: false, running: false,
          sections: [{ id: 'body', kind: 'thinking', title: '', content: 'Check **carefully**' }] },
        { key: 'text', kind: 'assistant', toolName: '', summary: '', error: false, running: false,
          sections: [{ id: 'body', kind: 'assistant', title: '', content: '**Child answer** <script>bad()</script>' }] },
        { key: 'tool', kind: 'tool', toolName: 'bash', summary: 'bash test failed', error: true, running: false,
          sections: [{ id: 'input', kind: 'code', title: 'Input', content: '<img src=x onerror=bad()>' },
            { id: 'output', kind: 'text', title: 'Output', content: 'failure detail' }] }
      ] }, { id: 'raw', description: 'build', state: 'COMPLETED', output: '**raw log** <script>bad()</script>' }
    ] };
    (component as any).cdr.markForCheck(); fixture.detectChanges();
    const panel: HTMLElement = fixture.nativeElement.querySelector('[data-testid="harness-activity"]');
    const transcript = panel.querySelector('[data-testid="child-transcript"]')!;
    expect(transcript.querySelector('[data-kind="user"] strong')!.textContent).toBe('User prompt');
    expect(transcript.querySelector('[data-kind="user"] code')!.textContent).toBe('code');
    expect(transcript.querySelector('.thinking-block summary')!.textContent).toContain('Thinking');
    expect(transcript.querySelector('[data-kind="assistant"] strong')!.textContent).toBe('Child answer');
    expect(transcript.querySelector('.child-error')!.textContent).toContain('bash test failed');
    expect(transcript.textContent).toContain('<img src=x onerror=bad()>');
    expect(transcript.textContent).toContain('failure detail');
    expect(panel.querySelector('script, img')).toBeNull();
    expect(panel.textContent).toContain('**raw log** <script>bad()</script>');
    expect(panel.textContent).toContain('openai / child-model');
    expect(component.messages).toEqual([]); // child text is never injected into the parent transcript
  });

  function typeInput(value: string): HTMLTextAreaElement {
    const input = fixture.nativeElement.querySelector('[data-testid="chat-input"]') as HTMLTextAreaElement;
    input.value = value;
    input.dispatchEvent(new Event('input', { bubbles: true }));
    fixture.detectChanges();
    return input;
  }

  function key(input: HTMLTextAreaElement, name: string, options: KeyboardEventInit = {}): KeyboardEvent {
    const event = new KeyboardEvent('keydown', { key: name, bubbles: true, cancelable: true, ...options });
    input.dispatchEvent(event);
    fixture.detectChanges();
    return event;
  }

  const slashMenu = (f: ComponentFixture<UnifiedChatComponent>) =>
    f.nativeElement.querySelector('[data-testid="slash-command-menu"]') as HTMLElement | null;

  it('opens common command suggestions on bare slash and filters case-insensitively', () => {
    fixture.detectChanges();
    const input = typeInput('/');
    expect(slashMenu(fixture)).not.toBeNull();
    expect(slashMenu(fixture)!.querySelectorAll('[role="option"]').length)
      .toBe(component.liveSlashCommands.length + component.slashCommands.length + component.reportSlashCommands.length);
    expect(input.getAttribute('aria-expanded')).toBe('true');
    expect(component.slashCommands.map(item => item.command))
      .toEqual(['/help', '/usage', '/cost', '/model', '/role', '/fast', '/ultracode', '/skills']);
    typeInput('/Mo');
    const options = slashMenu(fixture)!.querySelectorAll('[role="option"]');
    expect(options.length).toBe(1);
    expect(options[0].textContent).toContain('/model');
    expect(input.getAttribute('aria-activedescendant')).toBe(options[0].id);
  });

  it('wraps arrow navigation, resets selection on filtering and completes with Enter without sending', () => {
    fixture.detectChanges();
    const send = spyOn(component, 'sendMessage');
    const input = typeInput('/');
    expect(key(input, 'ArrowUp').defaultPrevented).toBeTrue();
    expect(component.slashSelectedIndex).toBe(component.liveSlashCommands.length + component.slashCommands.length
      + component.reportSlashCommands.length - 1);
    key(input, 'ArrowDown');
    expect(component.slashSelectedIndex).toBe(0);
    key(input, 'ArrowDown');
    expect(component.slashSelectedIndex).toBe(1);
    typeInput('/mo');
    expect(component.slashSelectedIndex).toBe(0);
    expect(key(input, 'Enter').defaultPrevented).toBeTrue();
    expect(component.userInput).toBe('/model ');
    expect(slashMenu(fixture)).toBeNull();
    expect(send).not.toHaveBeenCalled();
    key(input, 'Enter');
    expect(send).toHaveBeenCalledTimes(1);
  });

  it('offers task, progress and subagent reports in autocomplete but not as welcome chips', () => {
    fixture.detectChanges();
    typeInput('/todos-');
    expect(component.slashSuggestions.map(item => item.command))
      .toEqual(['/todos-ongoing', '/todos-completed', '/todos-canceled']);
    typeInput('/subagent');
    expect(component.slashSuggestions.map(item => item.command))
      .toEqual(['/subagents', '/subagent-config', '/subagent-breakdown']);
    const chips = component.slashCommands.map(item => item.command);
    for (const report of component.reportSlashCommands) expect(chips).not.toContain(report.command);
  });

  it('builds the menu from the harness command catalog when the capabilities carry one', () => {
    (TestBed.inject(AgentService) as any).harnessCommands = [
      { command: '/todos', description: 'Show todo list; edits', live: false },
      { command: '/processes', description: 'Show processes & subagents', live: true },
      { command: '/dashboard-tokens', description: 'Token report', live: false }];
    fixture.detectChanges();
    typeInput('/');
    expect(component.slashSuggestions.map(item => item.command)).toEqual(['/processes', '/todos', '/dashboard-tokens']);
    typeInput('/da');
    expect(component.slashSuggestions.map(item => item.command)).toEqual(['/dashboard-tokens']);
    expect(component.slashSuggestions[0].description).toBe('Token report');
  });

  it('lists and filters harness subcommands after a command space, Tab, or subcommands pill click', () => {
    (TestBed.inject(AgentService) as any).harnessCommands = [
      {
        command: '/sources',
        description: 'Inspect or configure external conversation/memory sources',
        live: false,
        subcommands: [
          { name: 'list', description: 'Show discovered external sources' },
          { name: 'add', description: 'Register an external source path' },
          { name: 'sync', description: 'Run a source sync pass' }
        ]
      },
      { command: '/help', description: 'Show help message', live: false }
    ];
    fixture.detectChanges();
    const input = typeInput('/sou');
    expect(component.slashSuggestions.length).toBe(1);
    const subBtn = slashMenu(fixture)!.querySelector('[data-testid="slash-subcommands-btn"]') as HTMLButtonElement | null;
    expect(subBtn).not.toBeNull();

    // Tab on a command with subcommands drills straight into its subcommands.
    expect(key(input, 'Tab').defaultPrevented).toBeTrue();
    expect(component.userInput).toBe('/sources ');
    expect(component.slashSubcommandParent).toBe('/sources');
    expect(component.slashSuggestions.map(item => item.command))
      .toEqual(['/sources list', '/sources add', '/sources sync']);

    // Typing a subcommand prefix filters the subcommands live.
    typeInput('/sources a');
    expect(component.slashSuggestions.map(item => item.command)).toEqual(['/sources add']);

    // Selecting a subcommand inserts the full command + subcommand and closes the menu.
    expect(key(input, 'Enter').defaultPrevented).toBeTrue();
    expect(component.userInput).toBe('/sources add ');
    expect(slashMenu(fixture)).toBeNull();
  });

  it('announces each progress report the agent posts mid-run once, and View fills the input', () => {
    fixture.detectChanges();
    const view = new Subject<void>();
    const open = spyOn(TestBed.inject(MatSnackBar), 'open').and.returnValue({ onAction: () => view } as any);
    const posted = { tool: 'progress', toolName: 'progress', callId: 'p1', status: 'completed' as const, ok: true,
      input: JSON.stringify({ title: 'Parser done', summary: 'All green' }) };
    (component as any).announceProgressReports([posted]);
    // The card stream re-sends completed calls; reads are not reports.
    (component as any).announceProgressReports([posted, { ...posted, callId: 'r1', input: '{"action":"read"}' }]);
    expect(open).toHaveBeenCalledTimes(1);
    expect(open.calls.mostRecent().args[0]).toBe('Progress report posted: Parser done');
    view.next();
    expect(component.userInput).toBe('/progress-reports ');
  });

  it('completes with Tab or pointer selection without executing a command', () => {
    fixture.detectChanges();
    const send = spyOn(component, 'sendMessage');
    const input = typeInput('/ski');
    expect(key(input, 'Tab').defaultPrevented).toBeTrue();
    expect(component.userInput).toBe('/skills ');
    typeInput('/mo');
    const option = slashMenu(fixture)!.querySelector('button')!;
    const down = new MouseEvent('mousedown', { bubbles: true, cancelable: true });
    option.dispatchEvent(down);
    expect(down.defaultPrevented).toBeTrue(); // keep textarea focus; blur must not eat the click
    option.click();
    fixture.detectChanges();
    expect(component.userInput).toBe('/model ');
    expect(slashMenu(fixture)).toBeNull();
    expect(send).not.toHaveBeenCalled();
  });

  it('dismisses on Escape before stopping a live run, and on blur', () => {
    fixture.detectChanges();
    component.isStreaming = true;
    TestBed.inject(LocalAgentChatService).liveControlsReady = true;
    const cancel = spyOn(component, 'cancelStreaming');
    const input = typeInput('/');
    expect(key(input, 'Escape').defaultPrevented).toBeTrue();
    expect(slashMenu(fixture)).toBeNull();
    expect(component.userInput).toBe('/');
    expect(cancel).not.toHaveBeenCalled();
    key(input, 'Escape');
    expect(cancel).toHaveBeenCalledTimes(1);
    typeInput('/');
    input.dispatchEvent(new FocusEvent('blur'));
    fixture.detectChanges();
    expect(slashMenu(fixture)).toBeNull();
  });

  it('offers the process commands while a run with live controls streams and between runs', () => {
    fixture.detectChanges();
    component.isStreaming = true;
    TestBed.inject(LocalAgentChatService).liveControlsReady = true;
    const offered = () =>
      Array.from(slashMenu(fixture)!.querySelectorAll('[role="option"] strong'), option => option.textContent);
    const all = [...component.liveSlashCommands, ...component.slashCommands, ...component.reportSlashCommands]
      .map(item => item.command);
    expect(new Set(all).size).toBe(all.length);
    const pro = ['/processes', '/process-output', '/process-status', '/process-kill', '/process-monitors',
      '/progress-reports', '/progress-reports-subagents', '/process-enforcer', '/process-logs'];
    typeInput('/');
    expect(offered()).toEqual(all);
    typeInput('/pro');
    expect(offered()).toEqual(pro);
    // Between runs the CLI answers them from the session's recorded and shared processes.
    component.isStreaming = false;
    TestBed.inject(LocalAgentChatService).liveControlsReady = false;
    typeInput('/');
    expect(offered()).toEqual(all);
    typeInput('/pro');
    expect(offered()).toEqual(pro);
    typeInput('/jobs-');
    expect(offered()).toEqual(['/jobs-remove', '/jobs-clear']);
  });

  it('leaves arguments, paths, multiline text, and unknown skills alone', () => {
    fixture.detectChanges();
    const send = spyOn(component, 'sendMessage');
    for (const value of ['', 'ordinary text', 'a /mo', '/model value', '/tmp/file', '/mo\ntext', '/custom-skill']) {
      typeInput(value);
      expect(slashMenu(fixture)).withContext(value).toBeNull();
      expect(component.userInput).toBe(value);
    }
    const input = typeInput('/custom-skill');
    key(input, 'Enter');
    expect(send).toHaveBeenCalledTimes(1);
    expect(component.userInput).toBe('/custom-skill');
  });

  it('preserves modified Enter, IME and repeat keys and hides suggestions when the composer is disabled', () => {
    fixture.detectChanges();
    const send = spyOn(component, 'sendMessage');
    const input = typeInput('/');
    for (const options of [{ shiftKey: true }, { ctrlKey: true }, { metaKey: true },
      { altKey: true }, { isComposing: true }, { repeat: true }]) {
      expect(key(input, 'Enter', options).defaultPrevented).toBeFalse();
    }
    expect(send).not.toHaveBeenCalled();
    expect(component.userInput).toBe('/');
    component.isLoading = true;
    typeInput('/');
    expect(slashMenu(fixture)).toBeNull();
    component.isLoading = false;
    component.isStreaming = true;
    typeInput('/');
    expect(slashMenu(fixture)).toBeNull();
    component.isStreaming = false;
    component.selectedAgent = null;
    typeInput('/');
    expect(slashMenu(fixture)).toBeNull();
  });

  it('opens the Session Configuration modal; the dialog loads quietly over HTTP, not by sending messages', async () => {
    fixture.detectChanges();
    const open = spyOn(component, 'openCommandConfig').and.callThrough();
    const dialogSpy = TestBed.inject(MatDialog) as jasmine.SpyObj<MatDialog>;
    dialogSpy.open.and.returnValue({ close: () => undefined } as any);
    const button = fixture.nativeElement.querySelector('[data-testid="command-config-open"]') as HTMLButtonElement;
    expect(button).not.toBeNull();
    button.click();
    expect(open).toHaveBeenCalled();
    expect(dialogSpy.open).toHaveBeenCalled();
    // No dispatch happens on open — the dialog fetches its snapshot in the
    // background; sending only occurs for an explicit user action.
    const send = spyOn(component, 'sendMessage');
    const data = dialogSpy.open.calls.mostRecent().args[1]?.data as CommandConfigDialogData;
    data.dispatch('/model m1');
    expect(component.userInput).toBe('/model m1');
    expect(send).toHaveBeenCalled();
  });

  it('dialog shows only a loading state until the quiet snapshot resolves, then populates every section', async () => {
    const bus = new Subject<CommandOutcome>();
    const snapshot: any = {
      menu: 'config', model: { menu: 'model', models: [{ id: 'm1', current: true }] },
      role: { menu: 'role', roles: [{ name: 'architect' }] },
      fast: { menu: 'fast', fastMode: false, supported: true },
      ultracode: { menu: 'ultracode', ultracode: true, supported: true, note: 'Claude Code route only' },
      reminders: { menu: 'reminders', scope: 'session', reminders: [{ text: 'r1' }] },
      queue: { menu: 'queue', queued: [] }
    };
    const data: CommandConfigDialogData = {
      modelMenu: null, roleMenu: null, fastMenu: null, ultracodeMenu: null,
      reminders: null, remindersGlobal: null, loops: null, loopsGlobal: null,
      queue: null,
      continueMenu: null,
      judgeMenu: null,
      sessionId: 'browser-session-1',
      busy: () => false,
      liveSession: () => false,
      dispatch: () => undefined,
      selectRole: () => undefined,
      toggleFastMode: () => undefined,
      toggleUltracode: () => undefined,
      clearConversation: () => undefined
    };
    // The dialog owns the quiet snapshot fetch; stub the service methods it
    // uses (these tests build the dialog directly against a stub service).
    const snapshot$ = new Subject<any>();
    let requestedSessionId: string | undefined;
    let routeSessionId: string | undefined;
    const svc = {
      getCommandOutcomes: () => bus.asObservable(),
      getSessionConfig: (sessionId?: string) => {
        requestedSessionId = sessionId;
        return snapshot$.asObservable();
      },
      // The route wizard asks the CLI for this same chat's setup catalog.
      setupSession: (sessionId: string) => {
        routeSessionId = sessionId;
        return new Subject<any>().asObservable();
      }
    } as unknown as LocalAgentChatService;
    const dialog = new CommandConfigDialogComponent(
      { close: () => undefined } as any, data, svc);
    dialog.ngOnInit();
    expect(requestedSessionId).toBe('browser-session-1');
    expect(routeSessionId).toBe('browser-session-1');
    expect(dialog.loading).toBeTrue();
    expect(dialog.modelMenu).toBeNull();
    snapshot$.next(snapshot);
    snapshot$.complete();
    expect(dialog.loading).toBeFalse();
    expect(dialog.loadError).toBeNull();
    expect(dialog.modelMenu?.models?.[0].id).toBe('m1');
    expect(dialog.roleMenu?.roles?.[0].name).toBe('architect');
    expect(dialog.fastMenu?.supported).toBeTrue();
    expect(dialog.ultracodeMenu?.ultracode).toBeTrue();
    expect(dialog.reminders?.reminders?.[0].text).toBe('r1');
    expect(dialog.queue?.queued?.length).toBe(0);
    dialog.ngOnDestroy();
  });

  it('a failed quiet snapshot surfaces an error state instead of dispatching commands', async () => {
    const bus = new Subject<CommandOutcome>();
    const data: CommandConfigDialogData = {
      modelMenu: null, roleMenu: null, fastMenu: null, ultracodeMenu: null,
      reminders: null, remindersGlobal: null, loops: null, loopsGlobal: null,
      queue: null,
      continueMenu: null,
      judgeMenu: null,
      busy: () => false,
      liveSession: () => false,
      dispatch: () => undefined,
      selectRole: () => undefined,
      toggleFastMode: () => undefined,
      toggleUltracode: () => undefined,
      clearConversation: () => undefined
    };
    const svc = {
      getCommandOutcomes: () => bus.asObservable(),
      getSessionConfig: () => {
        const failed = new Subject<any>();
        failed.error({ message: 'harness unavailable' });
        return failed.asObservable();
      }
    } as unknown as LocalAgentChatService;
    const dialog = new CommandConfigDialogComponent(
      { close: () => undefined } as any, data, svc);
    dialog.ngOnInit();
    await Promise.resolve();
    expect(dialog.loading).toBeFalse();
    expect(dialog.loadError).toBe('harness unavailable');
    expect(dialog.modelMenu).toBeNull();
    dialog.ngOnDestroy();
  });

  it('command outcomes update the modal data in place via the outcome bus, not only the transcript', async () => {
    const bus = new Subject<CommandOutcome>();
    const data: CommandConfigDialogData = {
      modelMenu: null, roleMenu: null, fastMenu: null, ultracodeMenu: null,
      reminders: null, remindersGlobal: null, loops: null, loopsGlobal: null,
      queue: null,
      continueMenu: null,
      judgeMenu: null,
      busy: () => false,
      liveSession: () => false,
      dispatch: () => undefined,
      selectRole: () => undefined,
      toggleFastMode: () => undefined,
      toggleUltracode: () => undefined,
      clearConversation: () => undefined
    };
    const svc = {
      getCommandOutcomes: () => bus.asObservable(),
      getSessionConfig: () => of({ menu: 'config' } as any)
    } as unknown as LocalAgentChatService;
    const dialog = new CommandConfigDialogComponent(
      { close: () => undefined } as any, data, svc);
    dialog.ngOnInit();
    await Promise.resolve();
    expect(dialog.modelMenu).toBeNull();

    bus.next({
      command: '/model', status: 'INTERACTION_REQUIRED', text: 'models', ok: true, exit: 0,
      data: { menu: 'model', provider: 'custom', models: [{ id: 'm1', current: true }] }
    });
    expect(dialog.modelMenu?.models?.length).toBe(1);
    expect(dialog.modelMenu?.models?.[0].current).toBeTrue();
    dialog.ngOnDestroy();
  });

  it('senders route through the same select methods as the modal', () => {
    fixture.detectChanges();
    const send = spyOn(component, 'sendMessage').and.callFake(() => {
      if (send.calls.count() === 1) expect(component.userInput).toBe('/model m-small');
    });
    component.selectModel('m-small');
    expect(component.userInput).toBe('');
    component.selectRole('architect');
    expect(component.userInput).toBe('/role architect');
    component.toggleFastMode(true);
    expect(component.userInput).toBe('/fast on');
    component.toggleUltracode(false);
    expect(component.userInput).toBe('/ultracode off');
    expect(send).toHaveBeenCalledTimes(4);
  });

  describe('/cost report', () => {
    // UsageCostCommand's plan-only row format: "  %-Ws %6s %9s %9s %9s %9s %10s %11s".
    const line = (label: string, values: string[]) => '  ' + label.padEnd(24) + ' ' + values[0].padStart(6)
      + values.slice(1, 5).map(value => ' ' + value.padStart(9)).join('') + ' ' + values[5].padStart(10) + ' ' + values[6].padStart(11);
    const figures = ['39837', '494.5K', '15.9M', '5570.9M', '93.9M', '5681.1M', '62.06%'];
    const header = line('MODEL', ['REQ', 'INPUT', 'OUTPUT', 'CACHE R', 'CACHE W', 'TOTAL', 'QUOTA']);
    const row = line('claude-opus-5-5', figures);
    const total = line('TOTAL', figures);
    const text = ['claude 67505738  (subscription)', '  7-day       73% used · resets 2026-11-27 14:00', '',
      'Model usage · /work · 2026-11-17 13:56 → 2026-11-24 13:56 (UTC)', 'Requests   39,837  (39,837 on a plan)', '',
      'By model', header, row, total].join('\n');
    const outcome: CommandOutcome = { command: '/cost', status: 'COMPLETED', text, ok: true, exit: 0 };
    // The view is OnPush: state set directly (not through a DOM event) needs an explicit check.
    const render = () => {
      fixture.componentRef.injector.get(ChangeDetectorRef).markForCheck();
      fixture.detectChanges();
    };

    it('renders a /cost outcome as a neutral report card with a real table instead of raw system text', () => {
      fixture.detectChanges();
      component.messages = [
        { id: 'u1', role: 'user', content: '/cost 7d models', timestamp: new Date(), commandOnly: true, commandOutcome: outcome },
        { id: 's1', role: 'system', kind: 'notice', content: text, timestamp: new Date(), commandOnly: true, commandOutcome: outcome },
        { id: 's2', role: 'system', kind: 'notice', content: 'Vendor usage', timestamp: new Date(), commandOnly: true,
          commandOutcome: { command: '/usage', status: 'COMPLETED', text: 'Vendor usage', ok: true, exit: 0 } }
      ] as any[];
      render();
      const bubbles = Array.from(fixture.nativeElement.querySelectorAll('[data-testid="message-bubble"]') as NodeListOf<HTMLElement>);
      const cost = bubbles.find(bubble => bubble.querySelector('app-cost-report'))!;
      expect(cost.classList).toContain('cost-report-message');
      expect(cost.querySelector('pre')).toBeNull();
      const cells = Array.from(cost.querySelectorAll('[data-testid="cost-table"] tbody tr:first-child td')).map(td => td.textContent?.trim());
      expect(cells).toEqual(['claude-opus-5-5', '39837', '494.5K', '15.9M', '5570.9M', '93.9M', '5681.1M', '62.06%']);
      expect(cost.querySelector('[role="meter"]')?.getAttribute('aria-valuenow')).toBe('73');
      // Other command outcomes and the user's own command line keep their existing rendering.
      const usage = bubbles.find(bubble => bubble.textContent?.includes('Vendor usage'))!;
      expect(usage.classList).not.toContain('cost-report-message');
      expect(usage.querySelector('pre')?.textContent).toBe('Vendor usage');
      expect(fixture.nativeElement.querySelectorAll('app-cost-report').length).toBe(1);
    });

    it('renders /cost answered during a live run as the same report', () => {
      fixture.detectChanges();
      component.liveCommandOutput = { command: '/cost session', text, ok: true };
      render();
      const panel: HTMLElement = fixture.nativeElement.querySelector('[data-testid="live-command-output"]');
      expect(panel.querySelector('app-cost-report [data-testid="cost-table"]')).not.toBeNull();
      component.liveCommandOutput = { command: '/processes', text: 'bash-1  RUNNING', ok: true };
      render();
      expect(panel.querySelector('app-cost-report')).toBeNull();
      expect(fixture.nativeElement.querySelector('[data-testid="live-command-output"] pre')?.textContent).toBe('bash-1  RUNNING');
    });

    it('offers /cost in the slash menu with the CLI description', () => {
      fixture.detectChanges();
      component.userInput = '/co';
      component.slashMenuOpen = true;
      expect(component.slashSuggestions.map(item => item.command)).toContain('/cost');
    });

    it('renders /dashboard outcomes as DashboardReportComponent in chat bubbles and live output', () => {
      fixture.detectChanges();
      const dashText = [
        'Judge: 5 checks across 2 sessions; 0 flagged',
        'Tools: 18 calls across 2 sessions; 0 errors',
        'Tests: 2 modules; 100% passing'
      ].join('\n');
      const dashOutcome: CommandOutcome = {
        command: '/dashboard summary',
        status: 'COMPLETED',
        text: dashText,
        ok: true,
        exit: 0,
        data: { menu: 'dashboard', topic: 'summary' }
      };
      component.messages = [
        { id: 'd1', role: 'system', kind: 'notice', content: dashText, timestamp: new Date(), commandOnly: true, commandOutcome: dashOutcome }
      ] as any[];
      render();
      const bubble: HTMLElement = fixture.nativeElement.querySelector('[data-testid="message-bubble"]');
      expect(bubble.classList).toContain('cost-report-message');
      expect(bubble.querySelector('app-dashboard-report [data-testid="dash-summary-grid"]')).not.toBeNull();

      component.liveCommandOutput = { command: '/dashboard-summary', text: dashText, ok: true };
      render();
      const panel: HTMLElement = fixture.nativeElement.querySelector('[data-testid="live-command-output"]');
      expect(panel.querySelector('app-dashboard-report [data-testid="dash-summary-grid"]')).not.toBeNull();
    });

    it('runs /cost session and /cost quota session from showSessionCostQuota without disturbing composer draft', () => {
      fixture.detectChanges();
      const sent: string[] = [];
      spyOn(component, 'sendMessage').and.callFake(() => {
        sent.push(component.userInput);
        return Promise.resolve();
      });
      component.selectedAgent = { id: 'coder', name: 'Coder' } as any;
      component.userInput = 'Draft in progress';
      const attachments = [{ name: 'a.txt' }] as any[];
      component.pendingAttachments = attachments;

      component.showSessionCostQuota(false);
      component.showSessionCostQuota(true);

      expect(sent).toEqual(['/cost session', '/cost quota session']);
      expect(component.userInput).toBe('Draft in progress');
      expect(component.pendingAttachments).toBe(attachments);
    });

    it('renders week-over-week usage regression alarms banner, runs /cost alarms, and persists dismissal', () => {
      localStorage.removeItem('kompile.chat.usage-alarms.dismissed');
      fixture.detectChanges();
      const sent: string[] = [];
      spyOn(component, 'sendMessage').and.callFake(() => {
        sent.push(component.userInput);
        return Promise.resolve();
      });
      component.selectedAgent = { id: 'coder', name: 'Coder' } as any;
      component.usageAlarms = [{
        id: 'QUOTA_BURN_REGRESSION|claude:aa|claude-opus-5-5|5-hour window|2026-W50',
        severity: 'CRITICAL',
        kind: 'QUOTA_BURN_REGRESSION',
        provider: 'claude',
        baselineValue: 1.0,
        currentValue: 1.8,
        ratio: 1.8,
        unit: '%/$',
        summary: 'claude 5-hour window: quota drain +80% WoW on claude-opus-5-5'
      }];
      render();

      const banner: HTMLElement | null = fixture.nativeElement.querySelector('[data-testid="usage-regression-banner"]');
      expect(banner).not.toBeNull();
      expect(banner!.classList).toContain('critical');
      expect(banner!.textContent).toContain('quota drain +80% WoW');

      (banner!.querySelector('[data-testid="usage-alarm-all-btn"]') as HTMLButtonElement).click();
      expect(sent).toEqual(['/cost alarms']);

      (banner!.querySelector('[data-testid="usage-alarm-dismiss-all"]') as HTMLButtonElement).click();
      render();
      expect(fixture.nativeElement.querySelector('[data-testid="usage-regression-banner"]')).toBeNull();
      localStorage.removeItem('kompile.chat.usage-alarms.dismissed');
    });
  });
});

import { TestBed } from '@angular/core/testing';
import { HttpClientTestingModule, HttpTestingController } from '@angular/common/http/testing';
import { HttpClient } from '@angular/common/http';
import { Subject } from 'rxjs';
import { UnifiedChatComponent } from './unified-chat.component';
import { LocalAgentChatService } from '@shared/services/local-agent-chat.service';
import { ChatStorageService } from '@shared/services/chat-storage.service';
import { AgentProvider } from '@shared/models/api-models';

describe('Browser conversation lifecycle', () => {
  let component: UnifiedChatComponent;
  let service: LocalAgentChatService;
  let http: HttpTestingController;
  const workspaceId = 'web-test-workspace-identity';
  const workspaceKey = 'unified_chat_workspace:' + workspaceId;
  let history: jasmine.SpyObj<any>;
  let confirmation: Subject<boolean>;
  let saved: string | null;
  let savedActive: string | null;
  const transcript = (id: string) => ({ id, name: id, messages: [], synced: true,
    createdAt: new Date().toISOString(), updatedAt: new Date().toISOString() });
  beforeEach(() => {
    saved = localStorage.getItem('unified_chat_sessions');
    savedActive = localStorage.getItem('unified_chat_sessions:active');
    TestBed.configureTestingModule({ imports: [HttpClientTestingModule], providers: [LocalAgentChatService,
      { provide: ChatStorageService, useValue: jasmine.createSpyObj('storage', ['updateSession', 'updateTab']) }] });
    service = TestBed.inject(LocalAgentChatService);
    http = TestBed.inject(HttpTestingController);
    history = jasmine.createSpyObj('history', ['getSessionMessages']);
    confirmation = new Subject<boolean>();
    const unused = null as any;
    component = new UnifiedChatComponent(unused, service, unused, unused, history, unused, unused, unused,
      unused, unused, unused, TestBed.inject(HttpClient), jasmine.createSpyObj('cdr', ['detach', 'reattach', 'detectChanges', 'markForCheck']),
      unused, unused, { open: () => ({ afterClosed: () => confirmation }) } as any,
      jasmine.createSpyObj('snack', ['open']), unused, unused);
    spyOn<any>(component, 'updateMonitorSubscription');
    spyOn<any>(component, 'refreshContextBudget');
    // Run discovery has its own transport/lifecycle coverage in unified-chat-resume.spec.ts.
    spyOn(component, 'resumeSavedRun');
    component.selectedAgent = { name: 'coder', displayName: 'Coder' } as AgentProvider;
    component.agents = [component.selectedAgent];
    component.newChat();
  });
  afterEach(() => {
    UnifiedChatComponent.clearTranscriptCache();
    service.detachStreaming();
    for (const store of [localStorage, sessionStorage]) store.removeItem('kompile-live-run:' + workspaceId);
    (component as any).cleanupStreaming();
    (component as any).unsubscribeStreamingSubs();
    (component as any).stopTranscriptPoll();
    http.verify();
    localStorage.removeItem(workspaceKey);
    localStorage.removeItem(workspaceKey + ':active');
    localStorage.removeItem('unified_chat_draft:' + workspaceId);
    if (saved === null) localStorage.removeItem('unified_chat_sessions');
    else localStorage.setItem('unified_chat_sessions', saved);
    if (savedActive === null) localStorage.removeItem('unified_chat_sessions:active');
    else localStorage.setItem('unified_chat_sessions:active', savedActive);
  });
  const openWorkspace = () => {
    component.workspaceChat = { id: workspaceId, name: 'CLI chat' };
    component.workingDirectory = '/test/project with spaces';
    (component as any).loadSessions();
    return http.expectOne(request => request.url.endsWith('/agents/chat/workspace/transcript'));
  };
  it('reopens a workspace without a checkpoint, leaves, and returns to ongoing activity without resubmitting', async () => {
    (component.resumeSavedRun as jasmine.Spy).and.callThrough();
    let first!: ReadableStreamDefaultController<Uint8Array>;
    let returned!: ReadableStreamDefaultController<Uint8Array>;
    const fetchSpy = spyOn(window, 'fetch').and.returnValues(
      Promise.resolve(new Response(JSON.stringify({ runId: 'harness-workspace-away', agentName: 'coder', message: 'build it', messageStartIndex: 2 }))),
      Promise.resolve(new Response(new ReadableStream<Uint8Array>({ start(value) { first = value; } }))),
      Promise.resolve(new Response(new ReadableStream<Uint8Array>({ start(value) { returned = value; } }))));
    const event = (name: string, data: unknown, id?: number) =>
      `${id ? 'id: ' + id + '\n' : ''}event: ${name}\ndata: ${JSON.stringify(data)}\n\n`;
    openWorkspace().flush({ sessionId: workspaceId, turns: [
      { role: 'user', content: 'earlier' }, { role: 'assistant', content: 'old reply' }, { role: 'user', content: 'build it' }
    ] });
    await new Promise(resolve => setTimeout(resolve, 0));
    first.enqueue(new TextEncoder().encode(event('queued', { processId: 'harness-workspace-away', reconnectable: true }, 1)
      + event('turn_started', { turnId: 1, source: 'initial', text: '' }, 2)
      + event('activity', { backgroundable: false, turnActive: false, controlsOpen: true,
        processes: [{ id: 'build', state: 'RUNNING', kind: 'command' }], tasks: [] }, 3)));
    await new Promise(resolve => setTimeout(resolve, 0));
    expect(component.activityIndicator.label).toBe('Running 1 process');
    component.detachRunView(); // Detachment actively closes the browser reader.
    await new Promise(resolve => setTimeout(resolve, 0));
    component.resumeSavedRun();
    returned.enqueue(new TextEncoder().encode(event('activity', { backgroundable: false, turnActive: false, controlsOpen: true,
      processes: [{ id: 'build', state: 'RUNNING', kind: 'command' }], tasks: [] })));
    await new Promise(resolve => setTimeout(resolve, 0));
    expect(component.isStreaming).toBeTrue();
    expect(component.activityIndicator.label).toBe('Running 1 process');
    expect(component.messages.map(message => message.content)).toEqual(['earlier', 'old reply', 'build it', '']);
    expect(String(fetchSpy.calls.mostRecent().args[0])).toContain('/events/harness-workspace-away?after=3');
    expect(fetchSpy).toHaveBeenCalledTimes(3);
    expect(fetchSpy.calls.allArgs().every(args => !args[1]?.method)).toBeTrue();
    component.detachRunView();
    await new Promise(resolve => setTimeout(resolve, 0));
    localStorage.removeItem('kompile-live-run:' + workspaceId);
  });

  it('derives the active title indicator from live state and clears it after transport cleanup', () => {
    component.isStreaming = true;
    component.messages = [{ id: 'live-answer', role: 'assistant', content: 'Answer', timestamp: new Date(), isStreaming: true }];
    expect(component.activityIndicator.label).toBe('Responding');
    component.isCompacting = true;
    expect(component.activityIndicator.label).toBe('Compacting');
    component.isCompacting = false;
    service.harnessActivity = { backgroundable: false, turnActive: false,
      processes: [{ id: 'p', description: 'Build', state: 'RUNNING', kind: 'command' }], tasks: [] };
    expect(component.activityIndicator.label).toBe('Running 1 process');
    (service as any).closeHarnessControls();
    component.isStreaming = false;
    expect(component.activityIndicator.active).toBeFalse();
  });

  it('creates UUID conversation identities while retaining existing local IDs', () => {
    expect(component.currentSession!.id).toMatch(/^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/);
    const legacy = { ...transcript('legacy-browser-id'), synced: false };
    component.loadSession(legacy);
    expect(component.currentSession!.id).toBe('legacy-browser-id');
  });
  it('hydrates writable canonical CLI turns instead of stale cache or a local active ID', () => {
    localStorage.setItem(workspaceKey, JSON.stringify([
      { ...transcript('wrong-active'), synced: false },
      { ...transcript(workspaceId), name: 'Browser label', agentName: 'coder', conversationId: 'rag-id',
        messages: [{ role: 'user', content: 'stale browser turn' }] }
    ]));
    localStorage.setItem(workspaceKey + ':active', 'wrong-active');
    const request = openWorkspace();
    expect(request.request.params.get('sessionId')).toBe(workspaceId);
    expect(request.request.params.get('workingDirectory')).toBe('/test/project with spaces');
    expect(component.lifecycleBusy).toBeTrue();
    const send = spyOn(service, 'sendMessage').and.resolveTo();
    component.userInput = 'waiting';
    component.sendMessage();
    expect(send).not.toHaveBeenCalled();
    expect(component.messages).toEqual([]);
    request.flush({ sessionId: workspaceId, turns: [
      { role: 'USER', content: 'CLI question' }, { role: 'assistant', content: 'CLI answer' }
    ] });
    expect(component.currentSession!.id).toBe(workspaceId);
    expect(component.sessions.some(session => session.id === 'wrong-active')).toBeTrue();
    expect(component.currentSession!.name).toBe('Browser label');
    expect(component.currentSession!.agentName).toBe('coder');
    expect(component.currentConversationId).toBe('rag-id');
    expect(component.transcriptReadOnly).toBeFalse();
    expect(component.lifecycleBusy).toBeFalse();
    expect(component.messages.map(message => message.content)).toEqual(['CLI question', 'CLI answer']);
    expect(component.messages.map(message => message.role)).toEqual(['user', 'assistant']);
    component.sendMessage();
    expect(send.calls.mostRecent().args[3]).toEqual(jasmine.objectContaining({
      sessionId: workspaceId, workingDirectory: '/test/project with spaces', includeHistory: false
    }));
    expect(history.getSessionMessages).not.toHaveBeenCalled();
  });
  it('keeps unsent workspace text across a reload and forgets it once sent', () => {
    openWorkspace().flush({ sessionId: workspaceId, turns: [] });
    component.onUserInputChange('half written');
    expect(localStorage.getItem('unified_chat_draft:' + workspaceId)).toBe('half written');
    (component as any).composerText = '';
    openWorkspace().flush({ sessionId: workspaceId, turns: [] });
    expect(component.userInput).toBe('half written');
    spyOn(service, 'sendMessage').and.resolveTo();
    component.sendMessage();
    expect(component.userInput).toBe('');
    expect(localStorage.getItem('unified_chat_draft:' + workspaceId)).toBeNull();
  });
  it('always refreshes persisted turns on open and accepts an empty new transcript', () => {
    openWorkspace().flush({ sessionId: workspaceId, turns: [{ role: 'user', content: 'before' }] });
    const draft = { name: 'draft.txt', textContent: 'draft' } as any;
    component.pendingAttachments = [draft];
    component.refreshWorkspaceTranscript();
    expect(component.pendingAttachments).toEqual([draft]);
    http.expectOne(request => request.url.endsWith('/workspace/transcript')).flush({
      sessionId: workspaceId, turns: [{ role: 'assistant', content: 'external CLI update' }]
    });
    expect(component.messages.map(message => message.content)).toEqual(['external CLI update']);
    component.refreshWorkspaceTranscript();
    http.expectOne(request => request.url.endsWith('/workspace/transcript')).flush({ sessionId: workspaceId, turns: [] });
    expect(component.messages).toEqual([]);
    expect(component.currentSession!.id).toBe(workspaceId);
    expect(component.transcriptReadOnly).toBeFalse();
  });
  it('blocks sends after hydration failure rather than falling back to cached history, and retries', () => {
    openWorkspace().flush({ message: 'unavailable' }, { status: 503, statusText: 'Unavailable' });
    const send = spyOn(service, 'sendMessage').and.resolveTo();
    component.userInput = 'next';
    component.sendMessage();
    expect(send).not.toHaveBeenCalled();
    expect(component.messages).toEqual([]);
    component.refreshWorkspaceTranscript();
    http.expectOne(request => request.url.endsWith('/workspace/transcript')).flush({ sessionId: workspaceId, turns: [] });
    component.sendMessage();
    expect(send).toHaveBeenCalled();
  });
  it('does not replace an active harness transport when its workspace pane is reopened', () => {
    openWorkspace().flush({ sessionId: workspaceId, turns: [] });
    component.isStreaming = true;
    const session = component.currentSession;
    component.refreshWorkspaceTranscript();
    expect(component.currentSession).toBe(session);
    http.expectNone(request => request.url.endsWith('/workspace/transcript'));
  });
  it('rejects a different returned identity without enabling a write', () => {
    openWorkspace().flush({ sessionId: 'other-id', turns: [] });
    const send = spyOn(service, 'sendMessage');
    component.userInput = 'next';
    component.sendMessage();
    expect(send).not.toHaveBeenCalled();
    expect(component.currentSession!.id).toBe(workspaceId);
  });
  it('does not apply transcript hydration after pane destruction', () => {
    const pending = openWorkspace();
    (component as any).harnessViewDestroyed = true;
    (component as any).destroy$.next();
    expect(pending.cancelled).toBeTrue();
    expect(component.messages).toEqual([]);
  });
  it('sends workspace turns through the shared harness without a duplicate wire history', async () => {
    openWorkspace().flush({ sessionId: workspaceId, turns: [{ role: 'user', content: 'persisted' }] });
    const fetch = spyOn(window, 'fetch').and.resolveTo(new Response(new ReadableStream({ start(controller) {
      controller.enqueue(new TextEncoder().encode('event: complete\ndata: {"content":"done"}\n\n'));
      controller.close();
    } })));
    component.userInput = 'next';
    component.sendMessage();
    await new Promise(resolve => setTimeout(resolve, 0));
    const request = JSON.parse(String(fetch.calls.mostRecent().args[1]!.body));
    expect(request.sessionId).toBe(workspaceId);
    expect(request.workingDirectory).toBe('/test/project with spaces');
    expect(request.message).toBe('next');
    expect(request.includeHistory).toBeFalse();
    expect(request.chatHistory).toBeUndefined();
  });
  it('delegates workspace New and Start fresh to the manager without orphaning the canonical identity', () => {
    openWorkspace().flush({ sessionId: workspaceId, turns: [{ role: 'user', content: 'preserved' }] });
    const session = component.currentSession;
    const request = jasmine.createSpy('workspaceNewChat');
    component.workspaceNewChat.subscribe(request);
    component.newChat();
    component.clearConversation(); confirmation.next(true);
    expect(request).toHaveBeenCalledTimes(2);
    expect(component.currentSession).toBe(session);
    expect(component.messages[0].content).toBe('preserved');
    component.forkFromMessage(0);
    expect(component.currentSession).toBe(session);
    component.isStreaming = true;
    component.newChat();
    expect(request).toHaveBeenCalledTimes(2);
  });
  it('preserves the previous conversation when starting fresh', () => {
    const old = component.currentSession!;
    component.clearConversation();
    confirmation.next(true);
    expect(component.currentSession!.id).not.toBe(old.id);
    expect(component.sessions).toContain(old);
  });
  it('rejects a late confirmation after another selection', () => {
    component.clearConversation();
    component.newChat();
    const selected = component.currentSession;
    confirmation.next(true);
    expect(component.currentSession).toBe(selected);
  });
  it('rejects a delete confirmation after a turn starts and finishes', () => {
    const old = component.currentSession!;
    component.deleteSession(old);
    spyOn(service, 'sendMessage').and.resolveTo();
    component.userInput = 'new turn';
    component.sendMessage();
    component.isStreaming = false; // a completed turn still invalidates the old confirmation
    confirmation.next(true);
    expect(component.sessions).toContain(old);
  });
  it('ignores out-of-order transcript responses and responses after New', () => {
    const first = new Subject<any[]>();
    const second = new Subject<any[]>();
    history.getSessionMessages.and.returnValues(first, second);
    component.loadSyncedSession(transcript('first'));
    component.loadSyncedSession(transcript('second'));
    second.next([{ role: 'USER', content: 'second' }]);
    first.next([{ role: 'USER', content: 'first' }]);
    expect(component.currentSession!.id).toBe('second');
    component.newChat();
    second.next([{ role: 'USER', content: 'late' }]);
    expect(component.messages).toEqual([]);
  });
  it('ignores a pending transcript response after a turn has completed', () => {
    const pending = new Subject<any[]>();
    history.getSessionMessages.and.returnValue(pending);
    const old = component.currentSession;
    component.loadSyncedSession(transcript('remote'));
    spyOn(service, 'sendMessage').and.resolveTo();
    component.userInput = 'new turn';
    component.sendMessage();
    component.isStreaming = false;
    pending.next([{ role: 'USER', content: 'stale' }]);
    expect(component.currentSession).toBe(old);
  });
  it('does not launch a canceled send after asynchronous compaction', async () => {
    let finish!: () => void;
    spyOn<any>(component, 'needsCompactionBeforeSend').and.returnValue(true);
    spyOn(component, 'compactContext').and.returnValue(new Promise<void>(resolve => finish = resolve));
    const send = spyOn(service, 'sendMessage').and.resolveTo();
    component.userInput = 'turn';
    component.sendMessage();
    component.cancelStreaming();
    component.newChat();
    const selected = component.currentSession;
    finish();
    await Promise.resolve();
    expect(send).not.toHaveBeenCalled();
    expect(component.currentSession).toBe(selected);
    expect(component.messages).toEqual([]);
  });
  it('blocks lifecycle changes during streaming or compaction', () => {
    const old = component.currentSession;
    for (const busy of ['isStreaming', 'isCompacting']) {
      (component as any)[busy] = true;
      component.newChat();
      component.loadSyncedSession(transcript('remote'));
      component.loadSession({ ...transcript('local'), synced: false });
      component.deleteSession(old!);
      expect(component.currentSession).toBe(old);
      expect(history.getSessionMessages).not.toHaveBeenCalled();
      (component as any)[busy] = false;
    }
  });
  it('copies only text into a fresh identity and never sends from a read-only transcript', () => {
    component.currentSession = transcript('remote');
    component.messages = [{ id: 'db-msg', dbId: 42, role: 'user', content: 'context', timestamp: new Date() }];
    component.userInput = 'reply';
    const send = spyOn(service, 'sendMessage');
    component.sendMessage();
    expect(send).not.toHaveBeenCalled();
    component.continueAsNewConversation();
    expect(component.currentSession!.id).not.toBe('remote');
    expect(component.transcriptReadOnly).toBeFalse();
    expect(component.messages[0].content).toBe('context');
    expect(component.messages[0].dbId).toBeUndefined();
  });
  it('resumes browser identity with prior text in real service wire history exactly once', async () => {
    const old = component.currentSession!;
    old.messages = [
      { id: 'u', role: 'user', content: 'before', timestamp: new Date() },
      { id: 'a', role: 'assistant', content: 'answer', timestamp: new Date() },
      { id: 'cmd', role: 'assistant', content: 'command output', timestamp: new Date(), commandOnly: true }
    ];
    component.newChat();
    component.loadSession(old);
    const fetch = spyOn(window, 'fetch').and.resolveTo(new Response(new ReadableStream({ start(c) {
      c.enqueue(new TextEncoder().encode('event: complete\ndata: {"content":"done"}\n\n'));
      c.close();
    } })));
    component.userInput = 'next';
    component.sendMessage();
    await new Promise(resolve => setTimeout(resolve, 0));
    const request = JSON.parse(String(fetch.calls.mostRecent().args[1]!.body));
    expect(request.sessionId).toBe(old.id);
    expect(request.message).toBe('next');
    expect(request.chatHistory).toEqual([{ role: 'USER', content: 'before' }, { role: 'ASSISTANT', content: 'answer' }]);
  });

  it('loads workspace transcripts tail-first, pages older turns on demand, caches loaded pages, and omits message bodies from workspace localStorage', () => {
    const first = openWorkspace();
    expect(first.request.params.get('limit')).toBe('15');
    expect(first.request.params.get('before')).toBeNull();
    first.flush({
      sessionId: workspaceId,
      turns: [{ role: 'user', content: 'turn-8' }, { role: 'assistant', content: 'turn-9' }],
      totalTurns: 10,
      startIndex: 8,
      hasMore: true,
      fingerprint: 'fp-1'
    });
    expect(component.messages.map(m => m.content)).toEqual(['turn-8', 'turn-9']);
    expect(component.hasMoreAbove).toBeTrue();
    expect(component.remainingOlderTurns).toBe(8);
    expect(component.currentSession?.messageCount).toBe(10);
    // Workspace localStorage should keep session metadata without dumping multi-MB message arrays.
    const persisted = JSON.parse(localStorage.getItem(workspaceKey) || '[]');
    expect(persisted[0].id).toBe(workspaceId);
    expect(persisted[0].messages).toEqual([]);

    // Request older turns via loadOlderMessages() and prepend them cleanly.
    component.loadOlderMessages();
    const older = http.expectOne(request => request.url.endsWith('/agents/chat/workspace/transcript'));
    expect(older.request.params.get('limit')).toBe('25');
    expect(older.request.params.get('before')).toBe('8');
    older.flush({
      sessionId: workspaceId,
      turns: [{ role: 'user', content: 'turn-0' }, { role: 'assistant', content: 'turn-1' }],
      totalTurns: 10,
      startIndex: 0,
      hasMore: false
    });
    expect(component.messages.map(m => m.content)).toEqual(['turn-0', 'turn-1', 'turn-8', 'turn-9']);
    expect(component.hasMoreAbove).toBeFalse();
    expect(component.remainingOlderTurns).toBe(0);

    // Reopening the same workspace chat serves the cached window immediately without a full /transcript GET.
    const pollSpy = spyOn<any>(component, 'scheduleTranscriptPoll');
    component.refreshWorkspaceTranscript();
    http.expectNone(request => request.url.endsWith('/agents/chat/workspace/transcript'));
    expect(component.workspaceTranscriptLoading).toBeFalse();
    expect(component.messages.map(m => m.content)).toEqual(['turn-0', 'turn-1', 'turn-8', 'turn-9']);
    expect(pollSpy).toHaveBeenCalledWith(workspaceId, 0);
  });

  it('persists active ad-hoc local chats (including failed turns and bounded diagnostics) across reloads', () => {
    const adhoc = component.currentSession!;
    expect(localStorage.getItem('unified_chat_sessions:active')).toBe(adhoc.id);

    const longTail = 'L'.repeat(5000);
    component.messages = [
      { id: 'u1', role: 'user', content: 'run local model', timestamp: new Date() },
      {
        id: 'e1',
        role: 'assistant',
        content: 'Model load failed: OOM',
        timestamp: new Date(),
        error: true,
        isStreaming: true,
        liveErrorLogOutput: 'HUGE_LIVE_LOG',
        errorDiagnostics: {
          message: 'Model load failed: OOM',
          summary: 'Model load failed: OOM',
          logs: [{ label: 'serving.log', logId: 'serving', tail: longTail }]
        }
      }
    ];
    (component as any).updateCurrentSession();

    const rawStored = localStorage.getItem('unified_chat_sessions') || '';
    expect(rawStored).not.toContain('HUGE_LIVE_LOG');
    const persisted = JSON.parse(rawStored);
    const savedErr = persisted[0].messages[1];
    expect(savedErr.errorDiagnostics.logs[0].tail.length).toBe(4000);

    // Simulate page reload on /single-chat: clear in-memory state and re-run loadSessions().
    spyOn<any>(component, 'loadSyncedSessions');
    component.sessions = [];
    component.currentSession = null;
    component.messages = [];
    (component as any).loadSessions();

    const restored = component.currentSession as { id: string } | null;
    expect(restored?.id).toBe(adhoc.id);
    expect(component.messages.length).toBe(2);
    expect(component.messages[0].content).toBe('run local model');
    expect(component.messages[1].error).toBeTrue();
    expect(component.messages[1].isStreaming).toBeFalse();
    expect(component.messages[1].errorDiagnostics?.summary).toBe('Model load failed: OOM');
  });

  it('preserves rendered local error diagnostics when an empty or shorter workspace transcript snapshot arrives', () => {
    openWorkspace().flush({ sessionId: workspaceId, turns: [], totalTurns: 0 });
    component.messages = [
      { id: 'u1', role: 'user', content: 'hello local model', timestamp: new Date() },
      {
        id: 'e1',
        role: 'assistant',
        content: 'CUDA OOM',
        timestamp: new Date(),
        error: true,
        errorDiagnostics: { message: 'CUDA OOM', summary: 'CUDA OOM' }
      }
    ];

    // Empty disk snapshot (e.g. from /transcript/live initial frame on a fresh failed chat) must not wipe the error.
    (component as any).applyTranscriptSnapshot({ sessionId: workspaceId, turns: [], totalTurns: 0 }, workspaceId);
    expect(component.messages.length).toBe(2);
    expect(component.messages[1].error).toBeTrue();
    expect(component.messages[1].errorDiagnostics?.summary).toBe('CUDA OOM');

    // Existing completed history on disk + trailing failed local turn must retain the trailing error too.
    component.messages = [
      { id: 'u0', role: 'user', content: 'prior question', timestamp: new Date() },
      { id: 'a0', role: 'assistant', content: 'prior answer', timestamp: new Date() },
      { id: 'u1', role: 'user', content: 'failed retry', timestamp: new Date() },
      { id: 'e1', role: 'assistant', content: 'Model crashed', timestamp: new Date(), error: true }
    ];
    (component as any).applyTranscriptSnapshot({
      sessionId: workspaceId,
      turns: [
        { role: 'user', content: 'prior question' },
        { role: 'assistant', content: 'prior answer' }
      ],
      totalTurns: 2
    }, workspaceId);
    expect(component.messages.map(m => m.content)).toEqual([
      'prior question',
      'prior answer',
      'failed retry',
      'Model crashed'
    ]);
    expect(component.messages[3].error).toBeTrue();
  });

  it('does not attach external live transcript stream for our own recently-ended local web turn', () => {
    openWorkspace().flush({ sessionId: workspaceId, turns: [], totalTurns: 0 });
    const attachSpy = spyOn<any>(component, 'attachLiveTranscriptStream');
    const silentSpy = spyOn<any>(component, 'refreshTranscriptSilently');
    (component as any).lastLocalTurnEndedAt = Date.now();
    (component as any).lastTranscriptFingerprint = 'k:missing';

    (component as any).pollTranscriptStatus(workspaceId);
    const statusReq = http.expectOne(request => request.url.endsWith('/agents/chat/workspace/transcript/status'));
    statusReq.flush({
      sessionId: workspaceId,
      source: 'kompile',
      fingerprint: 'k:123:0',
      lastModifiedMillis: Date.now(),
      externallyActive: true,
      activeReason: 'CLI active'
    });

    expect(attachSpy).not.toHaveBeenCalled();
    expect(silentSpy).not.toHaveBeenCalled();
    expect(component.externalUpdateLabel).toBeNull();
    expect((component as any).lastTranscriptFingerprint).toBe('k:123:0');
  });

  it('still attaches live transcript stream right after a local web turn when active processes are running', () => {
    openWorkspace().flush({ sessionId: workspaceId, turns: [], totalTurns: 0 });
    const attachSpy = spyOn<any>(component, 'attachLiveTranscriptStream');
    (component as any).lastLocalTurnEndedAt = Date.now();
    (component as any).lastTranscriptFingerprint = 'k:missing';

    (component as any).pollTranscriptStatus(workspaceId);
    const statusReq = http.expectOne(request => request.url.endsWith('/agents/chat/workspace/transcript/status'));
    statusReq.flush({
      sessionId: workspaceId,
      source: 'kompile',
      fingerprint: 'k:123:0|p:1',
      lastModifiedMillis: Date.now(),
      externallyActive: true,
      activeReason: '1 active process'
    });

    expect(attachSpy).toHaveBeenCalled();
    expect(component.externalUpdateLabel).toBe('1 active process');
  });

  it('preserves cached workspace error turns across reload until disk history advances', () => {
    openWorkspace().flush({ sessionId: workspaceId, turns: [], totalTurns: 0 });
    component.messages = [
      { id: 'u1', role: 'user', content: 'first try', timestamp: new Date() },
      { id: 'e1', role: 'assistant', content: 'Model failed to load', timestamp: new Date(), error: true }
    ];
    (component as any).updateCurrentSession();

    // Simulate reload: reset in-memory state and reopen workspace while disk still has 0 turns.
    component.sessions = [];
    component.currentSession = null;
    component.messages = [];
    openWorkspace().flush({ sessionId: workspaceId, turns: [], totalTurns: 0 });
    expect(component.messages.map(m => m.content)).toEqual(['first try', 'Model failed to load']);
    expect(component.messages[1].error).toBeTrue();

    // Once disk advances with a new committed conversation, reload drops the stale cached error.
    component.sessions = [];
    component.currentSession = null;
    component.messages = [];
    openWorkspace().flush({
      sessionId: workspaceId,
      turns: [{ role: 'user', content: 'second try' }, { role: 'assistant', content: 'it works' }],
      totalTurns: 2
    });
    expect(component.messages.map(m => m.content)).toEqual(['second try', 'it works']);
    expect(component.messages.some(m => m.error)).toBeFalse();
  });

  it('tracks live CLI input readiness and queued messages from transcript status without suppressing as echo', () => {
    openWorkspace().flush({ sessionId: workspaceId, turns: [], totalTurns: 0 });
    const attachSpy = spyOn<any>(component, 'attachLiveTranscriptStream');
    (component as any).lastLocalTurnEndedAt = Date.now();
    (component as any).lastTranscriptFingerprint = 'k:missing';

    (component as any).pollTranscriptStatus(workspaceId);
    const statusReq = http.expectOne(request => request.url.endsWith('/agents/chat/workspace/transcript/status'));
    statusReq.flush({
      sessionId: workspaceId,
      source: 'kompile',
      fingerprint: 'k:123:0|ci:1|q:in:req-1',
      lastModifiedMillis: Date.now(),
      externallyActive: true,
      activeReason: 'CLI active',
      liveCliAcceptingInput: true,
      liveQueuedMessages: ['first queued', 'latest from web']
    });

    expect(component.liveCliAcceptingInput).toBeTrue();
    expect(component.liveCliQueuedMessages).toEqual(['first queued', 'latest from web']);
    expect(component.latestQueued).toEqual({ text: 'latest from web', source: 'cli' });
    expect(attachSpy).toHaveBeenCalled();
  });

  it('rolls back speculative turn bubbles and reattaches live stream when queued_to_session routes to live CLI', async () => {
    const queuedSubject = new Subject<any>();
    (service as any).getQueuedToLiveSession = () => queuedSubject.asObservable();
    (service as any).sendMessage = () => {
      queuedSubject.next({
        target: 'cli_session',
        sessionId: workspaceId,
        requestId: 'req-42',
        text: 'queued follow-up',
        message: 'Message queued in the running CLI chat'
      });
      return Promise.resolve();
    };
    openWorkspace().flush({
      sessionId: workspaceId,
      turns: [{ role: 'user', content: 'existing prompt' }, { role: 'assistant', content: 'working' }],
      totalTurns: 2
    });
    const attachSpy = spyOn<any>(component, 'attachLiveTranscriptStream');
    component.selectedAgent = { name: 'coder', displayName: 'Coder' } as any;
    component.userInput = 'queued follow-up';
    component.sendMessage();
    await Promise.resolve();

    expect(component.isStreaming).toBeFalse();
    expect(component.messages.map(m => m.content)).toEqual(['existing prompt', 'working']);
    expect(component.liveCliAcceptingInput).toBeTrue();
    expect(component.liveCliQueuedMessages).toContain('queued follow-up');
    expect(component.latestQueued).toEqual({ text: 'queued follow-up', source: 'cli' });
    expect(component.harnessControlMessage).toContain('queued');
    expect(attachSpy).toHaveBeenCalled();
  });

  it('keeps auto-scroll pinned when an active chat live snapshot arrives while scrollTop is still 0 on initial load', () => {
    spyOn<any>(component, 'attachLiveTranscriptStream');
    const fakeEl = {
      scrollHeight: 4000,
      clientHeight: 600,
      scrollTop: 0
    };
    (component as any).conversationArea = { nativeElement: fakeEl };
    (component as any).stickyScroll = {
      isPinned: true,
      pinToBottom: jasmine.createSpy('pinToBottom'),
      scrollIfPinned: jasmine.createSpy('scrollIfPinned')
    };

    openWorkspace().flush({
      sessionId: workspaceId,
      turns: [{ role: 'user', content: 'hi' }, { role: 'assistant', content: 'thinking...' }],
      totalTurns: 2,
      externallyActive: true,
      activeReason: 'CLI responding'
    });

    // Simulate live SSE snapshot arriving immediately after initial load while scrollTop is still 0.
    fakeEl.scrollTop = 0;
    (component as any).applyTranscriptSnapshot({
      sessionId: workspaceId,
      turns: [{ role: 'user', content: 'hi' }, { role: 'assistant', content: 'thinking... more tokens' }],
      totalTurns: 2,
      externallyActive: true,
      activeReason: 'CLI responding'
    }, workspaceId);

    expect((component as any).shouldScrollToBottom).toBeTrue();
    expect((component as any).stickyScroll.pinToBottom).toHaveBeenCalled();
  });

  it('preserves turn DOM identities across multi-turn snapshots and respects unpinned stickyScroll', () => {
    spyOn<any>(component, 'attachLiveTranscriptStream');
    openWorkspace().flush({
      sessionId: workspaceId,
      turns: [
        { role: 'user', content: 'hi' },
        { role: 'assistant', content: 'working...', streaming: true }
      ],
      totalTurns: 2,
      externallyActive: true,
      activeReason: 'CLI responding'
    });
    const prevAssistantId = component.messages[1].id;
    const fakeEl = {
      scrollHeight: 4000,
      clientHeight: 600,
      scrollTop: 3340 // 60px from bottom (> 48px threshold, intentionally unpinned)
    };
    (component as any).conversationArea = { nativeElement: fakeEl };
    (component as any).stickyScroll = {
      isPinned: false,
      pinToBottom: jasmine.createSpy('pinToBottom'),
      scrollIfPinned: jasmine.createSpy('scrollIfPinned')
    };
    (component as any).shouldScrollToBottom = false;
    (component as any).scrollForcePin = false;

    (component as any).applyTranscriptSnapshot({
      sessionId: workspaceId,
      turns: [
        { role: 'user', content: 'hi' },
        { role: 'assistant', content: 'working... done!', streaming: false },
        { role: 'user', content: 'next question' }
      ],
      totalTurns: 3,
      externallyActive: true,
      activeReason: 'CLI responding'
    }, workspaceId);

    // Previous assistant turn finished while a new turn arrived: its id must stay stable so
    // its inner turn scroller is not torn down.
    expect(component.messages[1].id).toBe(prevAssistantId);
    // Respect the user's unpinned viewport rather than force-scrolling back down.
    expect((component as any).shouldScrollToBottom).toBeFalse();
  });

  it('classifies active vs historical turns for intra-turn sticky scroll and running tool calls', () => {
    const longContent = 'x'.repeat(component.LARGE_MESSAGE_THRESHOLD + 50);
    const olderMsg: any = { id: 'm1', role: 'assistant', content: longContent, isStreaming: false, timestamp: new Date() };
    const runningToolMsg: any = {
      id: 'm2',
      role: 'assistant',
      content: longContent,
      isStreaming: false,
      toolUses: [{ callId: 'c1', tool: 'bash', status: 'running' }],
      timestamp: new Date()
    };
    const tailLiveMsg: any = { id: 'm3', role: 'assistant', content: longContent, isStreaming: false, timestamp: new Date() };

    component.messages = [olderMsg, runningToolMsg, tailLiveMsg];
    component.isStreaming = false;
    component.externalUpdateLabel = 'CLI responding';

    expect(component.isActiveTurn(olderMsg, 0)).toBeFalse();
    expect(component.isLargeMessage(olderMsg)).toBeTrue();

    expect(component.isActiveTurn(runningToolMsg, 1)).toBeTrue();
    expect(component.isLargeMessage(runningToolMsg)).toBeFalse();

    expect(component.isActiveTurn(tailLiveMsg, 2)).toBeTrue();
    expect(component.isLargeMessage(tailLiveMsg)).toBeTrue();
  });

  it('preserves local error diagnostics when disk only persisted a partial streamed prefix', () => {
    openWorkspace().flush({ sessionId: workspaceId, turns: [], totalTurns: 0 });
    component.messages = [
      { id: 'u1', role: 'user', content: 'generate code', timestamp: new Date() },
      {
        id: 'e1',
        role: 'assistant',
        content: 'Here is the start...\n\nLocal model crashed (CUDA OOM)',
        timestamp: new Date(),
        error: true,
        errorDiagnostics: { message: 'Local model crashed (CUDA OOM)', summary: 'Local model crashed (CUDA OOM)' }
      }
    ];

    (component as any).applyTranscriptSnapshot({
      sessionId: workspaceId,
      turns: [
        { role: 'user', content: 'generate code' },
        { role: 'assistant', content: 'Here is the start...' }
      ],
      totalTurns: 2
    }, workspaceId);

    expect(component.messages.length).toBe(2);
    expect(component.messages[1].error).toBeTrue();
    expect(component.messages[1].errorDiagnostics?.summary).toBe('Local model crashed (CUDA OOM)');
    expect(component.messages[1].content).toContain('Local model crashed (CUDA OOM)');
  });

  it('marks the live cloned tail message errored if sendAgentMessage rejects after liveMessagesSub fires', async () => {
    const liveMessages = new Subject<any[]>();
    spyOn(service, 'getLiveMessages').and.returnValue(liveMessages.asObservable());
    spyOn(service, 'sendMessage').and.callFake(async () => {
      liveMessages.next([
        { id: 'live-u1', sessionId: 's1', role: 'USER', content: 'hello', timestamp: new Date().toISOString(), streaming: false },
        { id: 'live-a1', sessionId: 's1', role: 'ASSISTANT', content: '', timestamp: new Date().toISOString(), streaming: true }
      ]);
      service.lastErrorDiagnostics = { message: 'Stream aborted', summary: 'Stream aborted' };
      throw new Error('Stream aborted');
    });

    component.userInput = 'hello';
    component.sendMessage();
    await Promise.resolve();
    await Promise.resolve();

    expect(component.isStreaming).toBeFalse();
    expect(component.messages.length).toBe(2);
    expect(component.messages[1].id).toBe('live-a1');
    expect(component.messages[1].error).toBeTrue();
    expect(component.messages[1].isStreaming).toBeFalse();
    expect(component.messages[1].errorDiagnostics?.summary).toBe('Stream aborted');
    expect(component.messages[1].content).toBe('Stream aborted');
  });

  it('closes passive live transcript EventSource when a pane becomes hidden and avoids opening one while hidden', () => {
    openWorkspace().flush({ sessionId: workspaceId, turns: [], totalTurns: 0 });
    const closeSpy = jasmine.createSpy('close');
    (component as any).liveTranscriptSource = { close: closeSpy };
    (component as any).liveTranscriptSessionId = workspaceId;

    component.viewActive = false;
    component.ngOnChanges();

    expect(closeSpy).toHaveBeenCalled();
    expect((component as any).liveTranscriptSource).toBeUndefined();

    // While hidden, an externally active status poll stays on lightweight polling instead of holding an EventSource.
    const attachSpy = spyOn<any>(component, 'attachLiveTranscriptStream');
    (component as any).lastTranscriptFingerprint = 'k:1:0';
    (component as any).pollTranscriptStatus(workspaceId);
    const statusReq = http.expectOne(request => request.url.endsWith('/agents/chat/workspace/transcript/status'));
    statusReq.flush({
      sessionId: workspaceId,
      source: 'kompile',
      fingerprint: 'k:1:0',
      lastModifiedMillis: Date.now(),
      externallyActive: true,
      activeReason: 'CLI active'
    });

    expect(attachSpy).not.toHaveBeenCalled();
    expect(component.externalUpdateLabel).toBe('CLI active');
  });

  it('blocks writes in colliding window while keeping transcript readable and unlocks seamlessly on Transfer', async () => {
    openWorkspace().flush({
      sessionId: workspaceId,
      turns: [{ role: 'user', content: 'In-flight work' }, { role: 'assistant', content: 'Working...' }],
      totalTurns: 2
    });

    // Another window holds control of this chat: colliding window stays readable in spectator mode.
    component.applyLeaseState({
      sessionId: workspaceId,
      workingDirectory: '/tmp/workspace',
      hasControl: false,
      ownedByOther: true,
      ownerClientId: 'other-window',
      ownerLabel: 'Chrome · macOS',
      epoch: 1
    });

    expect(component.leaseBlocked).toBeTrue();
    expect(component.writeBlocked).toBeTrue();
    expect(component.messages.length).toBe(2);

    // Sending or stopping is blocked while spectating so the original window continues uninterrupted.
    const sendSpy = spyOn(service, 'sendMessage');
    const cancelSpy = spyOn(service, 'cancelStreaming');
    component.userInput = 'Should not collide';
    component.sendMessage();
    component.isStreaming = true;
    component.cancelStreaming();
    expect(sendSpy).not.toHaveBeenCalled();
    expect(cancelSpy).not.toHaveBeenCalled();

    // Clicking Transfer atomically takes control while streaming continues uninterrupted.
    const transferSpy = spyOn(service, 'transferChatLease').and.resolveTo({
      sessionId: workspaceId,
      workingDirectory: '/tmp/workspace',
      hasControl: true,
      ownedByOther: false,
      ownerClientId: service.clientId,
      ownerLabel: service.clientLabel,
      epoch: 2
    });
    await component.transferChatControl();

    expect(transferSpy).toHaveBeenCalledWith(workspaceId, jasmine.any(String));
    expect(component.leaseBlocked).toBeFalse();
    expect(component.writeBlocked).toBeFalse();
    expect(component.isStreaming).toBeTrue();
  });
});

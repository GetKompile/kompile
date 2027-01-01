import { TestBed, fakeAsync, tick } from '@angular/core/testing';
import { HttpClientTestingModule, HttpTestingController } from '@angular/common/http/testing';

import {
  HarnessRunClosedError, InsightsSettingsView, InsightsTopicReport, LocalAgentChatService, SessionInsightsSnapshot,
  TimelineFollowEvent
} from './local-agent-chat.service';
import { ChatStorageService } from './chat-storage.service';
import { SKIP_ERROR_SNACKBAR } from './http-error.interceptor';
import { AgentProvider, LocalAgentSession, MessageAttachment, ToolUseEvent } from '../models/api-models';

describe('LocalAgentChatService harness transport', () => {
  let service: LocalAgentChatService;
  let storage: jasmine.SpyObj<ChatStorageService>;

  beforeEach(() => {
    storage = jasmine.createSpyObj('ChatStorageService', ['updateSession', 'updateTab']);
    TestBed.configureTestingModule({
      imports: [HttpClientTestingModule],
      providers: [
        LocalAgentChatService,
        { provide: ChatStorageService, useValue: storage }
      ]
    });
    service = TestBed.inject(LocalAgentChatService);
  });
  afterEach(() => {
    for (const store of [localStorage, sessionStorage]) {
      for (const key of Object.keys(store)) if (key.startsWith('kompile-live-run:') || key.startsWith('kompile-finished-run:')) store.removeItem(key);
    }
  });

  it('finds ongoing work without browser storage and restores current background activity using GET only', async () => {
    let stream!: ReadableStreamDefaultController<Uint8Array>;
    const fetchSpy = spyOn(window, 'fetch').and.returnValues(
      Promise.resolve(new Response(JSON.stringify({ runId: 'harness-found', agentName: 'coder', message: 'keep building' }))),
      Promise.resolve(new Response(new ReadableStream<Uint8Array>({ start(value) { stream = value; } }))));
    const saved = await service.discoverRun('browser-found', '/projects/my project');
    expect(saved?.runId).toBe('harness-found');
    expect(String(fetchSpy.calls.first().args[0])).toContain('workingDirectory=%2Fprojects%2Fmy+project');
    const run = service.resumeRun('browser-found');
    stream.enqueue(new TextEncoder().encode('event: resync\ndata: {"after":40}\n\n'
      + 'id: 41\nevent: turn_started\ndata: {"turnId":5,"source":"user","text":"follow up"}\n\n'
      + 'event: activity\ndata: {"backgroundable":false,"turnActive":false,"controlsOpen":true,"processes":[{"id":"build","state":"RUNNING"}],"tasks":[]}\n\n'));
    await new Promise(resolve => setTimeout(resolve, 0));
    expect(service.harnessActivity?.processes[0].id).toBe('build');
    expect(service.harnessActivity?.turnActive).toBeFalse();
    expect(service.liveControlsReady).toBeTrue();
    expect(service.isCurrentlyStreaming()).toBeTrue();
    expect(String(fetchSpy.calls.mostRecent().args[0])).toContain('/events/harness-found?after=0');
    expect(fetchSpy.calls.allArgs().every(args => !args[1]?.method)).toBeTrue();
    stream.enqueue(new TextEncoder().encode('id: 42\nevent: complete\ndata: {"content":"done"}\n\n'));
    stream.close(); await run;
    expect(service.getReconnectBookmark('browser-found')).toBeNull();
  });

  it('stops the exact submitted run even before its first SSE acknowledgement', async () => {
    let accepted!: (response: Response) => void;
    const fetchSpy = spyOn(window, 'fetch').and.callFake((_url, init) => init?.method === 'POST' && init.body
      ? new Promise<Response>(resolve => accepted = resolve) : Promise.resolve(new Response('{}')));
    const run = service.sendMessage(service.createSession('stop early'), 'work', { name: 'coder' } as AgentProvider,
      { sessionId: 'browser-stop-early' });
    const request = JSON.parse(String(fetchSpy.calls.first().args[1]?.body));
    expect(request.runId).toMatch(/^harness-[0-9a-f]{32}$/);
    expect(service.getReconnectBookmark('browser-stop-early')?.runId).toBe(request.runId);
    service.cancelStreaming();
    expect(String(fetchSpy.calls.mostRecent().args[0])).toContain('/cancel/' + request.runId);
    expect(fetchSpy.calls.mostRecent().args[1]?.method).toBe('POST');
    accepted(new Response('')); await run;
    expect(service.getReconnectBookmark('browser-stop-early')).toBeNull();
  });

  it('recovers a completed unseen run once, without repeatedly rediscovering its ending', async () => {
    const found = { runId: 'harness-ended-away', agentName: 'coder', message: 'continue', messageStartIndex: 4, finished: true };
    spyOn(window, 'fetch').and.returnValues(Promise.resolve(new Response(JSON.stringify(found))),
      Promise.resolve(new Response('id: 1\nevent: complete\ndata: {"content":"finished while away"}\n\n')),
      Promise.resolve(new Response(JSON.stringify(found))));
    expect((await service.discoverRun('browser-ended-away'))?.messageStartIndex).toBe(4);
    const completed: string[] = [];
    service.getStreamingComplete().subscribe(message => completed.push(message.content));
    await service.resumeRun('browser-ended-away');
    expect(completed).toEqual(['finished while away']);
    expect(await service.discoverRun('browser-ended-away')).toBeNull();
  });

  it('finishes a replayed Stop instead of leaving the returning view streaming forever', async () => {
    spyOn(window, 'fetch').and.returnValues(
      Promise.resolve(new Response(JSON.stringify({ runId: 'harness-stopped-away', agentName: 'coder', message: 'work', finished: true }))),
      Promise.resolve(new Response('id: 1\nevent: cancelled\ndata: {}\n\n')));
    await service.discoverRun('browser-stopped-away');
    const completions: { stopped?: boolean }[] = [];
    service.getStreamingComplete().subscribe(message => completions.push(message));
    await service.resumeRun('browser-stopped-away');
    expect(service.isCurrentlyStreaming()).toBeFalse();
    expect(completions.length).toBe(1);
    expect(completions[0].stopped).toBeTrue();
    expect(service.getReconnectBookmark('browser-stopped-away')).toBeNull();
  });

  it('keeps a recovered checkpoint seed atomic with its cursor while replay is still running', async () => {
    let stream!: ReadableStreamDefaultController<Uint8Array>;
    spyOn(window, 'fetch').and.returnValues(
      Promise.resolve(new Response(JSON.stringify({ runId: 'harness-atomic', agentName: 'coder', message: 'original' }))),
      Promise.resolve(new Response(new ReadableStream<Uint8Array>({ start(value) { stream = value; } }))));
    const checkpoint = await service.discoverRun('browser-atomic');
    const run = service.resumeRun('browser-atomic');
    stream.enqueue(new TextEncoder().encode('id: 1\nevent: chunk\ndata: "new delta"\n\n'));
    await new Promise(resolve => setTimeout(resolve, 0));
    expect(checkpoint?.cursor).toBe(0);
    expect(checkpoint?.seed.messages[1].content).toBe('');
    service.detachStreaming(); await run; // Detach now actively closes the browser reader.
    expect(service.getReconnectBookmark('browser-atomic')?.cursor).toBe(1);
    expect(service.getReconnectBookmark('browser-atomic')?.seed.messages[1].content).toBe('new delta');
  });

  it('does not invent an ongoing run when the server reports an idle chat', async () => {
    spyOn(window, 'fetch').and.resolveTo(new Response('{}'));
    expect(await service.discoverRun('idle-browser')).toBeNull();
    expect(service.getReconnectBookmark('idle-browser')).toBeNull();
  });

  it('reports a failed server discovery rather than resubmitting a chat', async () => {
    const fetchSpy = spyOn(window, 'fetch').and.resolveTo(new Response('', { status: 503 }));
    await expectAsync(service.discoverRun('unreachable')).toBeRejectedWithError(/HTTP 503/);
    expect(fetchSpy).toHaveBeenCalledTimes(1);
    expect(service.getReconnectBookmark('unreachable')).toBeNull();
  });

  it('routes title metadata to its browser session without adding messages', async () => {
    const sse = (type: string, data: unknown) => `event: ${type}\ndata: ${JSON.stringify(data)}\n\n`;
    spyOn(window, 'fetch').and.resolveTo(new Response(new TextEncoder().encode(
      sse('harness_session', { session_id: 'harness-title' })
      + sse('title', { session_id: 'wrong-session', title: 'Ignore' })
      + sse('title', { session_id: 'harness-title', title: '' })
      + sse('title', { session_id: 'harness-title', title: 'Fix authentication' })
      + sse('chunk', 'answer') + sse('complete', { content: 'answer' })), { status: 200 }));
    const titles: { sessionId: string; title: string }[] = [];
    service.getSessionTitle().subscribe(title => titles.push(title));
    const session = service.createSession('New Chat');
    await service.sendMessage(session, 'Fix this login', { name: 'coder' } as AgentProvider,
      { sessionId: 'browser-title' });
    expect(titles).toEqual([{ sessionId: 'browser-title', title: 'Fix authentication' }]);
    expect(session.messages.map(message => message.content)).toEqual(['Fix this login', 'answer']);
  });

  it('does not automatically steal a run back from a replacement subscriber', async () => {
    const events = 'id: 1\nevent: queued\ndata: {"processId":"harness-replaced","reconnectable":true}\n\n'
      + 'event: superseded\ndata: {"message":"another view"}\n\n';
    const fetchSpy = spyOn(window, 'fetch').and.resolveTo(new Response(new TextEncoder().encode(events), { status: 200 }));
    const errors: string[] = [];
    service.getStreamingError().subscribe(value => errors.push(value));
    await service.sendMessage(service.createSession('replaced'), 'original', { name: 'coder' } as AgentProvider, { sessionId: 'replaced-browser' });
    expect(fetchSpy).toHaveBeenCalledTimes(1);
    expect(errors).toEqual(['Run connected in another view. Work continues there.']);
    expect(service.getReconnectBookmark('replaced-browser')).not.toBeNull();
    (service as any).forgetReconnectBookmark();
  });

  it('does not apply a throttled prior-turn delta to the next turn', fakeAsync(() => {
    const values: string[] = [];
    service.getStreamingContent().subscribe(value => values.push(value));
    const raw = (service as any).streamingContentRaw$;
    raw.next({ content: 'old', epoch: 0 });
    raw.next({ content: 'old pending delta', epoch: 0 });
    (service as any).resetContentBuffer();
    (service as any).streamingContent$.next('');
    tick(60);
    expect(values[values.length - 1]).toBe('');
    raw.next({ content: 'new', epoch: 1 }); tick(60);
    expect(values[values.length - 1]).toBe('new');
    expect(values).not.toContain('old pending delta');
  }));

  it('replays a broken connection without duplicate chunks, prompts or completions', async () => {
    const event = (id: number, name: string, data: unknown) => `id: ${id}\nevent: ${name}\ndata: ${JSON.stringify(data)}\n\n`;
    const response = (text: string) => new Response(new TextEncoder().encode(text), { status: 200 });
    const fetchSpy = spyOn(window, 'fetch').and.returnValues(
      Promise.resolve(response(event(1, 'queued', { processId: 'harness-replay', reconnectable: true })
        + event(2, 'start', { processId: 'harness-replay' })
        + event(3, 'turn_started', { turnId: 1, source: 'initial', text: '' }) + event(4, 'chunk', 'first'))),
      Promise.resolve(response(event(4, 'chunk', 'first') + event(5, 'turn_complete', { turnId: 1, text: 'first' })
        + event(6, 'turn_started', { turnId: 2, source: 'user', text: 'follow up' }) + event(7, 'chunk', 'second')
        + event(8, 'turn_complete', { turnId: 2, text: 'second' }) + event(9, 'complete', { content: 'second' }))));
    const session = service.createSession('replay');
    const completions: unknown[] = [];
    service.getStreamingComplete().subscribe(value => completions.push(value));
    await service.sendMessage(session, 'original', { name: 'coder', displayName: 'Coder' } as AgentProvider, { sessionId: 'replay-browser' });
    expect(fetchSpy).toHaveBeenCalledTimes(2);
    expect(String(fetchSpy.calls.argsFor(1)[0])).toContain('/events/harness-replay?after=4');
    expect(session.messages.map(message => message.content)).toEqual(['original', 'first', 'follow up', 'second']);
    expect(session.messages.map(message => message.role)).toEqual(['USER', 'ASSISTANT', 'USER', 'ASSISTANT']);
    expect(completions.length).toBe(1);
    expect(service.getReconnectBookmark('replay-browser')).toBeNull();
  });

  describe('unreliable browser connections', () => {
    const event = (id: number, name: string, data: unknown) => `id: ${id}\nevent: ${name}\ndata: ${JSON.stringify(data)}\n\n`;
    const response = (text: string) => new Response(new TextEncoder().encode(text));
    const pause = () => new Promise(resolve => setTimeout(resolve, 0));
    let stream: ReadableStreamDefaultController<Uint8Array>;
    let fetchSpy: jasmine.Spy;
    let online: boolean;
    let oldIdle: number;
    let oldConnect: number;
    beforeEach(() => {
      online = true;
      spyOnProperty(navigator, 'onLine', 'get').and.callFake(() => online);
      oldIdle = (LocalAgentChatService as any).STREAM_IDLE_MS;
      oldConnect = (LocalAgentChatService as any).CONNECT_TIMEOUT_MS;
      (LocalAgentChatService as any).STREAM_IDLE_MS = 100;
      (LocalAgentChatService as any).CONNECT_TIMEOUT_MS = 100;
      fetchSpy = spyOn(window, 'fetch');
    });
    afterEach(() => {
      service.detachStreaming();
      (LocalAgentChatService as any).STREAM_IDLE_MS = oldIdle;
      (LocalAgentChatService as any).CONNECT_TIMEOUT_MS = oldConnect;
    });
    function start(): { session: LocalAgentSession; run: Promise<void> } {
      const session = service.createSession('network');
      const run = service.sendMessage(session, 'do it once', { name: 'coder' } as AgentProvider, { sessionId: 'network-browser' });
      return { session, run };
    }
    function open() {
      return new Response(new ReadableStream<Uint8Array>({ start(value) { stream = value; } }));
    }
    function finish(text = 'partial done') {
      return response(event(3, 'chunk', ' done') + event(4, 'complete', { content: text }));
    }
    const prefix = event(1, 'queued', { processId: 'harness-network', reconnectable: true }) + event(2, 'chunk', 'partial');

    it('recovers a POST response lost before acknowledgement by looking up its exact run, never resending', async () => {
      fetchSpy.and.callFake((_url: string, init?: RequestInit) => {
        if (init?.method === 'POST') return Promise.reject(new TypeError('Failed to fetch'));
        return Promise.resolve(response(event(1, 'queued', { processId: JSON.parse(fetchSpy.calls.first().args[1].body).runId, reconnectable: true })
          + event(2, 'complete', { content: 'done' })));
      });
      const { run } = start();
      await run;
      expect(fetchSpy).toHaveBeenCalledTimes(2);
      const submitted = JSON.parse(fetchSpy.calls.first().args[1].body);
      expect(String(fetchSpy.calls.mostRecent().args[0])).toContain(`/events/${submitted.runId}?after=0`);
      expect(fetchSpy.calls.mostRecent().args[1]?.method).toBeUndefined();
    });

    it('keeps an unconfirmed run resumable instead of pretending it completed when replay is missing', async () => {
      fetchSpy.and.returnValues(Promise.reject(new TypeError('Failed to fetch')), Promise.resolve(new Response('', { status: 404 })));
      const errors: string[] = [];
      service.getStreamingError().subscribe(error => errors.push(error));
      const { run } = start();
      await run;
      expect(fetchSpy).toHaveBeenCalledTimes(2);
      expect(service.getReconnectBookmark('network-browser')).not.toBeNull();
      expect(errors[0]).toContain('not confirmed');
    });

    it('detects offline without waiting for TCP failure and resumes from the cursor when online', async () => {
      fetchSpy.and.returnValues(Promise.resolve(open()), Promise.resolve(finish()));
      const { session, run } = start();
      stream.enqueue(new TextEncoder().encode(prefix)); await pause();
      service.liveControlsReady = true;
      online = false; window.dispatchEvent(new Event('offline')); await pause();
      expect(service.liveControlsReady).toBeFalse();
      expect((service as any).connectionMessage).toContain('offline');
      expect(fetchSpy).toHaveBeenCalledTimes(1);
      expect(service.getReconnectBookmark('network-browser')?.cursor).toBe(2);
      online = true; window.dispatchEvent(new Event('online'));
      await run;
      expect(String(fetchSpy.calls.mostRecent().args[0])).toContain('/events/harness-network?after=2');
      expect(session.messages.map(message => message.content)).toEqual(['do it once', 'partial done']);
      expect((service as any).connectionMessage).toBe('');
    });

    it('replays a silently stalled socket even when the browser still reports online', async () => {
      fetchSpy.and.returnValues(Promise.resolve(open()), Promise.resolve(finish()));
      const { session, run } = start();
      stream.enqueue(new TextEncoder().encode(prefix));
      await run;
      expect(fetchSpy).toHaveBeenCalledTimes(2);
      expect(session.messages[1].content).toBe('partial done');
    });

    it('treats SSE heartbeat comments as proof of connectivity, not missing model output', async () => {
      fetchSpy.and.resolveTo(open());
      const { run } = start();
      stream.enqueue(new TextEncoder().encode(prefix));
      for (let i = 0; i < 4; i++) {
        await new Promise(resolve => setTimeout(resolve, 40));
        stream.enqueue(new TextEncoder().encode(': heartbeat\n\n'));
      }
      stream.enqueue(new TextEncoder().encode(event(3, 'complete', { content: 'partial' }))); stream.close();
      await run;
      expect(fetchSpy).toHaveBeenCalledTimes(1);
    });

    it('bounds a stalled request before headers arrive and uses GET-only recovery', async () => {
      fetchSpy.and.callFake((_url: string, init?: RequestInit) => {
        if (init?.method === 'POST') return new Promise((_resolve, reject) =>
          init.signal!.addEventListener('abort', () => reject(new DOMException('Aborted', 'AbortError'))));
        return Promise.resolve(response(event(1, 'complete', { content: 'done' })));
      });
      const { run } = start(); await run;
      expect(fetchSpy).toHaveBeenCalledTimes(2);
      expect(fetchSpy.calls.mostRecent().args[1]?.method).toBeUndefined();
    });

    it('retains a manually resumable checkpoint when the bounded automatic retry budget is exhausted', async () => {
      const oldBudget = (LocalAgentChatService as any).MAX_RECONNECT_ATTEMPTS;
      (LocalAgentChatService as any).MAX_RECONNECT_ATTEMPTS = 2;
      const errors: string[] = []; const completions: unknown[] = [];
      service.getStreamingError().subscribe(error => errors.push(error));
      service.getStreamingComplete().subscribe(value => completions.push(value));
      fetchSpy.and.callFake((_url: string, init?: RequestInit) => init?.method === 'POST'
        ? Promise.resolve(response(prefix)) : Promise.reject(new TypeError('Network dropped')));
      try {
        const { run } = start(); await run;
        expect(fetchSpy).toHaveBeenCalledTimes(3); // One submission, two GETs, no duplicate work.
        expect(errors[0]).toContain('Reconnect the saved run');
        expect(completions).toEqual([]);
        expect(service.getReconnectBookmark('network-browser')?.cursor).toBe(2);
        fetchSpy.and.resolveTo(finish());
        await service.resumeRun('network-browser');
        expect(fetchSpy.calls.mostRecent().args[1]?.method).toBeUndefined();
        expect(completions.length).toBe(1);
      } finally { (LocalAgentChatService as any).MAX_RECONNECT_ATTEMPTS = oldBudget; }
    });

    it('does not issue another retry if the network drops during backoff', async () => {
      fetchSpy.and.returnValues(Promise.resolve(response(prefix)), Promise.reject(new TypeError('Bad connection')),
        Promise.resolve(finish()));
      const { run } = start(); await pause();
      expect(fetchSpy).toHaveBeenCalledTimes(2);
      online = false; window.dispatchEvent(new Event('offline'));
      await new Promise(resolve => setTimeout(resolve, 550));
      expect(fetchSpy).toHaveBeenCalledTimes(2);
      online = true; window.dispatchEvent(new Event('online'));
      await run;
      expect(fetchSpy).toHaveBeenCalledTimes(3);
    });

    it('keeps heartbeat events out of the transcript and replay cursor', async () => {
      fetchSpy.and.returnValues(Promise.resolve(response(prefix + 'event: heartbeat\ndata: {}\n\n')),
        Promise.resolve(finish()));
      const { session, run } = start(); await run;
      expect(String(fetchSpy.calls.mostRecent().args[0])).toContain('?after=2');
      expect(session.messages[1].content).toBe('partial done');
    });

    it('does not let offline events or retry timers revive an explicitly detached view', async () => {
      fetchSpy.and.resolveTo(open());
      const { run } = start();
      stream.enqueue(new TextEncoder().encode(prefix)); await pause();
      online = false; window.dispatchEvent(new Event('offline')); await pause();
      service.detachStreaming(); await run;
      online = true; window.dispatchEvent(new Event('online'));
      await new Promise(resolve => setTimeout(resolve, 120));
      expect(fetchSpy).toHaveBeenCalledTimes(1);
      expect((service as any).connectionMessage).toBe('');
    });
  });

  it('reattaches from a tab bookmark using GET only and preserves system turn attribution', async () => {
    const event = (id: number, name: string, data: unknown) => `id: ${id}\nevent: ${name}\ndata: ${JSON.stringify(data)}\n\n`;
    let controller!: ReadableStreamDefaultController<Uint8Array>;
    const stream = new ReadableStream<Uint8Array>({ start(value) { controller = value; } });
    const fetchSpy = spyOn(window, 'fetch').and.resolveTo(new Response(stream, { status: 200 }));
    const session = service.createSession('reload');
    const run = service.sendMessage(session, 'original', { name: 'coder', displayName: 'Coder' } as AgentProvider, { sessionId: 'reload-browser' });
    const prefix = event(1, 'queued', { processId: 'harness-reload', reconnectable: true })
      + event(2, 'turn_started', { turnId: 1, source: 'initial', text: '' }) + event(3, 'chunk', 'partial');
    controller.enqueue(new TextEncoder().encode(prefix));
    await new Promise(resolve => setTimeout(resolve, 0));
    service.detachStreaming(); await run; // Detach now actively closes the browser reader.
    const checkpoint = service.getReconnectBookmark('reload-browser');
    expect(checkpoint).not.toBeNull();
    fetchSpy.calls.reset();
    fetchSpy.and.resolveTo(new Response(new TextEncoder().encode(prefix
      + event(4, 'turn_complete', { turnId: 1, text: 'first' })
      + event(5, 'turn_started', { turnId: 2, source: 'system', text: 'Process completed' })
      + event(6, 'turn_complete', { turnId: 2, text: 'reviewed' })
      + event(7, 'complete', { content: 'reviewed' })), { status: 200 }));
    let messages: any[] = [];
    service.getLiveMessages().subscribe(value => messages = value);
    await service.resumeRun('reload-browser');
    expect(fetchSpy).toHaveBeenCalledTimes(1);
    expect(String(fetchSpy.calls.mostRecent().args[0])).toContain('/events/harness-reload?after=' + checkpoint!.cursor);
    expect(messages.map(message => message.content)).toEqual(['original', 'first', 'Process completed', 'reviewed']);
    expect(messages[2].role).toBe('SYSTEM');
    expect(service.getReconnectBookmark('reload-browser')).toBeNull();
  });

  describe('leaving the page while the server works', () => {
    const event = (id: number, name: string, data: unknown) => `id: ${id}\nevent: ${name}\ndata: ${JSON.stringify(data)}\n\n`;
    let controller: ReadableStreamDefaultController<Uint8Array>;
    let fetchSpy: jasmine.Spy;
    let run: Promise<void>;
    const sessionId = 'leave-browser';
    const key = 'kompile-live-run:' + sessionId;
    beforeEach(async () => {
      fetchSpy = spyOn(window, 'fetch').and.resolveTo(new Response(new ReadableStream<Uint8Array>({
        start(value) { controller = value; }
      }), { status: 200 }));
      run = service.sendMessage(service.createSession('leave'), 'original', { name: 'coder' } as AgentProvider, { sessionId });
      controller.enqueue(new TextEncoder().encode(event(1, 'queued', { processId: 'harness-leave', reconnectable: true })
        + event(2, 'turn_started', { turnId: 1, source: 'initial', text: '' }) + event(3, 'chunk', 'latest partial')));
      await new Promise(resolve => setTimeout(resolve, 0));
    });

    it('flushes the latest checkpoint, survives tab storage loss, and resumes without another POST', async () => {
      const errors: string[] = [];
      service.getStreamingError().subscribe(error => errors.push(error));
      const signal = fetchSpy.calls.first().args[1].signal as AbortSignal;
      service.detachStreaming(); await run; // Detach now actively closes the browser reader.
      expect(signal.aborted).toBeTrue();
      expect(fetchSpy).toHaveBeenCalledTimes(1); // no cancel request
      const checkpoint = service.getReconnectBookmark(sessionId)!;
      expect(checkpoint.cursor).toBe(3);
      expect(checkpoint.seed.messages[1].content).toBe('latest partial');
      expect(localStorage.getItem(key)).not.toBeNull();
      sessionStorage.removeItem(key); // closing the original tab
      expect(service.getReconnectBookmark(sessionId)?.runId).toBe('harness-leave');
      fetchSpy.calls.reset();
      fetchSpy.and.resolveTo(new Response(new TextEncoder().encode(
        event(4, 'turn_complete', { turnId: 1, text: 'finished while away' })
        + event(5, 'complete', { content: 'finished while away' })), { status: 200 }));
      await service.resumeRun(sessionId);
      expect(fetchSpy).toHaveBeenCalledTimes(1);
      expect(fetchSpy.calls.first().args[1].method).toBeUndefined();
      expect(String(fetchSpy.calls.first().args[0])).toContain('/events/harness-leave?after=3');
      expect(errors).toEqual([]);
      expect(service.getReconnectBookmark(sessionId)).toBeNull();
    });

    it('does not report a late socket failure as interruption after detaching', async () => {
      const errors: string[] = [];
      service.getStreamingError().subscribe(error => errors.push(error));
      service.detachStreaming();
      controller.error(new TypeError('socket closed by navigation'));
      await run;
      expect(errors).toEqual([]);
      expect(fetchSpy).toHaveBeenCalledTimes(1);
      expect(service.getReconnectBookmark(sessionId)?.cursor).toBe(3);
    });

    it('keeps legacy tab checkpoints readable', async () => {
      service.detachStreaming(); await run; // Detach now actively closes the browser reader.
      sessionStorage.setItem(key, localStorage.getItem(key)!);
      localStorage.removeItem(key);
      expect(service.getReconnectBookmark(sessionId)?.runId).toBe('harness-leave');
    });

    it('still cancels work and clears all checkpoints when Stop is explicitly requested', async () => {
      service.detachStreaming(); await run; // Detach now actively closes the browser reader.
      sessionStorage.setItem(key, localStorage.getItem(key)!);
      fetchSpy.and.resolveTo(new Response('{}', { status: 200 }));
      await service.stopReconnectRun(sessionId);
      expect(String(fetchSpy.calls.mostRecent().args[0])).toContain('/cancel/harness-leave');
      expect(fetchSpy.calls.mostRecent().args[1].method).toBe('POST');
      expect(localStorage.getItem(key)).toBeNull();
      expect(sessionStorage.getItem(key)).toBeNull();
    });

    it('never declares an unacknowledged control refused just because its view detached', async () => {
      (service as any).liveControlsReady = true;
      fetchSpy.and.resolveTo(new Response('{"accepted":true}', { status: 202 }));
      const reply = service.sendHarnessControl('input', undefined, 'follow up').catch(error => error);
      await new Promise(resolve => setTimeout(resolve, 0));
      service.detachStreaming(); await run; // Detach now actively closes the browser reader.
      const error = await reply;
      expect(error).not.toBeInstanceOf(HarnessRunClosedError);
      expect(error.message).toContain('outcome unknown');
    });
  });

  it('ignores an initial fetch failure arriving after the view left', async () => {
    let reject!: (error: Error) => void;
    const fetchSpy = spyOn(window, 'fetch').and.returnValue(new Promise<Response>((_, fail) => reject = fail));
    const errors: string[] = [];
    service.getStreamingError().subscribe(error => errors.push(error));
    const run = service.sendMessage(service.createSession('pending'), 'original', { name: 'coder' } as AgentProvider);
    service.detachStreaming();
    reject(new TypeError('navigation closed the socket'));
    await run;
    expect(errors).toEqual([]);
    expect(fetchSpy).toHaveBeenCalledTimes(1);
  });

  describe('a run the page slept through', () => {
    const event = (id: number, name: string, data: unknown) => `id: ${id}\nevent: ${name}\ndata: ${JSON.stringify(data)}\n\n`;
    const body = (text: string) => new Response(new TextEncoder().encode(text), { status: 200 });
    const prefix = event(1, 'queued', { processId: 'harness-asleep', reconnectable: true })
      + event(2, 'turn_started', { turnId: 1, source: 'initial', text: '' }) + event(3, 'chunk', 'partial');

    /** Leaves a reconnect bookmark behind, as a page that went to sleep mid-turn does. */
    async function sleepMidTurn(fetchSpy: jasmine.Spy, browserSessionId: string): Promise<void> {
      let controller!: ReadableStreamDefaultController<Uint8Array>;
      fetchSpy.and.resolveTo(new Response(new ReadableStream<Uint8Array>({ start(value) { controller = value; } }), { status: 200 }));
      const run = service.sendMessage(service.createSession('asleep'), 'original',
        { name: 'coder', displayName: 'Coder' } as AgentProvider, { sessionId: browserSessionId });
      controller.enqueue(new TextEncoder().encode(prefix));
      await new Promise(resolve => setTimeout(resolve, 0));
      service.detachStreaming(); await run; // Detach now actively closes the browser reader.
      expect(service.getReconnectBookmark(browserSessionId)).not.toBeNull();
      fetchSpy.calls.reset();
    }

    it('ends quietly and reloads the transcript when the server no longer holds the run', async () => {
      const fetchSpy = spyOn(window, 'fetch');
      await sleepMidTurn(fetchSpy, 'gone-browser');
      fetchSpy.and.resolveTo(new Response('expired', { status: 410 }));
      const errors: string[] = []; const reloads: string[] = []; const completions: unknown[] = [];
      service.getStreamingError().subscribe(value => errors.push(value));
      service.getTranscriptReloads().subscribe(value => reloads.push(value));
      service.getStreamingComplete().subscribe(value => completions.push(value));
      await service.resumeRun('gone-browser');
      expect(errors).toEqual([]);
      expect(completions.length).toBe(1);
      expect(reloads).toEqual(['gone-browser']);
      expect(service.getReconnectBookmark('gone-browser')).toBeNull();
    });

    it('follows a run past a resync and reloads the transcript when it ends', async () => {
      const fetchSpy = spyOn(window, 'fetch');
      await sleepMidTurn(fetchSpy, 'resync-browser');
      fetchSpy.and.resolveTo(body('event: resync\ndata: {"after":40}\n\n'
        + event(41, 'turn_complete', { turnId: 1, text: 'whole answer' }) + event(42, 'complete', { content: 'whole answer' })));
      const errors: string[] = []; const reloads: string[] = [];
      service.getStreamingError().subscribe(value => errors.push(value));
      service.getTranscriptReloads().subscribe(value => reloads.push(value));
      await service.resumeRun('resync-browser');
      expect(errors).toEqual([]);
      expect(reloads).toEqual(['resync-browser']);
      expect(service.getReconnectBookmark('resync-browser')).toBeNull();
    });

    it('retries a reconnect that fails while the network is still waking', async () => {
      const fetchSpy = spyOn(window, 'fetch');
      await sleepMidTurn(fetchSpy, 'waking-browser');
      // The server replays from the saved cursor, so the replay repeats everything after it.
      const cursor = service.getReconnectBookmark('waking-browser')!.cursor!;
      const replay = [event(3, 'chunk', 'partial'), event(4, 'turn_complete', { turnId: 1, text: 'done' }),
        event(5, 'complete', { content: 'done' })].slice(Math.max(0, cursor - 2)).join('');
      fetchSpy.and.returnValues(Promise.reject(new TypeError('Failed to fetch')),
        Promise.resolve(new Response('proxy', { status: 502 })), Promise.resolve(body(replay)));
      const errors: string[] = [];
      service.getStreamingError().subscribe(value => errors.push(value));
      await service.resumeRun('waking-browser');
      expect(fetchSpy).toHaveBeenCalledTimes(3);
      expect(errors).toEqual([]);
      expect(service.getReconnectBookmark('waking-browser')).toBeNull();
    });
  });

  it('keeps live activity nonterminal and waits for correlated execution acknowledgements', async () => {
    let stream!: ReadableStreamDefaultController<Uint8Array>;
    const body = new ReadableStream<Uint8Array>({ start(controller) { stream = controller; } });
    const emit = (name: string, data: unknown) => stream.enqueue(new TextEncoder().encode(`event: ${name}\ndata: ${JSON.stringify(data)}\n\n`));
    const fetchSpy = spyOn(window, 'fetch').and.resolveTo(new Response(body, { status: 200 }));
    const session = service.createSession('live');
    const run = service.sendMessage(session, 'first', { name: 'coder', displayName: 'Coder' } as AgentProvider);
    emit('start', { processId: 'harness-1' });
    emit('activity', { backgroundable: true, turnActive: true, processes: [], tasks: [] });
    await new Promise(resolve => setTimeout(resolve, 0));
    expect(service.liveControlsReady).toBeTrue();
    fetchSpy.and.resolveTo(new Response(JSON.stringify({ accepted: true }), { status: 202 }));
    let acknowledged = false;
    const reply = service.sendHarnessControl('background').then(value => { acknowledged = true; return value; });
    await new Promise(resolve => setTimeout(resolve, 0));
    expect(acknowledged).toBeFalse();
    const frame = JSON.parse(String((fetchSpy.calls.mostRecent().args[1] as RequestInit).body));
    emit('control', { requestId: 'wrong', action: 'background', ok: true, message: 'wrong' });
    emit('control', { requestId: frame.requestId, action: 'background', ok: true, message: 'Task detached' });
    expect((await reply).message).toBe('Task detached');
    fetchSpy.and.resolveTo(new Response(JSON.stringify({ accepted: true }), { status: 202 }));
    const childReply = service.sendHarnessControl('subagent_input', 'child-1', 'continue child');
    const childFrame = JSON.parse(String((fetchSpy.calls.mostRecent().args[1] as RequestInit).body));
    expect(childFrame.targetId).toBe('child-1');
    expect(childFrame.text).toBe('continue child');
    emit('control', { requestId: childFrame.requestId, action: 'subagent_input', ok: true, message: 'queued' });
    expect((await childReply).ok).toBeTrue();
    expect(service.liveInputHistory).toEqual([]); // child text is not queued into parent input
    emit('chunk', 'first answer');
    emit('turn_complete', { text: 'first answer' });
    await new Promise(resolve => setTimeout(resolve, 0));
    expect(service.getCurrentProcessId()).toBe('harness-1');
    expect(service.liveControlsReady).toBeTrue();
    emit('chunk', 'completion answer');
    emit('turn_complete', { text: 'completion answer' });
    emit('complete', { content: 'completion answer' });
    stream.close();
    await run;
    expect(session.messages[1].content).toBe('first answer\n\ncompletion answer');
    expect(service.liveControlsReady).toBeFalse();
    expect(service.getCurrentProcessId()).toBeNull();
  });

  it('stops sending live input once the run is finishing and reports input it never took', async () => {
    let stream!: ReadableStreamDefaultController<Uint8Array>;
    const body = new ReadableStream<Uint8Array>({ start(controller) { stream = controller; } });
    const emit = (name: string, data: unknown) => stream.enqueue(new TextEncoder().encode(`event: ${name}\ndata: ${JSON.stringify(data)}\n\n`));
    const fetchSpy = spyOn(window, 'fetch').and.resolveTo(new Response(body, { status: 200 }));
    const session = service.createSession('finishing');
    const run = service.sendMessage(session, 'first', { name: 'coder', displayName: 'Coder' } as AgentProvider);
    emit('start', { processId: 'harness-1' });
    emit('activity', { backgroundable: false, turnActive: true, controlsOpen: true, processes: [], tasks: [] });
    await new Promise(resolve => setTimeout(resolve, 0));
    expect(service.liveControlsReady).toBeTrue();

    // Sent just as the run closed: the harness answers that it never took it, well before any timeout.
    fetchSpy.and.resolveTo(new Response(JSON.stringify({ accepted: true }), { status: 202 }));
    const late = expectAsync(service.sendHarnessControl('input', undefined, 'next')).toBeRejectedWith(jasmine.any(HarnessRunClosedError));
    await new Promise(resolve => setTimeout(resolve, 0));
    const frame = JSON.parse(String((fetchSpy.calls.mostRecent().args[1] as RequestInit).body));
    emit('turn_complete', { text: 'answer' });
    emit('control', { requestId: frame.requestId, action: 'input', ok: false, message: 'Run closed', closed: true });
    emit('activity', { backgroundable: false, turnActive: false, controlsOpen: false, processes: [], tasks: [] });
    await late;
    await new Promise(resolve => setTimeout(resolve, 0));
    expect(service.liveControlsReady).toBeFalse();
    expect(service.getCurrentProcessId()).toBe('harness-1'); // its end is still streaming
    expect(service.liveInputHistory).toEqual([]);

    emit('complete', { content: 'answer' });
    stream.close();
    await run;
  });

  it('reports a control the server refused for a finishing run as never taken', async () => {
    (service as any).currentProcessId = 'harness-test';
    service.liveControlsReady = true;
    spyOn(window, 'fetch').and.resolveTo(new Response(
      JSON.stringify({ accepted: false, message: 'Live controls are not ready' }), { status: 409 }));
    await expectAsync(service.sendHarnessControl('input', undefined, 'next'))
      .toBeRejectedWith(jasmine.any(HarnessRunClosedError));
  });

  it('marks unconfirmed process state unknown rather than claiming successful cancellation', () => {
    service.harnessActivity = { backgroundable: true, turnActive: true,
      tasks: [], processes: [{ id: 'p', description: 'build', state: 'RUNNING' }] };
    (service as any).closeHarnessControls();
    expect(service.harnessActivity?.processes[0].state).toBe('UNKNOWN (run ended)');
    expect(service.liveControlsReady).toBeFalse();
  });

  it('rejects controls without a live run and never sends live slash commands as model text', async () => {
    const fetchSpy = spyOn(window, 'fetch');
    await expectAsync(service.sendHarnessControl('background')).toBeRejectedWithError('No live harness run');
    (service as any).currentProcessId = 'harness-test';
    service.liveControlsReady = true;
    await expectAsync(service.sendHarnessControl('input', undefined, '/model x')).toBeRejected();
    await expectAsync(service.sendHarnessControl('subagent_input', 'child', '/model x')).toBeRejected();
    expect(fetchSpy).not.toHaveBeenCalled();
  });

  it('sends stable session and inline attachments to the single JSON harness endpoint', async () => {
    const encoder = new TextEncoder();
    const body = new ReadableStream<Uint8Array>({
      start(controller) {
        controller.enqueue(encoder.encode(
          'event: start\ndata: {"processId":"harness-1"}\n\n'
          + 'event: harness_session\ndata: {"session_id":"web-a","provider":"custom","model":"m"}\n\n'
          + 'event: chunk\ndata: "ok"\n\n'
          + 'event: complete\ndata: {"content":"ok","engine":"kompile-cli-main"}\n\n'));
        controller.close();
      }
    });
    const fetchSpy = spyOn(window, 'fetch').and.resolveTo(new Response(body, {
      status: 200,
      headers: { 'Content-Type': 'text/event-stream' }
    }));
    const session: LocalAgentSession = {
      id: 'agent-storage-id',
      name: 'Browser chat',
      createdAt: new Date().toISOString(),
      updatedAt: new Date().toISOString(),
      messages: [],
      archived: false,
      totalTokens: 0,
      messageCount: 0
    };
    const agent: AgentProvider = {
      name: 'crawler',
      displayName: 'Crawler',
      command: 'kompile chat',
      skipPermissionsFlag: '--dangerously-skip-permissions',
      skipPermissions: true,
      args: [],
      environment: {},
      available: true,
      isDefault: true,
      description: 'Crawl persona',
      agentType: 'HARNESS',
      supportsVision: true
    };
    const image: MessageAttachment = {
      filename: 'plot.png',
      mimeType: 'image/png',
      base64Data: 'AQID',
      isImage: true,
      previewUrl: 'data:image/png;base64,AQID'
    };

    await service.sendMessage(session, 'crawl this', agent, {
      sessionId: 'browser-visible-session',
      enableMemory: true,
      systemPromptOverride: 'Use the project workflow.',
      enableRag: true,
      attachments: [image]
    });

    expect(fetchSpy).toHaveBeenCalledTimes(1);
    const [url, init] = fetchSpy.calls.mostRecent().args;
    expect(String(url)).toContain('/agents/chat/stream');
    expect(String(url)).not.toContain('stream-with-files');
    const request = JSON.parse(String((init as RequestInit).body));
    expect(request.sessionId).toBe('browser-visible-session');
    expect(request.agentName).toBe('crawler');
    expect(request.skipPermissions).toBeFalse();
    expect(request.enableMemory).toBeTrue();
    expect(request.systemPromptOverride).toBe('Use the project workflow.');
    expect(request.enableRag).toBeTrue();
    expect(request.attachments[0].base64Data).toBe('AQID');
    expect(request.attachments[0].previewUrl).toBeUndefined();
    expect(session.messages[1].content).toBe('ok');
    expect(session.metadata?.['engine']).toBe('kompile-cli-main');
    expect(storage.updateSession).toHaveBeenCalled();
  });

  it('displays CLI command outcomes without model attribution or replaying commands in history', async () => {
    const response = (events: string) => new Response(new ReadableStream<Uint8Array>({
      start(controller) {
        // Exercise framing across arbitrary network chunks.
        const bytes = new TextEncoder().encode(events);
        controller.enqueue(bytes.slice(0, 37));
        controller.enqueue(bytes.slice(37));
        controller.close();
      }
    }), { status: 200 });
    const event = (name: string, data: unknown) => `event: ${name}\ndata: ${JSON.stringify(data)}\n\n`;
    const session = service.createSession('commands');
    const agent = { name: 'coder', displayName: 'Coder' } as AgentProvider;
    const fetchSpy = spyOn(window, 'fetch');
    const errors: string[] = [];
    service.getStreamingError().subscribe(error => errors.push(error));
    for (const status of ['COMPLETED', 'UNKNOWN_COMMAND', 'TERMINAL_REQUIRED', 'LIVE_SESSION_REQUIRED', 'NOT_YET_SUPPORTED']) {
      const outcome = { command: '/example', status, text: `Outcome ${status}`, ok: status === 'COMPLETED', exit: status === 'COMPLETED' ? 0 : 2 };
      fetchSpy.and.resolveTo(response(event('command', outcome)
        + event('complete', { content: outcome.text, commandOutcome: outcome })));
      await service.sendMessage(session, '/example raw args', agent);
      const displayed = session.messages[session.messages.length - 1];
      expect(displayed.role).toBe('SYSTEM');
      expect(displayed.agent).toBeUndefined();
      expect(displayed.content).toBe(outcome.text);
      expect(displayed.streaming).toBeFalse();
    }
    // Structured /model payloads ride along on the outcome verbatim (no Spring-
    // or browser-side reinterpretation) and still stay out of model history.
    const menuOutcome = {
      command: '/model', status: 'INTERACTION_REQUIRED', text: 'Menu text',
      ok: true, exit: 0,
      data: {
        menu: 'model' as const, provider: 'custom', currentModel: 'm-large',
        models: [{ id: 'm-large', contextLimit: 32768, current: true }]
      }
    };
    fetchSpy.and.resolveTo(response(event('command', menuOutcome)
      + event('complete', { content: menuOutcome.text, commandOutcome: menuOutcome })));
    await service.sendMessage(session, '/model', agent);
    const menuDisplayed = session.messages[session.messages.length - 1];
    expect(menuDisplayed.role).toBe('SYSTEM');
    expect(menuDisplayed.commandOutcome?.data).toEqual(menuOutcome.data);
    const restoredMenu = JSON.parse(JSON.stringify(session)) as LocalAgentSession;
    expect(restoredMenu.messages[restoredMenu.messages.length - 1].commandOutcome?.data)
      .toEqual(menuOutcome.data);
    expect(errors).toEqual([]);
    // Markers survive normal JSON session persistence, not just an in-memory set.
    const restored = JSON.parse(JSON.stringify(session)) as LocalAgentSession;
    fetchSpy.and.resolveTo(response(event('complete', { content: 'model answer' })));
    await service.sendMessage(restored, '/custom-skill only raw args', agent);
    let request = JSON.parse(String((fetchSpy.calls.mostRecent().args[1] as RequestInit).body));
    expect(request.message).toBe('/custom-skill only raw args');
    expect(request.chatHistory).toEqual([]);
    fetchSpy.and.resolveTo(response(event('complete', { content: 'next answer' })));
    await service.sendMessage(restored, 'follow up', agent);
    request = JSON.parse(String((fetchSpy.calls.mostRecent().args[1] as RequestInit).body));
    expect(request.chatHistory).toEqual([
      { role: 'USER', content: '/custom-skill only raw args' },
      { role: 'ASSISTANT', content: 'model answer' }
    ]);
  });

  it('reports an abrupt SSE close as an error instead of a successful response', async () => {
    const encoder = new TextEncoder();
    const body = new ReadableStream<Uint8Array>({
      start(controller) {
        controller.enqueue(encoder.encode(
          'event: start\ndata: {"processId":"harness-truncated"}\n\n'
          + 'event: chunk\ndata: "partial"\n\n'));
        controller.close();
      }
    });
    spyOn(window, 'fetch').and.resolveTo(new Response(body, {
      status: 200,
      headers: { 'Content-Type': 'text/event-stream' }
    }));
    const session: LocalAgentSession = {
      id: 'truncated-session',
      name: 'Browser chat',
      createdAt: new Date().toISOString(),
      updatedAt: new Date().toISOString(),
      messages: [],
      archived: false,
      totalTokens: 0,
      messageCount: 0
    };
    const agent: AgentProvider = {
      name: 'crawler',
      displayName: 'Crawler',
      command: 'kompile chat',
      skipPermissionsFlag: '--dangerously-skip-permissions',
      skipPermissions: false,
      args: [],
      environment: {},
      available: true,
      isDefault: true,
      description: 'Crawl persona',
      agentType: 'HARNESS',
      supportsVision: false
    };
    const errors: string[] = [];
    const completions: unknown[] = [];
    service.getStreamingError().subscribe(error => errors.push(error));
    service.getStreamingComplete().subscribe(message => completions.push(message));

    await service.sendMessage(session, 'crawl this', agent);

    expect(errors).toEqual(['Kompile harness stream ended without a terminal event']);
    expect(completions).toEqual([]);
    expect(session.messages[1].error).toBeTrue();
    expect(session.messages[1].content).toBe('partial');
  });

  it('rolls back speculative placeholders and emits queuedToLiveSession on queued_to_session SSE', async () => {
    const encoder = new TextEncoder();
    const payload = {
      target: 'cli_session',
      sessionId: 'cli-sess-99',
      requestId: 'req-99',
      text: 'queue this cleanly',
      message: 'Message queued in the running CLI chat'
    };
    const body = new ReadableStream<Uint8Array>({
      start(controller) {
        controller.enqueue(encoder.encode(
          'event: queued_to_session\ndata: ' + JSON.stringify(payload) + '\n\n'
          + 'event: complete\ndata: ' + JSON.stringify({ ...payload, queued: true, content: '' }) + '\n\n'));
        controller.close();
      }
    });
    spyOn(window, 'fetch').and.resolveTo(new Response(body, {
      status: 200,
      headers: { 'Content-Type': 'text/event-stream' }
    }));
    const session = service.createSession('live-cli-chat');
    const agent = { name: 'coder', displayName: 'Coder' } as AgentProvider;
    const queuedEvents: any[] = [];
    const completions: any[] = [];
    const errors: string[] = [];
    service.getQueuedToLiveSession().subscribe(ev => queuedEvents.push(ev));
    service.getStreamingComplete().subscribe(msg => completions.push(msg));
    service.getStreamingError().subscribe(err => errors.push(err));

    await service.sendMessage(session, 'queue this cleanly', agent, { sessionId: 'cli-sess-99' });

    expect(errors).toEqual([]);
    expect(completions).toEqual([]);
    expect(session.messages).toEqual([]);
    expect(queuedEvents.length).toBe(1);
    expect(queuedEvents[0].target).toBe('cli_session');
    expect(queuedEvents[0].sessionId).toBe('cli-sess-99');
    expect(queuedEvents[0].text).toBe('queue this cleanly');
  });

  it('parses structured error diagnostics from SSE error events and exposes logs', async () => {
    const session = service.createSession('error-diag');
    const sse = [
      'event: start',
      'data: {"processId":"run-99"}',
      '',
      'event: error',
      'data: {"message":"ProviderChatFailure: DSP failed","runId":"run-99","sessionId":"s-99","diagnostics":{"summary":"DSP execution failed","model":"qwen3.5-4b","provider":"kompile-local","logs":[{"label":"Local model server","logId":"subprocess:model-serving-1.log","path":"/home/u/.kompile/logs/subprocesses/model-serving-1.log","tail":"KERNEL_FAILURE (50)"}]}}',
      ''
    ].join('\n');
    spyOn(window, 'fetch').and.resolveTo(new Response(sse, { status: 200 }));

    const errors: string[] = [];
    const details: any[] = [];
    service.getStreamingError().subscribe(err => errors.push(err));
    service.getStreamingErrorDetail().subscribe(detail => details.push(detail));

    await service.sendMessage(session, 'hi', { name: 'coder', displayName: 'Coder' } as AgentProvider);

    expect(errors).toEqual(['DSP execution failed']);
    expect(details.length).toBe(1);
    expect(details[0].model).toBe('qwen3.5-4b');
    expect(details[0].runId).toBe('run-99');
    expect(details[0].logs?.[0]?.logId).toBe('subprocess:model-serving-1.log');
    expect(session.messages[1].error).toBeTrue();
    expect(session.messages[1].errorDiagnostics?.logs?.[0]?.tail).toContain('KERNEL_FAILURE (50)');
  });

  /** A harness run whose SSE events the test emits one at a time. */
  const openRun = (session: LocalAgentSession, text: string) => {
    let stream!: ReadableStreamDefaultController<Uint8Array>;
    const body = new ReadableStream<Uint8Array>({ start(controller) { stream = controller; } });
    const fetchSpy = spyOn(window, 'fetch').and.resolveTo(new Response(body, { status: 200 }));
    const run = service.sendMessage(session, text, { name: 'coder', displayName: 'Coder' } as AgentProvider);
    const emit = (name: string, data: unknown) =>
      stream.enqueue(new TextEncoder().encode(`event: ${name}\ndata: ${JSON.stringify(data)}\n\n`));
    const finish = async (content: string) => { emit('complete', { content }); stream.close(); await run; };
    return { fetchSpy, emit, finish };
  };
  const settle = () => new Promise(resolve => setTimeout(resolve, 0));

  it('sends live slash commands as command frames and queues only the ones bound for the model', async () => {
    const { fetchSpy, emit, finish } = openRun(service.createSession('live-commands'), 'first');
    emit('start', { processId: 'harness-commands' });
    emit('activity', { backgroundable: true, turnActive: true, processes: [], tasks: [] });
    await settle();
    await expectAsync(service.sendHarnessControl('command', undefined, 'processes')).toBeRejectedWithError('A command starts with /');
    await expectAsync(service.sendHarnessControl('command', undefined, '  ')).toBeRejectedWithError('Nothing to send');
    const command = (text: string, reply: object) => {
      fetchSpy.and.resolveTo(new Response(JSON.stringify({ accepted: true }), { status: 202 }));
      const answer = service.sendHarnessControl('command', undefined, text);
      const [url, init] = fetchSpy.calls.mostRecent().args;
      const frame = JSON.parse(String((init as RequestInit).body));
      expect(String(url)).toContain('/agents/chat/control/harness-commands');
      expect(frame).toEqual(jasmine.objectContaining({ version: 1, action: 'command', text }));
      emit('control', { requestId: frame.requestId, action: 'command', ...reply });
      return answer;
    };
    expect((await command('/processes', { ok: true, message: 'build  RUNNING' })).message).toBe('build  RUNNING');
    expect((await command('/compact', { ok: false, deferred: true, message: 'Runs after this turn' })).deferred).toBeTrue();
    expect((await command('/review src', { ok: true, queued: true, message: 'Queued' })).queued).toBeTrue();
    // Answered and deferred commands never reach the model; a queued one waits with typed input.
    expect(service.liveInputHistory).toEqual(['/review src']);
    await finish('done');
  });

  it('updates native output on the running card without text echo, duplicate cards or replay reopening', async () => {
    const session = service.createSession('native-output');
    const { emit, finish } = openRun(session, 'build');
    emit('start', { processId: 'native-run' });
    emit('chunk', 'Building.');
    emit('tool_use', { callId: 'native-1', toolName: 'bash', input: '{"command":"build"}', status: 'started' });
    const detail = { displayName: 'Bash', sections: [{ label: 'output', runs: [{ text: 'compiling' }] }] };
    emit('tool_output', { callId: 'native-1', toolName: 'bash', status: 'started', detail });
    emit('tool_output', { callId: 'missing', toolName: 'bash', status: 'started', detail });
    await settle();
    const message = session.messages[1];
    expect(message.content).toBe('Building.');
    expect(message.toolUses?.length).toBe(1);
    expect(message.toolUses?.[0]).toEqual(jasmine.objectContaining({ status: 'started', textOffset: 9, input: '{"command":"build"}', detail }));
    const completed = { displayName: 'Bash', error: 'exit 1', sections: [{ label: 'output', runs: [{ text: 'build failed' }] }] };
    emit('tool_result', { callId: 'native-1', toolName: 'bash', status: 'completed', ok: false, durationMs: 15, detail: completed });
    emit('tool_output', { callId: 'native-1', toolName: 'bash', status: 'started', detail });
    emit('tool_use', { callId: 'native-1', toolName: 'bash', status: 'started' });
    await settle();
    expect(message.toolUses?.length).toBe(1);
    expect(message.toolUses?.[0]).toEqual(jasmine.objectContaining({ status: 'completed', ok: false, durationMs: 15, textOffset: 9, detail: completed }));
    await finish('Building.');
    expect(message.toolUses?.[0].detail).toEqual(completed);
  });

  it('merges in-flight started tool_use updates into open cards without reopening completed ones', async () => {
    const session = service.createSession('agy-live-tool-update');
    const { emit, finish } = openRun(session, 'run tests');
    emit('start', { processId: 'agy-run' });
    emit('tool_use', { callId: 'tc-1', toolName: 'tool', input: '', status: 'started' });
    emit('tool_use', { callId: 'tc-1', toolName: 'mcp_kompile_bash', input: '{"command":"mvn test"}', status: 'started' });
    const liveDetail = { displayName: 'Bash', sections: [{ label: 'output', runs: [{ text: 'Running suite...' }] }] };
    emit('tool_output', { callId: 'tc-1', toolName: 'mcp_kompile_bash', status: 'started', detail: liveDetail });
    await settle();
    const message = session.messages[1];
    expect(message.toolUses?.length).toBe(1);
    expect(message.toolUses?.[0]).toEqual(jasmine.objectContaining({
      callId: 'tc-1',
      tool: 'mcp_kompile_bash',
      input: '{"command":"mvn test"}',
      status: 'started',
      detail: liveDetail
    }));
    const doneDetail = { displayName: 'Bash', sections: [{ label: 'output', runs: [{ text: 'BUILD SUCCESS' }] }] };
    emit('tool_result', { callId: 'tc-1', toolName: 'mcp_kompile_bash', status: 'completed', ok: true, durationMs: 42, detail: doneDetail });
    emit('tool_use', { callId: 'tc-1', toolName: 'tool', input: '', status: 'started' });
    await settle();
    expect(message.toolUses?.length).toBe(1);
    expect(message.toolUses?.[0]).toEqual(jasmine.objectContaining({
      callId: 'tc-1',
      tool: 'mcp_kompile_bash',
      status: 'completed',
      ok: true,
      durationMs: 42,
      detail: doneDetail
    }));
    await finish('Done.');
  });

  it('records harness tool calls where they ran and merges each completion into its call', async () => {
    const session = service.createSession('tools');
    let calls: ToolUseEvent[] = [];
    service.getToolCalls().subscribe(value => calls = value);
    const { emit, finish } = openRun(session, 'read it');
    emit('start', { processId: 'harness-tools' });
    emit('chunk', 'Reading.');
    emit('tool_use', { callId: 'c1', toolName: 'mcp__kompile__read', input: { file_path: 'Foo.java' }, status: 'started' });
    emit('tool_use', { toolName: 'bash', input: 'ls', status: 'started' });
    emit('tool_use', { tool: 'Read', input: 'echoed into the text by a managed lane' });
    emit('chunk', ' Done.');
    emit('tool_result', { toolName: 'bash', ok: false, durationMs: 5, status: 'completed' });
    emit('tool_result', { callId: 'c1', toolName: 'mcp__kompile__read', ok: true, durationMs: 12, status: 'completed',
      detail: { displayName: 'Read', sections: [{ label: 'content', runs: [{ text: 'class Foo {}', file: 'Foo.java' }] }] } });
    emit('tool_result', { toolName: 'grep', ok: true, durationMs: 1 });
    await settle();

    expect(calls.map(call => [call.tool, call.status, call.ok, call.durationMs, call.textOffset])).toEqual([
      ['mcp__kompile__read', 'completed', true, 12, 'Reading.'.length],
      ['bash', 'completed', false, 5, 'Reading.'.length]
    ]);
    expect(calls[0].input).toBe('{"file_path":"Foo.java"}');
    expect(calls[0].detail?.sections?.[0].runs[0].text).toBe('class Foo {}');
    expect(session.messages[1].toolUses).toBe(calls);
    await finish('Reading. Done.');
    expect(session.messages[1].toolUses?.length).toBe(2);
  });

  it('shows streamed reasoning above the answer while the stored answer stays text only', async () => {
    const session = service.createSession('thinking');
    const displayed: string[] = [];
    (service as any).streamingContentRaw$.subscribe(({ content }: { content: string }) => displayed.push(content));
    const { emit, finish } = openRun(session, 'why');
    emit('start', { processId: 'harness-thinking' });
    emit('thinking', 'Checking the ');
    emit('thinking', 'build.');
    await settle();
    expect(displayed[displayed.length - 1]).toBe('<thinking>Checking the build.');
    expect(session.messages[1].content).toBe('');

    emit('chunk', 'It passes.');
    await settle();
    expect(displayed[displayed.length - 1]).toBe('<thinking>Checking the build.</thinking>\n\nIt passes.');
    expect(session.messages[1].content).toBe('It passes.');

    await finish('It passes.');
    expect(session.messages[1].content).toBe('<thinking>Checking the build.</thinking>\n\nIt passes.');
  });

  it('closes thinking block on turn_complete even when answer arrives only in turn_complete or is empty', async () => {
    const session = service.createSession('thinking-turn-complete');
    const { emit, finish } = openRun(session, 'explain');
    emit('start', { processId: 'harness-thinking-tc' });
    emit('turn_started', { turnId: 1, source: 'initial', text: 'explain' });
    emit('thinking', 'Working through the local model plan.');
    await settle();
    emit('turn_complete', { turnId: 1, text: 'Final local answer.' });
    await settle();
    expect(session.messages[1].content).toBe('<thinking>Working through the local model plan.</thinking>\n\nFinal local answer.');
    await finish('Final local answer.');
    expect(session.messages[1].content).toBe('<thinking>Working through the local model plan.</thinking>\n\nFinal local answer.');
  });

  it('closes thinking block on complete when a turn ends with reasoning only', async () => {
    const session = service.createSession('thinking-only');
    const { emit, finish } = openRun(session, 'reason');
    emit('start', { processId: 'harness-thinking-only' });
    emit('thinking', 'Partial local reasoning.');
    await settle();
    await finish('');
    expect(session.messages[1].content).toBe('<thinking>Partial local reasoning.</thinking>');
  });

  it('separates multi-phase thinking around tool calls, escapes literal closing tags, and strips thinking from chatHistory', async () => {
    const session = service.createSession('thinking-phases');
    const { emit, finish } = openRun(session, 'inspect');
    emit('start', { processId: 'harness-thinking-phases' });
    emit('thinking', 'First phase mentioning </thinking> tag.');
    emit('tool_use', { callId: 'c1', toolName: 'read', status: 'started', input: '{}' });
    emit('thinking', 'Second phase after tool.');
    emit('chunk', 'Final answer.');
    await settle();
    await finish('Final answer.');
    expect(session.messages[1].content).toBe(
      '<thinking>First phase mentioning &lt;/thinking&gt; tag.\n\nSecond phase after tool.</thinking>\n\nFinal answer.'
    );

    const history = (service as any).buildChatHistory({
      ...session,
      messages: [...session.messages, { id: 'u2', sessionId: session.id, role: 'USER', content: 'next', timestamp: '' },
        { id: 'a2', sessionId: session.id, role: 'ASSISTANT', content: '', timestamp: '' }]
    }, 20);
    expect(history[1].content).toBe('Final answer.');
    expect(session.messages[1].content).toContain('<thinking>');
  });

  it('preserves streamed thinking above the error when a stream fails mid-reasoning', async () => {
    const session = service.createSession('thinking-error');
    let stream!: ReadableStreamDefaultController<Uint8Array>;
    spyOn(window, 'fetch').and.resolveTo(new Response(new ReadableStream<Uint8Array>({ start(c) { stream = c; } }), { status: 200 }));
    const run = service.sendMessage(session, 'fail', { name: 'coder', displayName: 'Coder' } as AgentProvider);
    stream.enqueue(new TextEncoder().encode(
      'event: start\ndata: {"processId":"harness-thinking-err"}\n\n'
      + 'event: thinking\ndata: "Reasoning before failure."\n\n'
      + 'event: error\ndata: {"message":"Model timed out"}\n\n'));
    stream.close();
    await run;
    expect(session.messages[1].content).toBe('<thinking>Reasoning before failure.</thinking>\n\nError: Model timed out');
  });

  it('preserves streamed thinking above [Stopped] when cancelStreaming is called during reasoning', async () => {
    const session = service.createSession('thinking-stop');
    let stream!: ReadableStreamDefaultController<Uint8Array>;
    spyOn(window, 'fetch').and.callFake((_url, init) => init?.method === 'POST' && init.body
      ? Promise.resolve(new Response(new ReadableStream<Uint8Array>({ start(c) { stream = c; } }), { status: 200 }))
      : Promise.resolve(new Response('{}')));
    const run = service.sendMessage(session, 'stop', { name: 'coder', displayName: 'Coder' } as AgentProvider);
    stream.enqueue(new TextEncoder().encode(
      'event: start\ndata: {"processId":"harness-thinking-stop"}\n\n'
      + 'event: thinking\ndata: "Reasoning before stop."\n\n'));
    await settle();
    service.cancelStreaming();
    await run;
    expect(session.messages[1].content).toBe('<thinking>Reasoning before stop.</thinking>\n\n[Stopped]');
  });

  it('preserves streamed thinking across detach and reconnect bookmark resume', async () => {
    let firstStream!: ReadableStreamDefaultController<Uint8Array>;
    let secondStream!: ReadableStreamDefaultController<Uint8Array>;
    spyOn(window, 'fetch').and.returnValues(
      Promise.resolve(new Response(new ReadableStream<Uint8Array>({ start(c) { firstStream = c; } }))),
      Promise.resolve(new Response(new ReadableStream<Uint8Array>({ start(c) { secondStream = c; } }))));
    const session = service.createSession('thinking-reconnect');
    const first = service.sendMessage(session, 'reason across reload', { name: 'coder' } as AgentProvider,
      { sessionId: 'browser-thinking-reconnect' });
    firstStream.enqueue(new TextEncoder().encode(
      'id: 1\nevent: queued\ndata: {"processId":"harness-think-rec","reconnectable":true}\n\n'
      + 'id: 2\nevent: thinking\ndata: "Part one. "\n\n'));
    await new Promise(resolve => setTimeout(resolve, 0));
    service.detachStreaming();
    await first;
    expect(service.getReconnectBookmark('browser-thinking-reconnect')?.thinkingBuffer).toBe('Part one. ');

    const completed: string[] = [];
    service.getStreamingComplete().subscribe(m => completed.push(m.content));
    const resumed = service.resumeRun('browser-thinking-reconnect');
    secondStream.enqueue(new TextEncoder().encode(
      'id: 3\nevent: thinking\ndata: "Part two."\n\n'
      + 'id: 4\nevent: chunk\ndata: "Short final."\n\n'
      + 'id: 5\nevent: complete\ndata: {"content":"Short final."}\n\n'));
    secondStream.close();
    await resumed;
    expect(completed).toEqual(['<thinking>Part one. Part two.</thinking>\n\nShort final.']);
  });

  describe('workflow teams', () => {
    const team = { name: 'review', version: 2, lead: 'lead',
      participants: [
        { id: 'lead', role: 'planner', model: 'custom/lead-model', capabilities: ['plan'], delegatesTo: ['worker'] },
        { id: 'worker', role: 'implementer', model: 'custom/worker-model', capabilities: [] }],
      routing: { implement: 'worker' }, gates: { implementationRequires: 'design', approved: [] as string[] },
      maxConcurrentWorkers: 1 };
    const sse = (name: string, data: unknown) => `event: ${name}\ndata: ${JSON.stringify(data)}\n\n`;

    afterEach(() => {
      for (let index = sessionStorage.length - 1; index >= 0; index--) {
        const key = sessionStorage.key(index);
        if (key?.startsWith('kompile-workflow-team:')) sessionStorage.removeItem(key);
      }
    });

    it('keeps the team a session event reports for the tab and forgets it when a later run has none', async () => {
      const session = service.createSession('team');
      const { fetchSpy, emit, finish } = openRun(session, 'first');
      emit('harness_session', { session_id: 'web-team', provider: 'custom', model: 'lead-model', workflow: team });
      await finish('planned');
      expect(service.getWorkflowTeam(session.id)).toEqual(team);
      (service as any).workflowTeams.clear(); // a reload: only the tab's storage remains
      expect(service.getWorkflowTeam(session.id)).toEqual(team);
      expect(service.getWorkflowTeam('another-session')).toBeNull();

      fetchSpy.and.resolveTo(new Response(new TextEncoder().encode(
        sse('harness_session', { session_id: 'web-team', provider: 'custom', model: 'lead-model' })
        + sse('complete', { content: 'plain' })), { status: 200 }));
      await service.sendMessage(session, 'second', { name: 'coder', displayName: 'Coder' } as AgentProvider);
      expect(service.getWorkflowTeam(session.id)).toBeNull();
      (service as any).workflowTeams.clear();
      expect(service.getWorkflowTeam(session.id)).toBeNull();
    });

    it('approves a gate through the live run and keeps the approvals it reports', async () => {
      const session = service.createSession('live-gate');
      const { fetchSpy, emit, finish } = openRun(session, 'first');
      emit('start', { processId: 'harness-gate' });
      emit('harness_session', { session_id: 'web-gate', workflow: team });
      emit('activity', { backgroundable: false, turnActive: true, processes: [], tasks: [] });
      await settle();
      fetchSpy.and.resolveTo(new Response(JSON.stringify({ accepted: true }), { status: 202 }));
      const approval = service.approveWorkflowGate(session.id, ' design ');
      const [url, init] = fetchSpy.calls.mostRecent().args;
      expect(String(url)).toContain('/agents/chat/control/harness-gate');
      const frame = JSON.parse(String((init as RequestInit).body));
      expect(frame).toEqual(jasmine.objectContaining({ action: 'workflow_approve', text: 'design' }));
      const approved = "Approved gate 'design' for workflow 'review'.";
      emit('control', { requestId: frame.requestId, action: 'workflow_approve', ok: true, message: approved,
        gate: 'design', approved: ['design'] });
      expect(await approval).toEqual({ ok: true, message: approved });
      expect(service.getWorkflowTeam(session.id)?.gates.approved).toEqual(['design']);
      expect(service.liveInputHistory).toEqual([]);

      fetchSpy.and.resolveTo(new Response(JSON.stringify({ accepted: true }), { status: 202 }));
      const next = service.approveWorkflowGate(session.id);
      const nextFrame = JSON.parse(String((fetchSpy.calls.mostRecent().args[1] as RequestInit).body));
      expect('text' in nextFrame).toBeFalse(); // no gate: the one that blocks next
      const done = "Every gate of workflow 'review' is already approved.";
      emit('control', { requestId: nextFrame.requestId, action: 'workflow_approve', ok: false, message: done });
      expect(await next).toEqual({ ok: false, message: done });
      expect(service.getWorkflowTeam(session.id)?.gates.approved).toEqual(['design']);
      await finish('done');
    });

    it('approves a gate between runs through the chat API and shows why one is refused', async () => {
      const session = service.createSession('rest-gate');
      const { fetchSpy, emit, finish } = openRun(session, 'first');
      emit('harness_session', { session_id: 'web-rest', workflow: team });
      await finish('planned');
      const approved = "Approved gate 'design' for workflow 'review'.";
      fetchSpy.and.resolveTo(new Response(JSON.stringify({ ok: true, message: approved, workflow: 'review',
        gate: 'design', approved: ['design'] }), { status: 200 }));
      expect(await service.approveWorkflowGate(session.id, 'design', '/work/project')).toEqual({ ok: true, message: approved });
      const [url, init] = fetchSpy.calls.mostRecent().args;
      expect(String(url)).toContain('/agents/chat/workflow/approve');
      expect(JSON.parse(String((init as RequestInit).body)))
        .toEqual({ sessionId: session.id, workingDirectory: '/work/project', gate: 'design' });
      expect(service.getWorkflowTeam(session.id)?.gates.approved).toEqual(['design']);

      const busy = 'A chat run is in progress; approve the gate from its live controls, or again when it ends.';
      fetchSpy.and.resolveTo(new Response(JSON.stringify({ ok: false, message: busy }), { status: 409 }));
      expect(await service.approveWorkflowGate(session.id)).toEqual({ ok: false, message: busy });
      expect(JSON.parse(String((fetchSpy.calls.mostRecent().args[1] as RequestInit).body))).toEqual({ sessionId: session.id });
      fetchSpy.and.resolveTo(new Response('<html>unavailable</html>', { status: 503 }));
      expect(await service.approveWorkflowGate(session.id)).toEqual({ ok: false, message: 'Gate approval failed (HTTP 503)' });
      expect(service.getWorkflowTeam(session.id)?.gates.approved).toEqual(['design']);
    });

    it('approves a gate of another session through the chat API, never through the live run', async () => {
      const shown = service.createSession('shown');
      const live = service.createSession('live');
      const { fetchSpy, emit, finish } = openRun(live, 'first');
      emit('start', { processId: 'harness-live' });
      emit('harness_session', { session_id: 'web-live', workflow: team });
      emit('activity', { backgroundable: false, turnActive: true, processes: [], tasks: [] });
      await settle();
      fetchSpy.and.resolveTo(new Response(JSON.stringify({ ok: true, message: 'Approved', gate: 'design', approved: ['design'] }),
        { status: 200 }));
      expect(await service.approveWorkflowGate(shown.id, 'design')).toEqual({ ok: true, message: 'Approved' });
      const [url, init] = fetchSpy.calls.mostRecent().args;
      expect(String(url)).toContain('/agents/chat/workflow/approve');
      expect(JSON.parse(String((init as RequestInit).body))).toEqual({ sessionId: shown.id, gate: 'design' });
      expect(service.getWorkflowTeam(live.id)?.gates.approved).toEqual([]);
      await finish('done');
    });

    it('emits live runtime status updates and clears them when ready or output begins', async () => {
      const session = service.createSession('local-status');
      const observed: Array<string | null> = [];
      const sub = service.getRunStatus().subscribe(status => observed.push(status ? `${status.phase}:${status.message}` : null));
      const { emit, finish } = openRun(session, 'hello');
      emit('start', { processId: 'harness-local-1' });
      emit('status', { phase: 'loading_model', message: 'Loading Qwen3-4B from disk...', model: 'Qwen3-4B', detail: 'Loading weights', elapsedMs: 1200 });
      await settle();
      expect(service.runStatus?.phase).toBe('loading_model');
      expect(service.runStatus?.detail).toBe('Loading weights');
      expect(service.runStatus?.elapsedMs).toBe(1200);

      emit('status', { phase: 'ready', message: 'Model Qwen3-4B loaded' });
      await settle();
      expect(service.runStatus).toBeNull();

      emit('status', { phase: 'generating', message: 'Generating response...' });
      await settle();
      expect(service.runStatus?.phase).toBe('generating');

      emit('chunk', 'Hello!');
      await settle();
      expect(service.runStatus).toBeNull();
      expect(observed).toContain('loading_model:Loading Qwen3-4B from disk...');
      expect(observed).toContain('generating:Generating response...');
      await finish('Hello!');
      sub.unsubscribe();
    });

    it('propagates hasMoreOutput and merged content when turn_complete precedes complete', async () => {
      const session = service.createSession('continue-harness');
      const completions: any[] = [];
      const sub = service.getStreamingComplete().subscribe(msg => completions.push(msg));
      spyOn(window, 'fetch').and.resolveTo(new Response(new TextEncoder().encode(
        sse('start', { processId: 'harness-cont-1' })
        + sse('turn_started', { turnId: 1, source: 'initial', text: 'translate 60 paragraphs' })
        + sse('thinking', 'Planning translation...')
        + sse('chunk', 'Part 1')
        + sse('turn_complete', { turnId: 1, text: 'Part 1' })
        + sse('complete', { content: 'Part 1 and Part 2 merged', hasMoreOutput: true })
      ), { status: 200 }));
      await service.sendMessage(session, 'translate 60 paragraphs', { name: 'coder', displayName: 'Coder' } as AgentProvider);
      sub.unsubscribe();

      expect(completions.length).toBe(1);
      const last = completions[0];
      expect(last.hasMoreOutput).toBeTrue();
      expect(last.content).toContain('<thinking>Planning translation...</thinking>');
      expect(last.content).toContain('Part 1 and Part 2 merged');
    });

    it('restores only a well-formed team from the tab storage', () => {
      const store = (sessionId: string, value: string) => sessionStorage.setItem('kompile-workflow-team:' + sessionId, value);
      store('kept', JSON.stringify(team));
      store('no-approvals', JSON.stringify({ ...team, gates: { implementationRequires: 'design' } }));
      store('unnamed-participant', JSON.stringify({ ...team, participants: [{ role: 'planner' }] }));
      store('not-json', '{');
      expect(service.getWorkflowTeam('kept')).toEqual(team);
      expect(service.getWorkflowTeam('no-approvals')).toBeNull();
      expect(service.getWorkflowTeam('unnamed-participant')).toBeNull();
      expect(service.getWorkflowTeam('not-json')).toBeNull();
    });

    it('bounds in-memory workflowTeams and finishedRuns maps across many sessions', () => {
      for (let i = 0; i < 90; i++) {
        (service as any).rememberWorkflowTeam(`bounded-sess-${i}`, team);
        (service as any).browserSessionId = `bounded-sess-${i}`;
        (service as any).currentProcessId = `harness-run-${i}`;
        (service as any).markRunFinished();
      }
      expect((service as any).workflowTeams.size).toBeLessThanOrEqual(64);
      expect((service as any).finishedRuns.size).toBeLessThanOrEqual(64);
      expect((service as any).workflowTeams.has('bounded-sess-89')).toBeTrue();
      expect((service as any).finishedRuns.get('bounded-sess-89')).toBe('harness-run-89');
      expect((service as any).workflowTeams.has('bounded-sess-0')).toBeFalse();
      for (let i = 0; i < 90; i++) {
        sessionStorage.removeItem(`kompile-workflow-team:bounded-sess-${i}`);
        localStorage.removeItem(`kompile-finished-run:bounded-sess-${i}`);
      }
    });
  });

  describe('session insights', () => {
    let http: HttpTestingController;
    const insightsRead = (request: { url: string }) => request.url.endsWith('/agents/chat/session-insights');

    beforeEach(() => http = TestBed.inject(HttpTestingController));
    afterEach(() => http.verify());

    it('reads the session\'s insights for its project, outside the global error snackbar', () => {
      let answer: SessionInsightsSnapshot | undefined;
      service.getSessionInsights('web-1', '/work/project').subscribe(value => answer = value);
      const request = http.expectOne(insightsRead);
      expect(request.request.method).toBe('GET');
      expect(request.request.params.get('sessionId')).toBe('web-1');
      expect(request.request.params.get('workingDirectory')).toBe('/work/project');
      // The drawer polls and shows a failed read itself; a snackbar per poll would repeat it.
      expect(request.request.context.get(SKIP_ERROR_SNACKBAR)).toBeTrue();
      request.flush({ menu: 'insights', available: true, sessionId: 'web-1', lines: ['Judge: no flags'] });
      expect(answer?.lines).toEqual(['Judge: no flags']);
    });

    it('sends only the session and directory it was given', () => {
      service.getSessionInsights().subscribe();
      const request = http.expectOne(insightsRead);
      expect(request.request.params.keys()).toEqual([]);
      request.flush({ menu: 'insights', available: false, status: 'Session insights need the chat session id' });
    });
  });

  describe('timeline follow', () => {
    class FakeEventSource {
      static last: FakeEventSource;
      readonly listeners: { [type: string]: (event: MessageEvent) => void } = {};
      onerror: (() => void) | null = null;
      closed = 0;
      constructor(readonly url: string) { FakeEventSource.last = this; }
      addEventListener(type: string, listener: (event: MessageEvent) => void) { this.listeners[type] = listener; }
      close() { this.closed++; }
      emit(type: string, data: string) { this.listeners[type]({ data } as MessageEvent); }
    }
    let original: typeof EventSource;
    beforeEach(() => {
      original = window.EventSource;
      (window as any).EventSource = FakeEventSource;
    });
    afterEach(() => (window as any).EventSource = original);

    it('relays each journal page, then the end, and closes the stream at the end', () => {
      const events: TimelineFollowEvent[] = [];
      let completed = false;
      service.followTimeline('web 1', '/work/project').subscribe({
        next: event => events.push(event), complete: () => completed = true });
      const source = FakeEventSource.last;
      expect(source.url).toContain('/agents/chat/timeline/stream?');
      const params = new URLSearchParams(source.url.substring(source.url.indexOf('?') + 1));
      expect(params.get('sessionId')).toBe('web 1');
      expect(params.get('workingDirectory')).toBe('/work/project');

      source.emit('timeline', JSON.stringify({ type: 'timeline', text: 'Timeline page 1', at: '2026-11-25T10:00:00Z' }));
      source.emit('timeline', 'not json');
      source.emit('timeline_end', JSON.stringify({ type: 'timeline_end', reason: 'Follow stopped.' }));
      expect(events).toEqual([
        { type: 'timeline', text: 'Timeline page 1', reason: undefined, at: '2026-11-25T10:00:00Z' },
        { type: 'timeline_end', text: undefined, reason: 'Follow stopped.', at: undefined }]);
      expect(completed).toBeTrue();
      expect(source.closed).toBeGreaterThan(0);
    });

    it('errors on a dropped stream instead of reconnecting, and unsubscribing closes it', () => {
      let failure: Error | undefined;
      service.followTimeline('web-1').subscribe({ error: error => failure = error });
      const dropped = FakeEventSource.last;
      expect(dropped.url).not.toContain('workingDirectory');
      dropped.onerror!();
      expect(failure?.message).toBe('Timeline follow disconnected');
      expect(dropped.closed).toBeGreaterThan(0);
      expect(FakeEventSource.last).toBe(dropped);

      const subscription = service.followTimeline('web-1').subscribe();
      const open = FakeEventSource.last;
      expect(open.closed).toBe(0);
      subscription.unsubscribe();
      expect(open.closed).toBe(1);
    });
  });

  describe('insights page', () => {
    let http: HttpTestingController;
    const settings = {
      defaultWindowDays: 7, maxRows: 10, maxExamples: 5, maxSessions: 200, maxBytesPerFile: 4194304,
      maxToolIndexBytes: 268435456, sparklineBuckets: 14, sessionPanel: true
    };
    const view: InsightsSettingsView = { file: '/home/u/.kompile/config/insights.json', settings, defaults: settings };

    beforeEach(() => http = TestBed.inject(HttpTestingController));
    afterEach(() => http.verify());

    it('reads one topic\'s report with its question and project, outside the global error snackbar', () => {
      let answer: InsightsTopicReport | undefined;
      service.getInsightsReport('judge', 'flags for bash', '/work/project').subscribe(value => answer = value);
      const request = http.expectOne(r => r.url.endsWith('/agents/chat/insights'));
      expect(request.request.method).toBe('GET');
      expect(request.request.params.get('topic')).toBe('judge');
      expect(request.request.params.get('question')).toBe('flags for bash');
      expect(request.request.params.get('workingDirectory')).toBe('/work/project');
      expect(request.request.context.get(SKIP_ERROR_SNACKBAR)).toBeTrue();
      request.flush({ menu: 'insights', topic: 'judge', available: true, headline: 'Judge, last 7 days: no verdicts' });
      expect(answer?.headline).toBe('Judge, last 7 days: no verdicts');
    });

    it('asks for the overview by naming no topic', () => {
      service.getInsightsReport().subscribe();
      const request = http.expectOne(r => r.url.endsWith('/agents/chat/insights'));
      expect(request.request.params.keys()).toEqual([]);
      request.flush({ menu: 'insights', topic: 'overview', available: true });
    });

    it('reads and saves insights.json, sending only the changed settings', () => {
      let read: InsightsSettingsView | undefined;
      service.getInsightsSettings().subscribe(value => read = value);
      const get = http.expectOne(r => r.url.endsWith('/agents/chat/insights/config'));
      expect(get.request.method).toBe('GET');
      expect(get.request.context.get(SKIP_ERROR_SNACKBAR)).toBeTrue();
      get.flush(view);
      expect(read?.file).toBe(view.file);

      let saved: InsightsSettingsView | undefined;
      service.saveInsightsSettings({ maxRows: 20 }).subscribe(value => saved = value);
      const put = http.expectOne(r => r.url.endsWith('/agents/chat/insights/config'));
      expect(put.request.method).toBe('PUT');
      expect(put.request.body).toEqual({ maxRows: 20 });
      // The page shows a rejected value next to the form; a snackbar would repeat it.
      expect(put.request.context.get(SKIP_ERROR_SNACKBAR)).toBeTrue();
      put.flush({ ...view, settings: { ...settings, maxRows: 20 } });
      expect(saved?.settings.maxRows).toBe(20);
    });
  });

  describe('multi-client chat control lease', () => {
    it('acquires, transfers, releases leases and emits live SSE lease events', async () => {
      const updates: any[] = [];
      const sub = service.getLeaseChanges().subscribe(v => updates.push(v));
      const fetchSpy = spyOn(window, 'fetch').and.callFake(async (url: RequestInfo | URL, init?: RequestInit) => {
        const u = String(url);
        if (u.includes('/agents/chat/lease/acquire')) {
          return new Response(JSON.stringify({
            sessionId: 'chat-1',
            workingDirectory: '/proj',
            hasControl: false,
            ownedByOther: true,
            ownerClientId: 'other-client',
            ownerLabel: 'Chrome · macOS',
            epoch: 1
          }), { status: 200, headers: { 'Content-Type': 'application/json' } });
        }
        if (u.includes('/agents/chat/lease/transfer')) {
          const headers = (init?.headers || {}) as Record<string, string>;
          expect(headers['X-Kompile-Client-Id']).toBe(service.clientId);
          return new Response(JSON.stringify({
            sessionId: 'chat-1',
            workingDirectory: '/proj',
            hasControl: true,
            ownedByOther: false,
            ownerClientId: service.clientId,
            ownerLabel: service.clientLabel,
            epoch: 2
          }), { status: 200, headers: { 'Content-Type': 'application/json' } });
        }
        return new Response(JSON.stringify({ released: true }), { status: 200, headers: { 'Content-Type': 'application/json' } });
      });

      const acquired = await service.acquireChatLease('chat-1', '/proj');
      expect(acquired?.ownedByOther).toBeTrue();
      expect(acquired?.hasControl).toBeFalse();
      expect(acquired?.ownerLabel).toBe('Chrome · macOS');

      const transferred = await service.transferChatLease('chat-1', '/proj');
      expect(transferred?.hasControl).toBeTrue();
      expect(transferred?.ownedByOther).toBeFalse();
      expect(transferred?.epoch).toBe(2);

      service.releaseChatLease('chat-1', '/proj', false);
      expect(fetchSpy.calls.all().some(c => String(c.args[0]).includes('/agents/chat/lease/release'))).toBeTrue();
      expect(updates.length).toBe(2);
      sub.unsubscribe();
    });

    it('emits lease state when /stream returns 409 chat_locked', async () => {
      const updates: any[] = [];
      const sub = service.getLeaseChanges().subscribe(v => updates.push(v));
      spyOn(window, 'fetch').and.resolveTo(new Response(JSON.stringify({
        error: 'chat_locked',
        message: 'Another window currently controls this chat.',
        lease: {
          sessionId: 'chat-locked',
          ownerClientId: 'other-tab',
          ownerLabel: 'Firefox · Linux',
          epoch: 4
        }
      }), { status: 409, headers: { 'Content-Type': 'application/json' } }));

      const session = service.createSession('Locked');
      session.id = 'chat-locked';
      await service.sendMessage(session, 'hello', { name: 'coder', displayName: 'Coder', description: '', capabilities: [] } as any, {
        sessionId: 'chat-locked',
        workingDirectory: '/proj'
      });

      expect(updates.length).toBe(1);
      expect(updates[0].ownedByOther).toBeTrue();
      expect(updates[0].ownerClientId).toBe('other-tab');
      expect(updates[0].epoch).toBe(4);
      sub.unsubscribe();
    });
  });
});

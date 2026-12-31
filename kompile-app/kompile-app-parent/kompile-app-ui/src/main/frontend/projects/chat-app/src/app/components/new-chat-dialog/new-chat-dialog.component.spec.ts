import { Component, EventEmitter, Input, Output } from '@angular/core';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { HttpClientTestingModule, HttpTestingController } from '@angular/common/http/testing';
import { MAT_DIALOG_DATA, MatDialogRef } from '@angular/material/dialog';
import { NoopAnimationsModule } from '@angular/platform-browser/animations';
import { NewChatDialogComponent, ChatSetupCatalog } from './new-chat-dialog.component';
import { CliTerminalConsoleComponent, CliTerminalLaunchRequest, CliTerminalView } from '../cli-terminal-console/cli-terminal-console.component';

@Component({selector: 'app-cli-terminal-console', standalone: true, template: '<p>Complete CLI wizard</p>'})
class TerminalStub {
  @Input() workingDirectory = '';
  @Input() visible = true;
  @Input() launchRequest?: CliTerminalLaunchRequest | null;
  @Output() commandExited = new EventEmitter<CliTerminalView>();
}

describe('NewChatDialogComponent', () => {
  let fixture: ComponentFixture<NewChatDialogComponent>;
  let http: HttpTestingController;
  let dialog: {close: jasmine.Spy; disableClose: boolean};
  const catalog = (): ChatSetupCatalog => ({available: true,
    defaults: {mode: 'standard', runtime: 'direct', vendor: 'openai', authMethod: 'api-key', authenticationScope: 'session', model: 'model-new', saveScope: 'session'},
    profiles: [{name: 'native', label: 'Native profile', mode: 'passthrough'}],
    modes: [{id: 'standard', label: 'Standard Chat — from the CLI'}, {id: 'passthrough', label: 'Passthrough — from the CLI'},
      {id: 'workflow', label: 'Workflow'}, {id: 'resume', label: 'Resume'}, {id: 'resume-all', label: 'Resume All'}],
    runtimes: [{id: 'direct', label: 'Direct model provider — cloud API'}, {id: 'external-local', label: 'External local'}],
    webSupported: true,
    leadModes: [{id: 'standard', label: 'A model in Kompile chat — from the CLI'}, {id: 'passthrough', label: 'A CLI agent — from the CLI'}],
    passthroughStyles: [{managed: true, label: 'Kompile managed — from the CLI'}, {managed: false, label: 'Direct — from the CLI'}],
    frameworks: [{id: 'opencode', label: 'OpenCode', available: true, webSupported: true}, {id: 'dsh', label: 'DeepSeek Harness', available: true, webSupported: false}],
    vendors: [{id: 'openai', label: 'OpenAI', authMethods: [{id: 'api-key', label: 'API key', acceptsKey: true}]},
      {id: 'custom', label: 'OpenAI-compatible endpoint', endpointRequired: true, authMethods: [{id: 'none', label: 'No authentication'}]}],
    credentials: [{name: 'work', label: 'Work account'}], models: [{id: 'model-new', label: 'Discovered live model'}],
    thinkingOptions: [{value: 'high', label: 'high'}], workflows: [{name: 'review-team', label: 'Review team'}],
    judgeProfiles: [{name: 'strict', label: 'Strict judge', provider: 'openai', model: 'judge-model'}],
    fastModeSupported: true, ultracodeSupported: false});
  beforeEach(async () => {
    dialog = {close: jasmine.createSpy('close'), disableClose: false};
    await TestBed.configureTestingModule({imports: [NewChatDialogComponent, HttpClientTestingModule, NoopAnimationsModule],
      providers: [{provide: MAT_DIALOG_DATA, useValue: {url: '/workspace/projects/p1', workingDirectory: '/project', name: 'Chat 2'}},
        {provide: MatDialogRef, useValue: dialog}]}).overrideComponent(NewChatDialogComponent, {
          remove: {imports: [CliTerminalConsoleComponent]}, add: {imports: [TerminalStub]}
        }).compileComponents();
    fixture = TestBed.createComponent(NewChatDialogComponent); http = TestBed.inject(HttpTestingController);
    fixture.detectChanges(); http.expectOne('/workspace/projects/p1/chat-setup/options').flush(catalog()); fixture.detectChanges();
  });
  afterEach(() => {fixture.destroy(); http.verify();});
  it('renders dynamic models, accounts, thinking and judge defaults in an additive setup form', () => {
    const text = fixture.nativeElement.textContent;
    for (const label of ['Discovered live model', 'Work account', 'high', 'Strict judge', 'Runtime', 'Configuration save scope', 'Ultracode']) expect(text).toContain(label);
    expect(fixture.componentInstance.selection.model).toBe('model-new');
  });
  it('submits every selected browser option and pins a returned chat without closing on validation errors', () => {
    const c = fixture.componentInstance;
    c.selection = {...c.selection, thinking: 'high', credentialName: 'work', apiKey: 'secret', fastMode: true, saveProfile: 'saved', replaceProfile: true};
    c.judges['openai'] = 'strict'; c.create(); c.create();
    const request = http.expectOne('/workspace/projects/p1/chat-setup/create');
    expect(request.request.body.selection).toEqual(jasmine.objectContaining({model: 'model-new', thinking: 'high', credentialName: 'work', apiKey: 'secret', fastMode: true,
      saveProfile: 'saved', replaceProfile: true, judges: [{action: 'activate', provider: 'openai', profile: 'strict'}]}));
    expect(dialog.disableClose).toBeTrue();
    request.flush({message: 'Invalid credential'}, {status: 400, statusText: 'Bad request'});
    expect(dialog.close).not.toHaveBeenCalled(); expect(dialog.disableClose).toBeFalse(); expect(c.error).toBe('Invalid credential');
    c.create(); http.expectOne('/workspace/projects/p1/chat-setup/create').flush({id: 'created', name: 'Chat 2'});
    expect(dialog.close).toHaveBeenCalledWith({chat: {id: 'created', name: 'Chat 2'}}); expect(c.selection.apiKey).toBeUndefined();
  });
  it('never sends typed secrets in discovery and preserves profile capture options across refreshes', () => {
    const c = fixture.componentInstance;
    c.selection.apiKey = 'private'; c.selection.saveProfile = 'keep'; c.selection.replaceProfile = true;
    c.reload(); const first = http.expectOne('/workspace/projects/p1/chat-setup/options');
    expect(first.request.body.selection.apiKey).toBeUndefined(); c.reload();
    expect(first.cancelled).toBeTrue(); const second = http.expectOne('/workspace/projects/p1/chat-setup/options'); second.flush(catalog());
    expect(c.selection.apiKey).toBe('private'); expect(c.selection.saveProfile).toBe('keep'); expect(c.selection.replaceProfile).toBeTrue();
  });
  it('clears incompatible vendor secrets and generation selections before dynamic discovery', () => {
    const c = fixture.componentInstance;
    c.selection.apiKey = 'old-key'; c.selection.thinking = 'high'; c.selection.model = 'old-model'; c.selection.fastMode = true;
    c.selection.vendor = 'new-vendor'; c.change('vendor');
    const request = http.expectOne('/workspace/projects/p1/chat-setup/options');
    expect(request.request.body.selection.apiKey).toBeUndefined(); expect(request.request.body.selection.model).toBeUndefined();
    request.flush({...catalog(), defaults: {...catalog().defaults, vendor: 'new-vendor'}, fastModeSupported: false});
    expect(c.selection.apiKey).toBeUndefined(); expect(c.selection.fastMode).toBeFalse();
  });
  it('exposes the real complete wizard inside the modal for terminal-only destination or CLI resume wizard fallback', () => {
    const c = fixture.componentInstance;
    c.destination = 'terminal'; c.create(); fixture.detectChanges();
    expect(c.fullWizard).toBeTrue(); expect(fixture.nativeElement.textContent).toContain('Hugging Face');
    const terminal = fixture.debugElement.children; expect(terminal).toBeTruthy();
    http.expectNone('/workspace/projects/p1/chat-setup/create'); c.close(); expect(dialog.close).toHaveBeenCalledWith({refresh: true});
  });
  it('renders the CLI-provided mode and runtime menus instead of a browser copy', () => {
    const text = fixture.nativeElement.textContent;
    for (const label of ['Standard Chat — from the CLI', 'Passthrough — from the CLI', 'Direct model provider — cloud API', 'Model (1 discovered live)']) expect(text).toContain(label);
  });
  it('offers models only from the live list, never a free-text model or endpoint field the vendor does not need', () => {
    const c = fixture.componentInstance; const element: HTMLElement = fixture.nativeElement;
    expect(element.querySelector('input[name="model"]')).toBeNull();
    expect(element.querySelector('input[name="baseUrl"]')).toBeNull();
    expect(element.querySelector('input[name="apiKey"]')).not.toBeNull();
    const options = Array.from(element.querySelectorAll('select[name="modelChoice"] option')).map(o => o.textContent!.trim());
    expect(options).toEqual(['Choose a discovered model', 'Discovered live model']);
    c.selection.vendor = 'custom'; c.change('vendor');
    http.expectOne('/workspace/projects/p1/chat-setup/options').flush({...catalog(),
      defaults: {...catalog().defaults, vendor: 'custom', authMethod: 'none', model: 'saved-model'}, models: []});
    fixture.detectChanges();
    expect(element.querySelector('input[name="baseUrl"]')).not.toBeNull();
    expect(element.querySelector('input[name="apiKey"]')).toBeNull();
    expect(element.textContent).toContain('saved-model (saved; not in the live list)');
  });
  it('renders the CLI wizard lead and passthrough-style menus', () => {
    const c = fixture.componentInstance;
    c.selection.mode = 'workflow'; c.selection.leadMode = 'passthrough'; c.change('mode');
    http.expectOne('/workspace/projects/p1/chat-setup/options').flush({...catalog(), defaults: {mode: 'workflow', leadMode: 'passthrough', passthroughManaged: true}});
    fixture.detectChanges();
    const text = fixture.nativeElement.textContent;
    for (const label of ['A model in Kompile chat — from the CLI', 'A CLI agent — from the CLI', 'Kompile managed — from the CLI', 'Direct — from the CLI']) expect(text).toContain(label);
  });
  it('routes to the complete wizard exactly when the CLI says the discovered route cannot run in a browser', () => {
    const c = fixture.componentInstance;
    expect(c.terminalRequired).toBeFalse();
    c.selection.mode = 'passthrough'; c.change('mode');
    http.expectOne('/workspace/projects/p1/chat-setup/options').flush({...catalog(), webSupported: false,
      defaults: {mode: 'passthrough', passthroughManaged: true, passthroughAgent: 'dsh'}});
    fixture.detectChanges();
    expect(c.terminalRequired).toBeTrue(); expect(fixture.nativeElement.textContent).toContain('DeepSeek Harness (terminal only)');
    c.create(); expect(c.fullWizard).toBeTrue(); http.expectNone('/workspace/projects/p1/chat-setup/create');
  });
  it('keeps native saved profiles on their native mode and discovers overrides', () => {
    const c = fixture.componentInstance; c.selection.profile = 'native'; c.change('profile');
    const request = http.expectOne('/workspace/projects/p1/chat-setup/options'); expect(request.request.body.selection.mode).toBe('passthrough');
    request.flush({...catalog(), defaults: {mode: 'passthrough', passthroughManaged: true, passthroughAgent: 'opencode'}});
    expect(c.nativeMode).toBeTrue(); expect(c.selection.passthroughAgent).toBe('opencode');
  });
  it('switches model thinking options locally without re-querying setup options when precomputed', () => {
    const c = fixture.componentInstance;
    c.catalog = {
      ...catalog(),
      models: [
        {id: 'model-a', label: 'Model A', thinkingOptions: [{value: 'high', label: 'High'}], fastModeSupported: true},
        {id: 'model-b', label: 'Model B', thinkingOptions: [{value: 'low', label: 'Low'}], fastModeSupported: false}
      ]
    };
    c.selection.model = 'model-b';
    c.selection.thinking = 'high';
    c.selection.fastMode = true;
    c.change('model');
    http.expectNone('/workspace/projects/p1/chat-setup/options');
    expect(c.catalog.thinkingOptions).toEqual([{value: 'low', label: 'Low'}]);
    expect(c.catalog.fastModeSupported).toBeFalse();
    expect(c.selection.fastMode).toBeFalse();
    expect(c.selection.thinking).toBeUndefined();
  });
  it('sends refresh=true only when explicit refresh is requested', () => {
    const c = fixture.componentInstance;
    c.reload(true);
    const request = http.expectOne('/workspace/projects/p1/chat-setup/options');
    expect(request.request.body.refresh).toBeTrue();
    request.flush(catalog());
  });
  it('loads and resumes a previous conversation directly from the browser under New Chat', () => {
    const c = fixture.componentInstance;
    const now = Date.now();
    c.openResumeTab();
    const listReq = http.expectOne('/workspace/resumable?scope=project&projectId=p1');
    listReq.flush({
      sources: [{ source: 'kompile', name: 'Kompile' }, { source: 'codex', name: 'Codex' }],
      warnings: [],
      totalMatching: 2,
      sessions: [
        {
          sessionId: 'cli-1', source: 'kompile', sourceDisplayName: 'Kompile',
          title: 'Fix CUDA attention', model: 'claude-sonnet', workingDirectory: '/projects/one',
          projectId: 'p1', projectName: 'one', messageCount: 6, lastModifiedMillis: now - 60_000, active: false
        },
        {
          sessionId: 'codex-2', source: 'codex', sourceDisplayName: 'Codex',
          title: 'Refactor router', model: 'gpt-5.4', workingDirectory: '/projects/one',
          projectId: 'p1', projectName: 'one', messageCount: 4, lastModifiedMillis: now - 120_000, active: false
        }
      ]
    });
    fixture.detectChanges();
    expect(c.terminalRequired).toBeFalse();
    expect(c.filteredResumableChats.length).toBe(2);

    // Client-side search filters immediately without hitting backend.
    c.resumeQuery = 'router';
    fixture.detectChanges();
    expect(c.filteredResumableChats.map(s => s.sessionId)).toEqual(['codex-2']);

    // Selecting and submitting posts to /workspace/resume and closes with {resumed}.
    c.toggleResumeItem(c.filteredResumableChats[0]);
    expect(c.canResume).toBeTrue();
    c.create();
    const resumeReq = http.expectOne('/workspace/resume');
    expect(resumeReq.request.method).toBe('POST');
    expect(resumeReq.request.body).toEqual({
      sessions: [{ source: 'codex', sessionId: 'codex-2', projectId: 'p1', workingDirectory: '/projects/one' }]
    });
    const resumedEntry = {
      project: { id: 'p1', name: 'one', workingDirectory: '/projects/one', chats: [], available: true },
      chat: { id: 'ref-codex-2', name: 'Refactor router', framework: 'codex', nativeSource: 'codex', nativeSessionId: 'codex-2' },
      source: 'codex',
      sessionId: 'codex-2'
    };
    resumeReq.flush({ resumed: [resumedEntry], errors: [] });
    expect(dialog.close).toHaveBeenCalledWith({ resumed: [resumedEntry] });
  });
  it('supports bulk resume-all with activity time window and multi-select in the browser', () => {
    const c = fixture.componentInstance;
    const now = Date.now();
    c.selection.mode = 'resume-all';
    c.change('mode');
    const listReq = http.expectOne('/workspace/resumable?scope=project&projectId=p1');
    listReq.flush({
      sources: [{ source: 'kompile', name: 'Kompile' }],
      warnings: [],
      totalMatching: 2,
      sessions: [
        {
          sessionId: 'recent-1', source: 'kompile', sourceDisplayName: 'Kompile',
          title: 'Active debug', workingDirectory: '/projects/one',
          projectId: 'p1', projectName: 'one', messageCount: 8, lastModifiedMillis: now - 5 * 60_000, active: false
        },
        {
          sessionId: 'old-2', source: 'kompile', sourceDisplayName: 'Kompile',
          title: 'Yesterday task', workingDirectory: '/projects/one',
          projectId: 'p1', projectName: 'one', messageCount: 3, lastModifiedMillis: now - 6 * 3600_000, active: false
        }
      ]
    });
    fixture.detectChanges();
    // Default 30-minute window for resume-all excludes the 6-hour-old session and auto-selects recent ones.
    expect(c.resumeWindowMinutes).toBe(30);
    expect(c.filteredResumableChats.map(s => s.sessionId)).toEqual(['recent-1']);
    expect(c.selectedResumeTargets.map(s => s.sessionId)).toEqual(['recent-1']);

    // Expanding to All projects re-queries /workspace/resumable?scope=all.
    c.resumeScope = 'all';
    c.onResumeScopeChange();
    const allReq = http.expectOne('/workspace/resumable?scope=all&projectId=p1');
    allReq.flush({
      sources: [{ source: 'kompile', name: 'Kompile' }],
      warnings: [],
      totalMatching: 2,
      sessions: [
        {
          sessionId: 'recent-1', source: 'kompile', sourceDisplayName: 'Kompile',
          title: 'Active debug', workingDirectory: '/projects/one',
          projectId: 'p1', projectName: 'one', messageCount: 8, lastModifiedMillis: now - 5 * 60_000, active: false
        },
        {
          sessionId: 'recent-b', source: 'kompile', sourceDisplayName: 'Kompile',
          title: 'Other repo fix', workingDirectory: '/projects/two',
          projectId: null, projectName: 'two', messageCount: 4, lastModifiedMillis: now - 10 * 60_000, active: false
        }
      ]
    });
    expect(c.selectedResumeTargets.map(s => s.sessionId)).toEqual(['recent-1', 'recent-b']);
    c.create();
    const resumeReq = http.expectOne('/workspace/resume');
    expect(resumeReq.request.body.sessions.length).toBe(2);
    resumeReq.flush({
      resumed: [
        { project: { id: 'p1', name: 'one', workingDirectory: '/projects/one', chats: [], available: true }, chat: { id: 'recent-1', name: 'Active debug' } },
        { project: { id: 'p2', name: 'two', workingDirectory: '/projects/two', chats: [], available: true }, chat: { id: 'recent-b', name: 'Other repo fix' } }
      ],
      errors: []
    });
    expect(dialog.close).toHaveBeenCalledWith(jasmine.objectContaining({ resumed: jasmine.any(Array) }));
  });
});

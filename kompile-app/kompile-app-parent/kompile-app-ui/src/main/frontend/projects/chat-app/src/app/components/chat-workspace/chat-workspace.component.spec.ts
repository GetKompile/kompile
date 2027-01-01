import { Component, Input, Output, EventEmitter, forwardRef } from '@angular/core';
import { ComponentFixture, TestBed, fakeAsync, tick } from '@angular/core/testing';
import { HttpClientTestingModule, HttpTestingController } from '@angular/common/http/testing';
import { CommonModule } from '@angular/common';
import { FormsModule } from '@angular/forms';
import { RouterTestingModule } from '@angular/router/testing';
import { By } from '@angular/platform-browser';
import { responsiveLayout } from '../responsive-layout-test-helper';
import { MatButtonModule } from '@angular/material/button';
import { MatIconModule } from '@angular/material/icon';
import { MatDialog } from '@angular/material/dialog';
import { Subject } from 'rxjs';
import { NewChatDialogComponent, NewChatDialogResult } from '../new-chat-dialog/new-chat-dialog.component';
import { ChatWorkspaceComponent, WorkspaceChatPaneComponent, WorkspaceProject } from './chat-workspace.component';
import { UnifiedChatComponent } from '../unified-chat/unified-chat.component';
import { LocalAgentChatService } from '@shared/services/local-agent-chat.service';
import { AgentService } from '@shared/services/agent.service';
import { MainPanelNavigationService } from '@shared/services/main-panel-navigation.service';
import { ChatActivityIndicatorComponent, ChatActivity, IDLE_CHAT_ACTIVITY } from '../chat-activity-indicator/chat-activity-indicator.component';

@Component({ selector: 'app-unified-chat', standalone: false, template: '',
  // The pane finds its chat view by the real class.
  providers: [{ provide: UnifiedChatComponent, useExisting: forwardRef(() => StubChat) }] })
class StubChat {
  @Input() workingDirectory?: string;
  @Input() workspaceChat?: { id: string; name: string };
  @Input() viewActive = true;
  @Output() workspaceNewChat = new EventEmitter<void>();
  @Output() cliAuthRequested = new EventEmitter<string>();
  /** Like a new workspace chat, which starts loading its transcript while it is first checked. */
  static busyOnInit = false;
  lifecycleBusy = false;
  activityIndicator: ChatActivity = IDLE_CHAT_ACTIVITY;
  ngOnInit(): void {
    if (StubChat.busyOnInit) { this.lifecycleBusy = true; this.activityIndicator = { active: true, label: 'Loading', tone: 'work' }; }
  }
  refreshWorkspaceTranscript(): void { }
  refreshModelCatalog(): void { }
}

@Component({ selector: 'app-cli-terminal-console', standalone: false, template: '' })
class StubTerminal {
  @Input() workingDirectory = '';
  @Input() visible = true;
  @Input() launchRequest?: unknown;
  @Output() hidden = new EventEmitter<void>();
  @Output() commandExited = new EventEmitter<unknown>();
}

describe('Chat workspace', () => {
  let fixture: ComponentFixture<ChatWorkspaceComponent>;
  let http: HttpTestingController;
  let projects: WorkspaceProject[];
  let closed: Subject<NewChatDialogResult | undefined>;
  let dialogs: jasmine.SpyObj<MatDialog>;
  function clearSavedTabs(): void {
    sessionStorage.clear();
    for (const key of Object.keys(localStorage)) if (key.startsWith('kompile-workspace-open:')) localStorage.removeItem(key);
  }
  beforeEach(async () => {
    clearSavedTabs();
    closed = new Subject();
    dialogs = jasmine.createSpyObj('MatDialog', ['open']);
    dialogs.open.and.returnValue({afterClosed: () => closed.asObservable()} as any);
    await TestBed.configureTestingModule({
      imports: [CommonModule, FormsModule, RouterTestingModule, HttpClientTestingModule, MatButtonModule, MatIconModule, ChatActivityIndicatorComponent],
      declarations: [ChatWorkspaceComponent, WorkspaceChatPaneComponent, StubChat, StubTerminal],
      providers: [{provide: MatDialog, useValue: dialogs}]
    }).compileComponents();
    fixture = TestBed.createComponent(ChatWorkspaceComponent);
    http = TestBed.inject(HttpTestingController);
    projects = [
      { id: 'p1', name: 'One', workingDirectory: '/projects/one', chats: [{ id: 'c1', name: 'First' }] },
      { id: 'p2', name: 'Two', workingDirectory: '/projects/two', chats: [{ id: 'c2', name: 'Second' }] }
    ];
    fixture.detectChanges();
    http.expectOne(r => r.url.endsWith('/agents/chat/workspace')).flush({ enabled: true, projects });
    http.expectOne(r => r.url.endsWith('/workspace/native-sources')).flush([
      { source: 'claude-code', name: 'Claude Code' }, { source: 'codex', name: 'Codex' }
    ]);
    http.expectOne(r => r.url.endsWith('/workspace/peer-sources')).flush([]);
    for (const project of projects) flushVendorRequests(project.id);
    fixture.detectChanges();
  });
  function flushVendorRequests(projectId: string): void {
    for (const source of ['claude-code', 'codex']) {
      const chats = projectId === 'p1' && source === 'claude-code'
        ? [{ sessionId: 'original-claude', title: 'Original Claude', workingDirectory: '/projects/one' }]
        : projectId === 'p2' && source === 'codex'
          ? [{ sessionId: 'original-codex', title: 'Original Codex', workingDirectory: '/projects/two' }] : [];
      http.expectOne(r => r.url.endsWith(`/projects/${projectId}/native-folders/${source}`))
        .flush({ source, name: source, chats });
    }
  }
  afterEach(() => { fixture.destroy(); http.verify(); clearSavedTabs(); });

  it('keeps the inline terminal mounted while hidden and follows the selected folder for new launches', () => {
    const workspace = fixture.componentInstance;
    workspace.open(projects[0], projects[0].chats[0]); fixture.detectChanges();
    const toggle: HTMLButtonElement = fixture.nativeElement.querySelector('.terminal-launcher button');
    toggle.click(); fixture.detectChanges();
    const terminal = fixture.debugElement.query(By.directive(StubTerminal)).componentInstance as StubTerminal;
    expect(terminal.visible).toBeTrue();
    expect(terminal.workingDirectory).toBe('/projects/one');
    workspace.open(projects[1], projects[1].chats[0]); fixture.detectChanges();
    expect(terminal.workingDirectory).toBe('/projects/two');
    terminal.hidden.emit(); fixture.detectChanges();
    expect(terminal.visible).toBeFalse();
    expect(fixture.debugElement.query(By.directive(StubTerminal)).componentInstance).toBe(terminal);
    toggle.click(); fixture.detectChanges();
    expect(terminal.visible).toBeTrue();
    expect(fixture.debugElement.query(By.directive(StubTerminal)).componentInstance).toBe(terminal);
    http.expectNone(r => r.method === 'POST');
  });

  it('refreshes each chat indicator in its sidebar and tab while another pane is selected', fakeAsync(() => {
    const workspace = fixture.componentInstance;
    workspace.open(projects[0], projects[0].chats[0]);
    workspace.open(projects[1], projects[1].chats[0]);
    fixture.detectChanges();
    const views = fixture.debugElement.queryAll(By.directive(StubChat)).map(pane => pane.componentInstance as StubChat);
    views[0].activityIndicator = { active: true, label: 'Running 1 process', tone: 'work' };
    views[1].activityIndicator = { active: true, label: 'Thinking', tone: 'work' };
    workspace.panes.forEach((pane, index) => pane.view = views[index] as any);
    tick(1000);
    fixture.detectChanges();
    const sidebar = Array.from(fixture.nativeElement.querySelectorAll('aside .kompile-folder app-chat-activity-indicator')) as HTMLElement[];
    const tabs = Array.from(fixture.nativeElement.querySelectorAll('nav app-chat-activity-indicator')) as HTMLElement[];
    expect(sidebar.map(badge => badge.textContent!.trim())).toEqual(['Running 1 process', 'Thinking']);
    expect(tabs.map(badge => badge.textContent!.trim())).toEqual(['Running 1 process', 'Thinking']);
    expect(workspace.activeId).toBe('c2');
    expect(views[0].workspaceChat!.name).toBe('First');
    views[0].activityIndicator = IDLE_CHAT_ACTIVITY;
    tick(1000);
    fixture.detectChanges();
    expect(sidebar[0].textContent!.trim()).toBe('Idle');
    expect(sidebar[0].querySelector('.spinner')).toBeNull();
    expect(sidebar[1].querySelector('.spinner')).not.toBeNull();
    fixture.destroy();
  }));

  it('opens and dismisses mobile chats explorer via bottom nav service without destroying a busy chat', () => {
    const workspace = fixture.componentInstance;
    const nav = TestBed.inject(MainPanelNavigationService);
    workspace.open(projects[0], projects[0].chats[0]);
    fixture.detectChanges();
    const pane = fixture.debugElement.query(By.directive(StubChat)).componentInstance as StubChat;
    pane.lifecycleBusy = true;
    nav.toggleMobileChats();
    fixture.detectChanges();
    expect(workspace.foldersOpen).toBeTrue();
    expect(fixture.nativeElement.querySelector('aside').classList.contains('mobile-open')).toBeTrue();
    fixture.nativeElement.querySelector('.workspace').dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }));
    fixture.detectChanges();
    expect(workspace.foldersOpen).toBeFalse();
    expect(nav.mobileChatsOpen).toBeFalse();
    nav.setMobileChatsOpen(true);
    fixture.detectChanges();
    (fixture.nativeElement.querySelector('aside .close-folders') as HTMLButtonElement).click();
    fixture.detectChanges();
    expect(workspace.foldersOpen).toBeFalse();
    expect(fixture.debugElement.query(By.directive(StubChat)).componentInstance).toBe(pane);
    nav.setMobileChatsOpen(true);
    fixture.detectChanges();
    workspace.open(projects[1], projects[1].chats[0]);
    fixture.detectChanges();
    expect(workspace.foldersOpen).toBeFalse();
    expect(nav.mobileChatsOpen).toBeFalse();
  });

  for (const width of [320, 375, 768, 1280]) {
    it(`fits unified left history/tabs on desktop and full-width bottom-driven chats explorer on mobile at ${width}px`, () => {
      const workspace = fixture.componentInstance;
      workspace.open(projects[0], { id: 'long-chat', name: 'A very long chat title '.repeat(12) });
      workspace.open(projects[1], projects[1].chats[0]);
      fixture.detectChanges();
      const layout = responsiveLayout(fixture.nativeElement, width);
      try {
        const aside = layout.root.querySelector('aside') as HTMLElement;
        const toolbar = layout.root.querySelector('.mobile-folder-toolbar') as HTMLElement;
        const main = layout.root.querySelector('main') as HTMLElement;
        const nav = aside.querySelector('nav') as HTMLElement;
        const workspaceEl = layout.root.querySelector('.workspace') as HTMLElement;
        const launcher = layout.root.querySelector('.terminal-launcher') as HTMLElement;
        expect(nav).not.toBeNull();
        // Desktop tools sit below the workspace; on mobile the redundant launcher and top folder toolbar are hidden.
        expect(workspaceEl.nextElementSibling).toBe(launcher);
        expect(layout.view.getComputedStyle(aside).display).toBe(width <= 768 ? 'none' : 'flex');
        expect(layout.view.getComputedStyle(toolbar).display).toBe('none');
        expect(layout.view.getComputedStyle(launcher).display).toBe(width <= 768 ? 'none' : 'flex');
        expect(main.getBoundingClientRect().width).toBeGreaterThan(width <= 768 ? width - 2 : width - 320);
        expect(layout.root.scrollWidth).toBeLessThanOrEqual(width);
        if (width <= 768) {
          aside.classList.add('mobile-open');
          expect(aside.getBoundingClientRect().width).toBeLessThanOrEqual(width);
          expect(layout.view.getComputedStyle(aside).display).toBe('flex');
          const close = aside.querySelector('.close-folders') as HTMLElement;
          expect(close.getBoundingClientRect().height).toBeGreaterThanOrEqual(44);
          expect((nav.querySelector('.close-chat') as HTMLElement).getBoundingClientRect().height).toBeGreaterThanOrEqual(44);
        }
        const longName = nav.querySelector('.tab-name') as HTMLElement;
        expect(longName.scrollWidth).toBeGreaterThan(longName.clientWidth);
      } finally { layout.dispose(); }
    });
  }

  it('filters all project chat titles case-insensitively and clears without changing live panes', fakeAsync(() => {
    const workspace = fixture.componentInstance;
    workspace.open(projects[0], projects[0].chats[0]); fixture.detectChanges();
    const pane = workspace.panes.first;
    const input: HTMLInputElement = fixture.nativeElement.querySelector('#workspace-chat-search');
    const titles = () => Array.from(fixture.nativeElement.querySelectorAll('aside button.chat'))
      .map(button => ((button as HTMLElement).querySelector('.chat-title') || button as HTMLElement).textContent!.trim());
    input.value = '  oRiGiNaL  '; input.dispatchEvent(new Event('input')); tick(); fixture.detectChanges();
    expect(titles()).toEqual(['Original Claude', 'Original Codex']);
    expect(fixture.nativeElement.querySelector('.kompile-folder summary').textContent).toContain('0 / 1');
    expect(fixture.nativeElement.querySelector('.native-folder summary').textContent).toContain('1 / 1');
    input.value = ' FIRST '; input.dispatchEvent(new Event('input')); tick(); fixture.detectChanges();
    expect(titles()).toEqual(['First']);
    input.value = 'absent title'; input.dispatchEvent(new Event('input')); tick(); fixture.detectChanges();
    expect(titles()).toEqual([]);
    expect(fixture.nativeElement.querySelector('aside').textContent).toContain('No matching chat titles.');
    const clear = Array.from(fixture.nativeElement.querySelectorAll('.chat-search button'))[0] as HTMLButtonElement;
    clear.click(); fixture.detectChanges(); tick(); fixture.detectChanges();
    expect(input.value).toBe('');
    expect(titles()).toEqual(['First', 'Original Claude', 'Second', 'Original Codex']);
    expect(workspace.panes.first).toBe(pane);
    expect(workspace.activeId).toBe('c1');
    http.expectNone(r => r.method === 'POST');
  }));

  it('collapses vendors independently by project and preserves choices through refresh and filtering', () => {
    const workspace = fixture.componentInstance;
    workspace.open(projects[0], projects[0].chats[0]); fixture.detectChanges();
    const pane = workspace.panes.first;
    const sections = fixture.nativeElement.querySelectorAll('aside section');
    const claude: HTMLDetailsElement = sections[0].querySelector('.native-folder');
    const kompile: HTMLDetailsElement = sections[0].querySelector('.kompile-folder');
    const collapse = (details: HTMLDetailsElement) => {
      (details.querySelector('summary') as HTMLElement).click();
      details.dispatchEvent(new Event('toggle')); fixture.detectChanges();
      expect(details.open).toBeFalse();
    };
    collapse(claude); collapse(kompile);
    // Empty vendor folders are hidden by default; project 2's non-empty vendors remain open independently.
    expect(sections[0].querySelectorAll('.native-folder').length).toBe(1);
    expect(sections[1].querySelector('.native-folder').open).toBeTrue();
    expect(sections[1].querySelector('.kompile-folder').open).toBeTrue();
    workspace.titleSearch = 'original';
    workspace.projects = workspace.projects.map(project => ({ ...project, chats: [...project.chats] }));
    workspace.nativeFolders['p1'] = workspace.nativeFolders['p1'].map(folder => ({ ...folder }));
    workspace.refreshNativeFolders(workspace.projects[0]); fixture.detectChanges();
    expect(fixture.nativeElement.querySelector('aside section .native-folder')).toBe(claude);
    expect(claude.open).toBeFalse();
    expect(claude.querySelector('summary')!.textContent).toContain('Loading chats');
    flushVendorRequests('p1'); fixture.detectChanges();
    workspace.titleSearch = ''; fixture.detectChanges();
    expect(claude.open).toBeFalse(); expect(kompile.open).toBeFalse();
    (claude.querySelector('summary') as HTMLElement).click();
    claude.dispatchEvent(new Event('toggle')); fixture.detectChanges();
    expect(claude.open).toBeTrue();
    expect(claude.textContent).toContain('Original Claude');
    expect(workspace.panes.first).toBe(pane);
  });

  it('filters arriving vendor titles without hiding loading and error states', () => {
    const workspace = fixture.componentInstance;
    workspace.titleSearch = 'parser';
    workspace.refreshNativeFolders(projects[0]); fixture.detectChanges();
    const section = fixture.nativeElement.querySelector('aside section');
    expect(section.textContent).toContain('Loading Claude Code chats');
    http.expectOne(r => r.url.endsWith('/projects/p1/native-folders/claude-code')).flush({ source: 'claude-code', chats: [
      { sessionId: 'match', title: 'Fix Parser' }, { sessionId: 'not-a-match', title: 'Other chat' }
    ] });
    http.expectOne(r => r.url.endsWith('/projects/p1/native-folders/codex')).flush({ source: 'codex', chats: [], error: 'Vendor unavailable' });
    fixture.detectChanges();
    expect(section.querySelector('.native-folder summary').textContent).toContain('1 / 2');
    const titles = Array.from(section.querySelectorAll('button.chat')).map(button => ((button as HTMLElement).querySelector('.chat-title') || button as HTMLElement).textContent!.trim());
    expect(titles).toEqual(['Fix Parser']);
    expect(section.querySelector('[role="alert"]').textContent).toContain('Vendor unavailable');
    expect(workspace.nativeFolders['p1'][0].chats.length).toBe(2);
    http.expectNone(r => r.method === 'POST');
  });

  it('lists original vendor chats and opens reference-only panes with independent transports', () => {
    const workspace = fixture.componentInstance;
    expect(fixture.nativeElement.querySelector('aside').textContent).toContain('Claude Code');
    expect(fixture.nativeElement.querySelector('aside').textContent).toContain('Original Codex');
    http.expectNone(r => r.method === 'POST');
    const firstFolder = workspace.nativeFolders['p1'][0];
    workspace.openNative(firstFolder, firstFolder.chats[0]);
    const request = http.expectOne(r => r.url.endsWith('/workspace/native/open'));
    expect(request.request.body).toEqual({ source: 'claude-code', sessionId: 'original-claude' });
    const chat = { id: 'claude-reference', name: 'Original Claude', framework: 'claude', nativeSource: 'claude-code' };
    const project = { ...projects[0], chats: [...projects[0].chats, chat] };
    request.flush({ project, chat }); fixture.detectChanges();
    const pane = workspace.panes.first;
    expect(pane.chat.id).toBe('claude-reference');
    expect(pane.project.workingDirectory).toBe('/projects/one');
    expect(fixture.nativeElement.querySelectorAll('.rename-chat').length).toBe(0);
    const transport = fixture.debugElement.query(By.directive(WorkspaceChatPaneComponent)).injector.get(LocalAgentChatService);
    const secondFolder = workspace.nativeFolders['p2'][1];
    workspace.openNative(secondFolder, secondFolder.chats[0]);
    const codex = { id: 'codex-reference', name: 'Original Codex', framework: 'codex', nativeSource: 'codex' };
    http.expectOne(r => r.url.endsWith('/workspace/native/open')).flush({ project: { ...projects[1], chats: [codex] }, chat: codex });
    fixture.detectChanges();
    expect(workspace.panes.first).toBe(pane);
    const panes = fixture.debugElement.queryAll(By.directive(WorkspaceChatPaneComponent));
    expect(panes[1].injector.get(LocalAgentChatService)).not.toBe(transport);
    workspace.openNative(firstFolder, firstFolder.chats[0]);
    http.expectOne(r => r.url.endsWith('/workspace/native/open')).flush({ project, chat });
    expect(workspace.opened.length).toBe(2);
    expect(workspace.activeId).toBe('claude-reference');
  });

  it('refreshes native listings without remounting a live pane and retains them on failure', () => {
    const workspace = fixture.componentInstance;
    workspace.open(projects[0], projects[0].chats[0]); fixture.detectChanges();
    const pane = workspace.panes.first;
    workspace.refreshNativeFolders(projects[0]); workspace.refreshNativeFolders(projects[0]);
    http.expectOne(r => r.url.endsWith('/projects/p1/native-folders/codex')).flush(
      { source: 'codex', name: 'Codex', chats: [], error: 'Vendor store unavailable' });
    http.expectOne(r => r.url.endsWith('/projects/p1/native-folders/claude-code')).flush(
      { message: 'Read failed' }, { status: 500, statusText: 'Error' });
    fixture.detectChanges();
    expect(workspace.panes.first).toBe(pane);
    expect(fixture.nativeElement.querySelector('aside').textContent).toContain('Vendor store unavailable');
    expect(workspace.nativeFolders['p1'][0].chats[0].title).toBe('Original Claude');
    expect(workspace.nativeFolders['p1'][0].error).toBe('Read failed');
    expect(workspace.nativeFolders['p2'][1].error).toBeFalsy();
    http.expectNone(r => r.url.includes('/projects/p2/native-folders/')); 
    expect(workspace.panes.first).toBe(pane);
  });

  it('shows expanded project folders immediately and renders each vendor independently', () => {
    const workspace = fixture.componentInstance;
    workspace.open(projects[0], projects[0].chats[0]); fixture.detectChanges();
    const pane = workspace.panes.first;
    const sections = fixture.nativeElement.querySelectorAll('aside section');
    expect(sections[0].textContent).toContain('Original Claude');
    expect(sections[0].textContent).not.toContain('Original Codex');
    expect(sections[1].textContent).toContain('Original Codex');
    expect(sections[1].textContent).not.toContain('Original Claude');
    for (const details of fixture.nativeElement.querySelectorAll('details.native-folder')) expect(details.open).toBeTrue();
    workspace.refreshNativeFolders(projects[0]); fixture.detectChanges();
    expect(sections[0].textContent).toContain('Loading Claude Code chats');
    expect(sections[0].textContent).toContain('Loading Codex chats');
    expect(sections[1].textContent).not.toContain('Loading');
    expect(sections[0].querySelector('[role="status"]')).not.toBeNull();
    http.expectOne(r => r.url.endsWith('/projects/p1/native-folders/codex')).flush({
      source: 'codex', name: 'Codex', chats: [{ sessionId: 'fast', title: 'Fast Codex result' }]
    }); fixture.detectChanges();
    expect(sections[0].textContent).toContain('Fast Codex result');
    expect(sections[0].textContent).toContain('Loading Claude Code chats');
    expect(workspace.panes.first).toBe(pane);
    http.expectOne(r => r.url.endsWith('/projects/p1/native-folders/claude-code')).flush({ source: 'claude-code', name: 'Claude Code', chats: [] });
    fixture.detectChanges();
    expect(sections[0].textContent).not.toContain('Loading');
    // Empty vendor folder is tucked behind the empty-vendors toggle by default, and reveals its locate/pull action on click.
    const emptyClaude = '[data-testid="empty-vendor-configure-claude-code"]';
    expect(sections[0].textContent).toContain('Show 1 empty vendor');
    expect(sections[0].querySelector(emptyClaude)).toBeNull();
    (sections[0].querySelector('.empty-vendors-toggle') as HTMLButtonElement).click();
    fixture.detectChanges();
    expect(sections[0].querySelector(emptyClaude)?.textContent).toContain('Locate Claude Code install / pull chats');
    expect(sections[0].textContent).toContain('Hide empty vendors');
  });

  it('loads project vendor folders automatically on initial workspace load', () => {
    const extra = TestBed.createComponent(ChatWorkspaceComponent);
    extra.detectChanges();
    http.expectOne(r => r.url.endsWith('/agents/chat/workspace')).flush({ enabled: true, projects: [projects[0]] });
    extra.detectChanges();
    expect(extra.nativeElement.textContent).toContain('Loading vendor folders');
    http.expectOne(r => r.url.endsWith('/workspace/native-sources')).flush([
      { source: 'claude-code', name: 'Claude Code' }, { source: 'codex', name: 'Codex' }
    ]);
    http.expectOne(r => r.url.endsWith('/workspace/peer-sources')).flush([]);
    extra.detectChanges();
    expect(extra.nativeElement.textContent).toContain('Loading Claude Code chats');
    expect(extra.nativeElement.textContent).toContain('Loading Codex chats');
    expect(extra.nativeElement.textContent).toContain('First');
    flushVendorRequests('p1'); extra.detectChanges();
    expect(extra.nativeElement.textContent).toContain('Original Claude');
    extra.destroy();
  });

  it('keeps existing panes when opening a missing native session fails', () => {
    const workspace = fixture.componentInstance;
    workspace.open(projects[0], projects[0].chats[0]); fixture.detectChanges();
    workspace.openNative(workspace.nativeFolders['p1'][0], workspace.nativeFolders['p1'][0].chats[0]);
    http.expectOne(r => r.url.endsWith('/workspace/native/open')).flush({ message: 'Unknown native chat session' }, { status: 400, statusText: 'Bad Request' });
    expect(workspace.saving).toBeFalse();
    expect(workspace.activeId).toBe('c1');
    expect(workspace.opened.length).toBe(1);
    expect(workspace.error).toBe('Unknown native chat session');
  });

  it('skips native-folder probes for offline projects whose directory is missing', () => {
    const extra = TestBed.createComponent(ChatWorkspaceComponent);
    extra.detectChanges();
    http.expectOne(r => r.url.endsWith('/agents/chat/workspace')).flush({
      enabled: true,
      projects: [
        { id: 'p1', name: 'Live', workingDirectory: '/projects/live', chats: [], available: true },
        { id: 'p-gone', name: 'Gone', workingDirectory: '/tmp/deleted', chats: [], available: false }
      ]
    });
    http.expectOne(r => r.url.endsWith('/workspace/native-sources')).flush([
      { source: 'claude-code', name: 'Claude Code' }, { source: 'pi', name: 'Pi' }
    ]);
    http.expectOne(r => r.url.endsWith('/workspace/peer-sources')).flush([]);
    http.expectOne(r => r.url.endsWith('/projects/p1/native-folders/claude-code')).flush({ source: 'claude-code', name: 'Claude Code', chats: [] });
    http.expectOne(r => r.url.endsWith('/projects/p1/native-folders/pi')).flush({ source: 'pi', name: 'Pi', chats: [] });
    http.expectNone(r => r.url.includes('/projects/p-gone/native-folders/'));
    extra.detectChanges();
    expect(extra.nativeElement.textContent).toContain('Gone (offline)');
    extra.destroy();
  });

  it('persists full renamed titles and updates the same mounted chat', () => {
    const workspace = fixture.componentInstance;
    const project = workspace.projects[0];
    const chat = project.chats[0];
    workspace.open(project, chat); fixture.detectChanges();
    const pane = workspace.panes.first;
    const title = 'A long chat title '.repeat(30) + 'important ending';
    workspace.startRename(chat);
    workspace.editingTitle = title;
    workspace.rename(project, chat);
    const request = http.expectOne(r => r.url.endsWith('/projects/p1/chats/c1/title'));
    expect(request.request.method).toBe('PUT');
    expect(request.request.body).toEqual({ name: title });
    request.flush({ id: chat.id, name: title });
    fixture.detectChanges();
    expect(workspace.panes.first).toBe(pane);
    expect(workspace.opened[0].chat.name).toBe(title);
    expect(fixture.nativeElement.querySelector('aside').textContent).toContain(title);
    expect((fixture.debugElement.query(By.directive(StubChat)).componentInstance as StubChat).workspaceChat!.name).toBe(title);
    workspace.startRename(chat); workspace.editingTitle = '  ';
    workspace.rename(project, chat);
    http.expectNone(r => r.method === 'PUT');
  });

  it('keeps both panes mounted with independent transports and directory contexts', () => {
    const workspace = fixture.componentInstance;
    workspace.open(projects[0], projects[0].chats[0]); fixture.detectChanges();
    const first = fixture.debugElement.query(By.directive(WorkspaceChatPaneComponent));
    const transport = first.injector.get(LocalAgentChatService);
    workspace.open(projects[1], projects[1].chats[0]); fixture.detectChanges();
    const panes = fixture.debugElement.queryAll(By.directive(WorkspaceChatPaneComponent));
    expect(panes.length).toBe(2);
    expect(panes[0].componentInstance).toBe(first.componentInstance);
    expect(panes[1].injector.get(LocalAgentChatService)).not.toBe(transport);
    expect(panes[0].injector.get(AgentService)).not.toBe(panes[1].injector.get(AgentService));
    const chats = fixture.debugElement.queryAll(By.directive(StubChat)).map(d => d.componentInstance as StubChat);
    expect(chats.map(c => c.workingDirectory)).toEqual(['/projects/one', '/projects/two']);
    expect(chats.map(c => c.viewActive)).toEqual([false, true]);
    workspace.open(projects[0], projects[0].chats[0]); fixture.detectChanges();
    expect(fixture.debugElement.queryAll(By.directive(WorkspaceChatPaneComponent)).length).toBe(2);
    expect(chats[0].viewActive).toBeTrue();
  });

  it('refreshes sidebar titles without remounting live panes or overlapping reads', fakeAsync(() => {
    const extra = TestBed.createComponent(ChatWorkspaceComponent);
    extra.detectChanges();
    http.expectOne(r => r.url.endsWith('/agents/chat/workspace')).flush({ enabled: true, projects });
    http.expectOne(r => r.url.endsWith('/workspace/native-sources')).flush([]);
    http.expectOne(r => r.url.endsWith('/workspace/peer-sources')).flush([]);
    extra.componentInstance.open(projects[0], projects[0].chats[0]); extra.detectChanges();
    const pane = extra.componentInstance.panes.first;
    pane.view = { lifecycleBusy: true } as any;
    // Title refresh polls every 15 s.
    tick(15_000);
    const pending = http.expectOne(r => r.url.endsWith('/agents/chat/workspace'));
    tick(15_000);
    http.expectNone(r => r.url.endsWith('/agents/chat/workspace'));
    pending.flush({ enabled: true, projects: [{ ...projects[0], chats: [{ id: 'c1', name: 'Real resume title',
      framework: 'opencode', model: 'zai/glm-5', route: 'anthropic / claude-opus-5-5' }] }] });
    extra.detectChanges();
    expect(extra.componentInstance.panes.first).toBe(pane);
    expect(extra.componentInstance.opened[0].chat.name).toBe('Real resume title');
    expect(extra.nativeElement.querySelector('aside').textContent).toContain('Real resume title');
    // The list shows where the chat runs now, after a vendor switch, not its launch selection.
    const route = extra.nativeElement.querySelector('aside [data-testid="chat-route"]');
    expect(route.textContent).toBe('anthropic / claude-opus-5-5');
    extra.destroy(); tick(30_000);
    http.expectNone(r => r.url.endsWith('/agents/chat/workspace'));
  }));

  it('refreshes an already mounted pane every time it is opened', () => {
    const workspace = fixture.componentInstance;
    workspace.open(projects[0], projects[0].chats[0]); fixture.detectChanges();
    const refresh = jasmine.createSpy('refreshWorkspaceTranscript');
    workspace.panes.first.view = { lifecycleBusy: false, refreshWorkspaceTranscript: refresh } as any;
    workspace.open(projects[0], projects[0].chats[0]);
    workspace.open(projects[0], projects[0].chats[0]);
    expect(refresh).toHaveBeenCalledTimes(2);
    expect(workspace.opened.length).toBe(1);
  });

  it('chooses a framework and vendor model without replacing an existing pane', () => {
    const workspace = fixture.componentInstance;
    workspace.open(projects[0], projects[0].chats[0]); fixture.detectChanges();
    const oldPane = workspace.panes.first;
    workspace.beginChat(projects[0]);
    expect(dialogs.open).toHaveBeenCalledWith(NewChatDialogComponent, jasmine.objectContaining({data: jasmine.objectContaining({workingDirectory: '/projects/one'})}));
    closed.next({chat: { id: 'zai', name: 'GLM', framework: 'opencode', model: 'zai/glm-5' }}); fixture.detectChanges();
    expect(workspace.panes.first).toBe(oldPane);
    expect(workspace.opened.map(item => item.chat.id)).toEqual(['c1', 'zai']);
    expect(fixture.nativeElement.querySelector('aside').textContent).toContain('opencode / zai/glm-5');
  });
  it('creates chats in the selected project and persists open selections', () => {
    const workspace = fixture.componentInstance;
    workspace.newChat(projects[1]);
    http.expectOne(r => r.url.endsWith('/workspace/projects/p2/chats')).flush({ id: 'c3', name: 'Chat 2' });
    fixture.detectChanges();
    expect(workspace.activeId).toBe('c3');
    expect(workspace.opened[0].project.workingDirectory).toBe('/projects/two');
    expect(JSON.parse(localStorage.getItem(`kompile-workspace-open:${workspace.backendUrl}`)!)).toEqual({open: ['c3'], active: 'c3'});
  });

  it('reopens the saved tabs with the chat that was in front after a reload', () => {
    const workspace = fixture.componentInstance;
    workspace.open(projects[0], projects[0].chats[0]);
    workspace.open(projects[1], projects[1].chats[0]);
    workspace.open(projects[0], projects[0].chats[0]);
    const reloaded = TestBed.createComponent(ChatWorkspaceComponent);
    reloaded.detectChanges();
    http.expectOne(r => r.url.endsWith('/agents/chat/workspace')).flush({ enabled: true, workingDirectory: '/projects/two', projects });
    http.expectOne(r => r.url.endsWith('/workspace/native-sources')).flush([]);
    http.expectOne(r => r.url.endsWith('/workspace/peer-sources')).flush([]);
    expect(reloaded.componentInstance.opened.map(item => item.chat.id)).toEqual(['c1', 'c2']);
    expect(reloaded.componentInstance.activeId).toBe('c1');
    reloaded.destroy();
  });

  it('reopens tabs saved by the older per-page list', () => {
    const key = `kompile-workspace-open:${fixture.componentInstance.backendUrl}`;
    localStorage.removeItem(key);
    sessionStorage.setItem(key, '["c2"]');
    const reloaded = TestBed.createComponent(ChatWorkspaceComponent);
    reloaded.detectChanges();
    http.expectOne(r => r.url.endsWith('/agents/chat/workspace')).flush({ enabled: true, workingDirectory: '/projects/one', projects });
    http.expectOne(r => r.url.endsWith('/workspace/native-sources')).flush([]);
    http.expectOne(r => r.url.endsWith('/workspace/peer-sources')).flush([]);
    expect(reloaded.componentInstance.opened.map(item => item.chat.id)).toEqual(['c2']);
    expect(reloaded.componentInstance.activeId).toBe('c2');
    reloaded.destroy();
  });

  it('registers an in-pane New request with the same folder and keeps its old pane', () => {
    const workspace = fixture.componentInstance;
    workspace.open(projects[1], projects[1].chats[0]); fixture.detectChanges();
    (fixture.debugElement.query(By.directive(StubChat)).componentInstance as StubChat).workspaceNewChat.emit();
    expect(workspace.newChatProject).toBe('p2');
    expect((dialogs.open.calls.mostRecent().args[1]?.data as {workingDirectory: string}).workingDirectory).toBe('/projects/two');
    closed.next({chat: { id: 'c3', name: 'Chat 2' }});
    fixture.detectChanges();
    expect(workspace.activeId).toBe('c3');
    expect(workspace.opened.map(item => item.chat.id)).toEqual(['c2', 'c3']);
    expect(projects[1].chats.map(chat => chat.id)).toEqual(['c2', 'c3']);
  });

  it('creates a project folder then opens its first independent chat', () => {
    const workspace = fixture.componentInstance;
    workspace.projectForm = 'new';
    workspace.parentDirectory = '/projects'; workspace.projectName = ' Three ';
    workspace.createProject();
    const request = http.expectOne(r => r.url.endsWith('/workspace/projects/new'));
    expect(request.request.body).toEqual({ parentDirectory: '/projects', name: 'Three' });
    request.flush({ id: 'p3', name: 'Three', workingDirectory: '/projects/Three', chats: [] });
    flushVendorRequests('p3');
    expect(dialogs.open.calls.mostRecent().args[1]?.data).toEqual(jasmine.objectContaining({name: 'Chat 1', workingDirectory: '/projects/Three'}));
    closed.next({chat: { id: 'c3', name: 'Chat 1' }});
    fixture.detectChanges();
    expect(workspace.projects.length).toBe(3);
    expect(workspace.activeId).toBe('c3');
    expect(workspace.opened[0].project.workingDirectory).toBe('/projects/Three');
    expect(workspace.projectName).toBe('');
    expect(workspace.saving).toBeFalse();
  });

  it('keeps the creation form and error after a rejected folder without creating a chat', () => {
    const workspace = fixture.componentInstance;
    workspace.projectForm = 'new'; workspace.parentDirectory = '/projects'; workspace.projectName = 'existing';
    workspace.createProject(); workspace.createProject();
    http.expectOne(r => r.url.endsWith('/workspace/projects/new')).flush({ message: 'Folder already exists' },
      { status: 400, statusText: 'Bad request' });
    expect(workspace.error).toBe('Folder already exists');
    expect(workspace.projectName).toBe('existing');
    expect(workspace.saving).toBeFalse();
    expect(workspace.projects.length).toBe(2);
  });

  it('adds existing folders and opens existing native chats without creating copies', () => {
    const workspace = fixture.componentInstance;
    workspace.directory = '/projects/three';
    workspace.addProject();
    http.expectOne(r => r.url.endsWith('/workspace/projects')).flush({
      id: 'p3', name: 'Three', workingDirectory: '/projects/three', chats: [{ id: 'native-session', name: 'Existing' }]
    });
    flushVendorRequests('p3');
    expect(workspace.activeId).toBe('native-session');
    expect(workspace.opened[0].project.id).toBe('p3');
  });

  it('keeps re-added aliases on the same folder object when creating subsequent chats', () => {
    const workspace = fixture.componentInstance;
    workspace.directory = '/alias/one';
    workspace.addProject();
    http.expectOne(r => r.url.endsWith('/workspace/projects')).flush({ ...projects[0], chats: [] });
    closed.next({chat: { id: 'fresh', name: 'Chat 1' }});
    expect(workspace.projects.length).toBe(2);
    expect(workspace.opened[0].project).toBe(projects[0]);
    expect(workspace.projects[0].chats[0].id).toBe('fresh');
  });

  it('opens a first chat in the launch folder so normal web entry is ready to use', () => {
    const extra = TestBed.createComponent(ChatWorkspaceComponent);
    extra.detectChanges();
    http.expectOne(r => r.url.endsWith('/agents/chat/workspace')).flush({
      enabled: true, workingDirectory: '/projects/one', projects: [{ ...projects[0], chats: [] }]
    });
    http.expectOne(r => r.url.endsWith('/workspace/native-sources')).flush([]);
    http.expectOne(r => r.url.endsWith('/workspace/peer-sources')).flush([]);
    expect((dialogs.open.calls.mostRecent().args[1]?.data as {workingDirectory: string}).workingDirectory).toBe('/projects/one');
    closed.next({chat: { id: 'first', name: 'Chat 1' }});
    expect(extra.componentInstance.activeId).toBe('first');
    expect(extra.componentInstance.parentDirectory).toBe('/projects/one');
    extra.destroy();
  });

  it('uses ordinary chat on hosted or single launches without exposing folder mutations', () => {
    const extra = TestBed.createComponent(ChatWorkspaceComponent);
    extra.detectChanges();
    http.expectOne(r => r.url.endsWith('/agents/chat/workspace')).flush({ enabled: false, projects: [] });
    extra.detectChanges();
    expect(extra.debugElement.query(By.directive(StubChat))).not.toBeNull();
    expect(extra.debugElement.query(By.css('.workspace'))).toBeNull();
    extra.componentInstance.parentDirectory = '/projects'; extra.componentInstance.projectName = 'test';
    extra.componentInstance.createProject();
    extra.destroy();
  });

  it('shows a chat that starts busy as busy from the next check, not within the check that mounted it', async () => {
    StubChat.busyOnInit = true;
    try {
      const workspace = fixture.componentInstance;
      workspace.open(projects[0], projects[0].chats[0]);
      // TestBed re-checks every binding after the pass (NG0100) — this used to throw for the tab's close button.
      expect(() => fixture.detectChanges()).not.toThrow();
      await Promise.resolve(); // the pane publishes its state on the next microtask
      fixture.detectChanges();
      const close = fixture.nativeElement.querySelector('nav .close-chat') as HTMLButtonElement;
      expect(close.title).toBe('Stop the running chat before closing it');
      expect(workspace.busy('c1')).toBeTrue();
      expect((fixture.nativeElement.querySelector('nav app-chat-activity-indicator') as HTMLElement).textContent!.trim()).toBe('Loading');
      workspace.close('c1');
      expect(workspace.opened.length).toBe(1);
    } finally {
      StubChat.busyOnInit = false;
    }
  });

  it('does not close a busy pane and closing an idle pane keeps its registry chat', async () => {
    const workspace = fixture.componentInstance;
    workspace.open(projects[0], projects[0].chats[0]); fixture.detectChanges();
    await Promise.resolve();
    workspace.panes.first.view = { lifecycleBusy: true } as any;
    workspace.close('c1'); expect(workspace.opened.length).toBe(1);
    workspace.panes.first.view = { lifecycleBusy: false } as any;
    workspace.close('c1'); expect(workspace.opened.length).toBe(0);
    expect(workspace.projects[0].chats.length).toBe(1);
  });

  it('deduplicates native vendor sources, strips kompile from native folders, and collapses empty/offline projects', () => {
    const extra = TestBed.createComponent(ChatWorkspaceComponent);
    extra.detectChanges();
    http.expectOne(r => r.url.endsWith('/agents/chat/workspace')).flush({
      enabled: true,
      projects: [
        { id: 'p-empty', name: '.kompile', workingDirectory: '/home/user/.kompile', chats: [], available: true },
        { id: 'p-live', name: 'bazzite', workingDirectory: '/home/user', chats: [{ id: 'c-live', name: 'Memory Test' }], available: true },
        { id: 'p-dup', name: 'bazzite', workingDirectory: '/home/user/', chats: [{ id: 'c-live', name: 'Memory Test' }], available: true },
        { id: 'p-off', name: 'gone', workingDirectory: '/tmp/gone', chats: [], available: false }
      ]
    });
    http.expectOne(r => r.url.endsWith('/workspace/native-sources')).flush([
      { source: 'kompile', name: 'Kompile' },
      { source: 'claude-code', name: 'Claude Code' },
      { source: 'claude-code', name: 'Claude Code' },
      { source: 'codex', name: 'Codex' }
    ]);
    http.expectOne(r => r.url.endsWith('/workspace/peer-sources')).flush([]);
    // Only deduplicated, non-offline projects are probed, and kompile/duplicate sources are never probed.
    http.expectOne(r => r.url.endsWith('/projects/p-empty/native-folders/claude-code')).flush({ source: 'claude-code', name: 'Claude Code', chats: [] });
    http.expectOne(r => r.url.endsWith('/projects/p-empty/native-folders/codex')).flush({ source: 'codex', name: 'Codex', chats: [] });
    http.expectOne(r => r.url.endsWith('/projects/p-live/native-folders/claude-code')).flush({ source: 'claude-code', name: 'Claude Code', chats: [] });
    http.expectOne(r => r.url.endsWith('/projects/p-live/native-folders/codex')).flush({ source: 'codex', name: 'Codex', chats: [] });
    extra.detectChanges();

    expect(extra.componentInstance.projects.map(p => p.id)).toEqual(['p-empty', 'p-live', 'p-off']);
    expect(extra.componentInstance.nativeFolders['p-live'].map(f => f.source)).toEqual(['claude-code', 'codex']);
    const details = Array.from(extra.nativeElement.querySelectorAll('details.project-group-details')) as HTMLDetailsElement[];
    expect(details.length).toBe(3);
    // Every project (empty, populated, or offline) starts collapsed by default so large chat histories stay scannable.
    expect(details[0].open).toBeFalse();
    expect(details[1].open).toBeFalse();
    expect(details[2].open).toBeFalse();

    // Searching auto-expands matching projects and collapses them again once cleared.
    extra.componentInstance.titleSearch = 'memory';
    extra.detectChanges();
    expect(details[0].open).toBeFalse();
    expect(details[1].open).toBeTrue();
    expect(details[2].open).toBeFalse();
    extra.componentInstance.titleSearch = '';
    extra.detectChanges();
    expect(details[1].open).toBeFalse();

    // Manually expanding a project remembers its open state.
    details[1].open = true;
    details[1].dispatchEvent(new Event('toggle'));
    extra.detectChanges();
    expect(details[1].open).toBeTrue();
    // Only one Kompile vendor folder is shown across the sidebar (inside the populated project).
    expect(extra.nativeElement.querySelectorAll('.kompile-folder').length).toBe(1);
    extra.destroy();
  });

  it('removes an idle project from the sidebar via DELETE and refuses while busy', async () => {
    const workspace = fixture.componentInstance;
    workspace.open(projects[0], projects[0].chats[0]); fixture.detectChanges();
    await Promise.resolve();
    workspace.panes.first.view = { lifecycleBusy: true } as any;
    workspace.removeProject(projects[0]);
    http.expectNone(r => r.method === 'DELETE');

    workspace.panes.first.view = { lifecycleBusy: false } as any;
    workspace.removeProject(projects[0]);
    const req = http.expectOne(r => r.method === 'DELETE' && r.url.endsWith('/agents/chat/workspace/projects/p1'));
    req.flush(null);
    fixture.detectChanges();
    expect(workspace.projects.map(p => p.id)).toEqual(['p2']);
    expect(workspace.opened.length).toBe(0);
    expect(workspace.activeId).toBe('');
  });

  it('lists auto-discovered .kompile code folders and lets the user browse and load any host folder', () => {
    const workspace = fixture.componentInstance;
    workspace.discoveredProjects = [
      { name: 'One', workingDirectory: '/projects/one', source: 'code-index', registered: true },
      { name: 'dl4j', workingDirectory: '/code/dl4j', source: 'code-index', registered: false }
    ];
    fixture.detectChanges();

    const section = fixture.nativeElement.querySelector('[data-testid="discovered-projects-section"]') as HTMLDetailsElement;
    expect(section).not.toBeNull();
    expect(workspace.unregisteredDiscoveredProjects.map(p => p.name)).toEqual(['dl4j']);

    // Clicking a discovered folder loads it via POST /projects.
    const discoveredBtn = section.querySelector('.discovered-item') as HTMLButtonElement;
    discoveredBtn.click();
    const addReq = http.expectOne(r => r.method === 'POST' && r.url.endsWith('/agents/chat/workspace/projects'));
    expect(addReq.request.body).toEqual({ workingDirectory: '/code/dl4j' });
    addReq.flush({ id: 'p3', name: 'dl4j', workingDirectory: '/code/dl4j', chats: [{ id: 'c3', name: 'DL4J chat' }], available: true });
    flushVendorRequests('p3');
    fixture.detectChanges();
    expect(workspace.projects.some(p => p.id === 'p3')).toBeTrue();
    expect(workspace.unregisteredDiscoveredProjects).toEqual([]);

    // Host folder browser lists directories and allows loading the browsed folder.
    workspace.projectForm = 'existing';
    fixture.detectChanges();
    workspace.browseFolder('/code');
    const browseReq = http.expectOne(r => r.method === 'GET' && r.url.includes('/agents/chat/workspace/browse'));
    browseReq.flush({ path: '/code', parent: '/', directories: [{ name: 'my-app', path: '/code/my-app', gitRepo: true }] });
    fixture.detectChanges();
    expect(fixture.nativeElement.querySelector('[data-testid="folder-browser"]')?.textContent).toContain('my-app');
  });

  it('lists peer chats in the sidebar, browses rich transcripts read-only, and resumes into a local project', () => {
    const extra = TestBed.createComponent(ChatWorkspaceComponent);
    extra.detectChanges();
    http.expectOne(r => r.url.endsWith('/agents/chat/workspace')).flush({ enabled: true, projects });
    http.expectOne(r => r.url.endsWith('/workspace/native-sources')).flush([]);
    http.expectOne(r => r.url.endsWith('/workspace/peer-sources')).flush([
      { name: 'spark', address: 'tls://10.0.0.5:7337', hostname: 'dgx-spark', inboundOnly: false, reciprocal: true, allowChats: true },
      { name: 'laptop', address: '', hostname: 'laptop', inboundOnly: true, reciprocal: true, allowChats: false }
    ]);
    http.expectOne(r => r.url.endsWith('/workspace/peer-folders/spark')).flush({
      peer: 'spark',
      available: true,
      inboundOnly: false,
      chats: [
        {
          peer: 'spark',
          sessionId: 'remote-42',
          source: 'claude-code',
          sourceDisplayName: 'Claude Code',
          title: 'Tune GB10 kernel',
          messageCount: 4,
          lastModifiedMillis: 1_700_000_000_000,
          workingDirectory: '/remote/two',
          projectName: 'Two',
          model: 'qwen3.8-27b',
          liveActive: true,
          activeReason: 'Active on peer'
        }
      ],
      error: null
    });
    http.expectNone(r => r.url.endsWith('/workspace/peer-folders/laptop'));
    extra.detectChanges();

    const peerSection = extra.nativeElement.querySelector('[data-testid="peer-chats-section"]') as HTMLElement;
    expect(peerSection).not.toBeNull();
    expect(peerSection.textContent).toContain('spark');
    expect(peerSection.textContent).toContain('Tune GB10 kernel');
    expect(peerSection.textContent).toContain('inbound');

    // Click peer chat to browse read-only rich transcript (auto-matching local project "Two" -> p2).
    const peerChatBtn = extra.nativeElement.querySelector('[data-testid="peer-chat-spark-remote-42"]') as HTMLButtonElement;
    peerChatBtn.click();
    const readReq = http.expectOne(r => r.url.includes('/workspace/peer-transcript') && r.url.includes('peer=spark') && r.url.includes('sessionId=remote-42'));
    readReq.flush({
      peer: 'spark',
      source: 'claude-code',
      sourceDisplayName: 'Claude Code',
      title: 'Tune GB10 kernel',
      workingDirectory: '/remote/two',
      projectName: 'Two',
      sessionId: 'remote-42',
      turns: [
        {
          role: 'assistant',
          content: 'Kernel latency dropped by 35%.',
          thinking: 'Analyzed warp occupancy',
          toolUses: [{ callId: 't1', tool: 'read', toolName: 'read', input: 'gemm.cu', status: 'completed', ok: true, detail: { displayName: 'read', preview: 'ok' } }]
        }
      ],
      totalTurns: 2,
      startIndex: 1,
      hasMore: true,
      nextBefore: 1,
      externallyActive: false,
      metadata: { model: 'qwen3.8-27b', gitBranch: 'main' }
    });
    extra.detectChanges();

    const browser = extra.nativeElement.querySelector('[data-testid="peer-browser-pane"]') as HTMLElement;
    expect(browser).not.toBeNull();
    expect(browser.textContent).toContain('Kernel latency dropped by 35%.');
    expect(browser.textContent).toContain('Analyzed warp occupancy');
    const toolSummaryEl = browser.querySelector('.peer-tool-summary') as HTMLElement;
    expect(toolSummaryEl?.textContent?.trim()).toBe('gemm.cu');
    expect(browser.textContent).toContain('Input');
    expect(browser.textContent).toContain('Output');
    expect(extra.componentInstance.peerResumeProjectId).toBe('p2');

    // Load earlier turns prepends them to the read-only transcript.
    const olderBtn = extra.nativeElement.querySelector('[data-testid="peer-load-older-btn"]') as HTMLButtonElement;
    olderBtn.click();
    const olderReq = http.expectOne(r => r.url.includes('/workspace/peer-transcript') && r.url.includes('before=1'));
    olderReq.flush({
      peer: 'spark',
      source: 'claude-code',
      sourceDisplayName: 'Claude Code',
      title: 'Tune GB10 kernel',
      sessionId: 'remote-42',
      turns: [{ role: 'user', content: 'Profile GEMM' }],
      totalTurns: 2,
      startIndex: 0,
      hasMore: false,
      nextBefore: null,
      externallyActive: false
    });
    extra.detectChanges();
    expect(extra.componentInstance.peerPreview!.turns.length).toBe(2);
    expect(extra.componentInstance.peerPreview!.turns[0].content).toBe('Profile GEMM');

    // Click "Resume here" to materialize and switch into a live local WorkspaceChatPaneComponent.
    const resumeBtn = extra.nativeElement.querySelector('[data-testid="peer-resume-btn"]') as HTMLButtonElement;
    resumeBtn.click();
    const resumeReq = http.expectOne(r => r.method === 'POST' && r.url.endsWith('/workspace/peer/resume'));
    expect(resumeReq.request.body).toEqual(jasmine.objectContaining({
      peer: 'spark',
      sessionId: 'remote-42',
      source: 'claude-code',
      projectId: 'p2',
      forceNew: false
    }));
    resumeReq.flush({
      project: { ...projects[1], chats: [...projects[1].chats, { id: 'resumed-local-42', name: 'Tune GB10 kernel', framework: 'standard', route: 'peer:spark' }] },
      chat: { id: 'resumed-local-42', name: 'Tune GB10 kernel', framework: 'standard', route: 'peer:spark' },
      reused: false,
      turnsImported: 2,
      peer: 'spark',
      remoteSessionId: 'remote-42',
      source: 'claude-code'
    });
    extra.detectChanges();

    expect(extra.componentInstance.peerPreview).toBeNull();
    expect(extra.componentInstance.activeId).toBe('resumed-local-42');
    expect(extra.nativeElement.querySelector('[data-testid="peer-browser-pane"]')).toBeNull();
    extra.destroy();
  });

  it('sorts active chats and chats running active processes to the top across sidebar lists', () => {
    const sortProjects = [
      {
        id: 'p-sort',
        name: 'repo',
        workingDirectory: '/work/repo',
        chats: [
          { id: 'idle-1', name: 'Idle First' },
          { id: 'proc-1', name: 'Build Process Chat' },
          { id: 'cli-1', name: 'CLI Active Chat' },
          { id: 'idle-2', name: 'Idle Second' }
        ]
      }
    ];
    const extra = TestBed.createComponent(ChatWorkspaceComponent);
    extra.detectChanges();
    http.expectOne(r => r.url.endsWith('/agents/chat/workspace')).flush({
      enabled: true,
      workingDirectory: '/work/repo',
      projects: sortProjects,
      activeCliSessions: ['cli-1', 'proc-1'],
      activeProcessSessions: { 'proc-1': 2 },
      activeSessionReasons: { 'cli-1': 'CLI responding', 'proc-1': '2 active processes' }
    });
    http.expectOne(r => r.url.endsWith('/native-sources')).flush([{ source: 'codex', name: 'Codex' }]);
    http.expectOne(r => r.url.endsWith('/peer-sources')).flush([]);
    http.expectOne(r => r.url.endsWith('/projects/p-sort/native-folders/codex')).flush({
      source: 'codex',
      name: 'Codex',
      chats: [
        { sessionId: 'codex-idle', title: 'Old Codex' },
        { sessionId: 'codex-live', title: 'Live Codex' }
      ],
      activeSessionReasons: { 'codex-live': 'Codex working' }
    });
    extra.detectChanges();

    const ws = extra.componentInstance;
    const orderedKompile = ws.workspaceChats(ws.projects[0]).map(c => c.id);
    expect(orderedKompile.slice(0, 2)).toEqual(['proc-1', 'cli-1']);
    expect(ws.activity('proc-1')).toEqual({ active: true, label: '2 active processes', tone: 'work' });
    expect(ws.activity('cli-1')).toEqual({ active: true, label: 'CLI responding', tone: 'agent' });

    const codexFolder = ws.nativeFolders['p-sort'][0];
    const orderedNative = ws.nativeChats(codexFolder).map(c => c.sessionId);
    expect(orderedNative).toEqual(['codex-live', 'codex-idle']);
    expect(ws.nativeChatActivity(codexFolder, codexFolder.chats[1]).active).toBeTrue();

    // Open idle-1 then proc-1: orderedOpened floats proc-1 (active process) ahead of idle-1.
    ws.open(ws.projects[0], sortProjects[0].chats[0]);
    ws.open(ws.projects[0], sortProjects[0].chats[1]);
    extra.detectChanges();
    expect(ws.orderedOpened.map(item => item.chat.id)).toEqual(['proc-1', 'idle-1']);
    extra.destroy();
  });

  it('auto-connects from Kourier deep-link query params for local, native, and remote peer sessions', () => {
    const ws = fixture.componentInstance;

    // 1. Local already-loaded chat opens directly without extra HTTP calls.
    ws.connectFromQueryParams({ peer: 'local', source: 'kompile', sessionId: 'c1', autoConnect: '1' });
    expect(ws.activeId).toBe('c1');

    // 2. Unloaded native vendor chat calls POST /workspace/native/open and opens it.
    ws.connectFromQueryParams({
      peer: 'local',
      source: 'codex',
      sessionId: 'codex-unloaded-9',
      workingDirectory: '/projects/two',
      title: 'Unloaded Codex',
      autoConnect: '1'
    });
    const nativeReq = http.expectOne(r => r.method === 'POST' && r.url.endsWith('/workspace/native/open'));
    expect(nativeReq.request.body).toEqual(jasmine.objectContaining({
      source: 'codex',
      sessionId: 'codex-unloaded-9',
      workingDirectory: '/projects/two'
    }));
    nativeReq.flush({
      project: { ...projects[1], chats: [...projects[1].chats, { id: 'codex-ref-9', name: 'Unloaded Codex', nativeSource: 'codex', nativeSessionId: 'codex-unloaded-9' }] },
      chat: { id: 'codex-ref-9', name: 'Unloaded Codex', nativeSource: 'codex', nativeSessionId: 'codex-unloaded-9' }
    });
    expect(ws.activeId).toBe('codex-ref-9');

    // 3. Remote peer chat calls POST /workspace/peer/resume and opens the writable resumed session.
    ws.connectFromQueryParams({
      peer: 'dgx-spark',
      source: 'claude-code',
      sessionId: 'remote-blocked-7',
      workingDirectory: '/projects/two',
      title: 'Blocked GPU run',
      autoConnect: '1'
    });
    const resumeReq = http.expectOne(r => r.method === 'POST' && r.url.endsWith('/workspace/peer/resume'));
    expect(resumeReq.request.body).toEqual(jasmine.objectContaining({
      peer: 'dgx-spark',
      source: 'claude-code',
      sessionId: 'remote-blocked-7'
    }));
    resumeReq.flush({
      project: { ...projects[1], chats: [...projects[1].chats, { id: 'resumed-remote-7', name: 'Blocked GPU run', route: 'peer:dgx-spark' }] },
      chat: { id: 'resumed-remote-7', name: 'Blocked GPU run', route: 'peer:dgx-spark' },
      peer: 'dgx-spark'
    });
    expect(ws.activeId).toBe('resumed-remote-7');
  });

  it('opens and restores more than 8 panes up to MAX_OPEN_PANES without hitting the old 8-pane cap', () => {
    const ws = fixture.componentInstance;
    const manyChats = Array.from({ length: ChatWorkspaceComponent.MAX_OPEN_PANES + 1 }, (_, i) => ({
      id: `many-${i + 1}`,
      name: `Chat ${i + 1}`
    }));
    const bigProject: WorkspaceProject = {
      id: 'p-many',
      name: 'many',
      workingDirectory: '/projects/many',
      chats: manyChats,
      available: true
    };
    ws.projects = [bigProject];
    ws.opened = [];

    for (let i = 0; i < 16; i++) {
      ws.open(bigProject, manyChats[i]);
    }
    expect(ws.opened.length).toBe(16);
    expect(ws.error).toBe('');
    expect(ws.activeId).toBe('many-16');

    // Reloading restores all 16 saved tabs and lazily hydrates only the front pane.
    const reloaded = TestBed.createComponent(ChatWorkspaceComponent);
    reloaded.detectChanges();
    http.expectOne(r => r.url.endsWith('/agents/chat/workspace')).flush({
      enabled: true,
      workingDirectory: '/projects/many',
      projects: [bigProject]
    });
    http.match(r => r.url.endsWith('/native-sources') || r.url.endsWith('/peer-sources'))
      .forEach(req => req.flush([]));
    expect(reloaded.componentInstance.opened.length).toBe(16);
    expect(reloaded.componentInstance.activeId).toBe('many-16');
    expect(reloaded.componentInstance.isHydrated('many-16')).toBeTrue();
    expect(reloaded.componentInstance.isHydrated('many-1')).toBeFalse();
    reloaded.destroy();

    // Opening up to MAX_OPEN_PANES succeeds; opening one more shows the cap message.
    for (let i = 16; i < ChatWorkspaceComponent.MAX_OPEN_PANES; i++) {
      ws.open(bigProject, manyChats[i]);
    }
    expect(ws.opened.length).toBe(ChatWorkspaceComponent.MAX_OPEN_PANES);
    expect(ws.error).toBe('');

    ws.open(bigProject, manyChats[ChatWorkspaceComponent.MAX_OPEN_PANES]);
    expect(ws.opened.length).toBe(ChatWorkspaceComponent.MAX_OPEN_PANES);
    expect(ws.error).toContain(`${ChatWorkspaceComponent.MAX_OPEN_PANES} open panes maximum`);

    // Closing one pane allows opening the next and clears the error.
    ws.close('many-1');
    ws.open(bigProject, manyChats[ChatWorkspaceComponent.MAX_OPEN_PANES]);
    expect(ws.opened.length).toBe(ChatWorkspaceComponent.MAX_OPEN_PANES);
    expect(ws.activeId).toBe(`many-${ChatWorkspaceComponent.MAX_OPEN_PANES + 1}`);
    expect(ws.error).toBe('');
  });

  it('shows active chat count and vendor locations in each top-level project header and keeps recently modified idle chats non-active', () => {
    const now = Date.now();
    const project: WorkspaceProject = {
      id: 'proj-status',
      name: 'kompile',
      workingDirectory: '/projects/kompile',
      chats: [
        { id: 'k-running', name: 'Build running' },
        { id: 'k-recent', name: 'Just finished' },
        { id: 'k-old', name: 'Old idle' }
      ]
    };
    const fixture = TestBed.createComponent(ChatWorkspaceComponent);
    const ws = fixture.componentInstance;
    fixture.detectChanges();

    http.expectOne(r => r.url.endsWith('/agents/chat/workspace')).flush({
      enabled: true,
      workingDirectory: '/projects/kompile',
      projects: [project],
      activeCliSessions: ['k-running'],
      activeProcessSessions: { 'k-running': 1 },
      activeSessionReasons: { 'k-running': '1 active process' },
      recentSessionMillis: { 'k-recent': now - 30_000 }
    });
    http.expectOne(r => r.url.endsWith('/native-sources')).flush([
      { source: 'claude-code', name: 'Claude' }
    ]);
    http.expectOne(r => r.url.endsWith('/peer-sources')).flush([]);
    http.expectOne(r => r.url.endsWith('/projects/proj-status/native-folders/claude-code')).flush({
      source: 'claude-code',
      name: 'Claude',
      chats: [
        { sessionId: 'cl-live', title: 'Live Claude', lastModifiedMillis: now - 5_000 },
        { sessionId: 'cl-recent', title: 'Recent Claude', lastModifiedMillis: now - 60_000 },
        { sessionId: 'cl-old', title: 'Old Claude', lastModifiedMillis: now - 3_600_000 }
      ],
      error: null,
      activeSessionReasons: { 'cl-live': 'Claude session active' }
    });
    fixture.detectChanges();

    // Total chats = 3 Kompile + 3 Claude = 6; Active = 1 Kompile + 1 Claude = 2.
    expect(ws.projectTotalChatCount(project)).toBe(6);
    const breakdown = ws.projectActiveBreakdown(project);
    expect(breakdown.total).toBe(2);
    expect(breakdown.sources).toEqual([
      { source: 'kompile', name: 'Kompile', count: 1 },
      { source: 'claude-code', name: 'Claude', count: 1 }
    ]);

    const el: HTMLElement = fixture.nativeElement;
    const activeBadge = el.querySelector('[data-testid="project-active-count-proj-status"]');
    expect(activeBadge?.textContent?.trim()).toContain('2 active');
    const locations = el.querySelector('[data-testid="project-active-locations-proj-status"]');
    expect(locations?.textContent).toContain('Kompile (1)');
    expect(locations?.textContent).toContain('Claude (1)');

    // Recently modified chats with nothing running are NOT active — they show a non-active Recently active label.
    expect(ws.isChatActive('k-recent')).toBeFalse();
    expect(ws.activity('k-recent')).toEqual({ active: false, label: 'Recently active', tone: 'recent' });
    expect(ws.activity('k-old')).toEqual(IDLE_CHAT_ACTIVITY);

    const claudeFolder = ws.nativeFolders['proj-status'][0];
    expect(ws.nativeChatActivity(claudeFolder, claudeFolder.chats[0]).active).toBeTrue();
    expect(ws.nativeChatActivity(claudeFolder, claudeFolder.chats[1])).toEqual({
      active: false, label: 'Recently active', tone: 'recent'
    });
    expect(ws.nativeChatActivity(claudeFolder, claudeFolder.chats[2])).toEqual(IDLE_CHAT_ACTIVITY);

    // Clicking a location chip expands the project and that specific vendor folder.
    const claudeChip = Array.from(locations!.querySelectorAll('button'))
      .find(btn => btn.textContent?.includes('Claude')) as HTMLButtonElement;
    expect(claudeChip).toBeTruthy();
    claudeChip.click();
    expect(ws.projectCollapsed(project)).toBeFalse();
    expect(ws.vendorCollapsed('proj-status', 'claude-code')).toBeFalse();

    fixture.destroy();
  });

  it('opens the resume picker under New chat and opens single or multi-project resumed chats in tabs', () => {
    const ws = fixture.componentInstance;
    fixture.detectChanges();
    const resumeBtn = fixture.nativeElement.querySelector('[data-testid="sidebar-resume-chat-btn"]') as HTMLButtonElement;
    expect(resumeBtn).toBeTruthy();
    resumeBtn.click();

    expect(dialogs.open).toHaveBeenCalledWith(NewChatDialogComponent, jasmine.objectContaining({
      data: jasmine.objectContaining({
        workingDirectory: '/projects/one',
        projectId: 'p1',
        initialMode: 'resume'
      })
    }));

    closed.next({
      resumed: [
        {
          project: { id: 'p1', name: 'one', workingDirectory: '/projects/one', chats: [...projects[0].chats, { id: 'resumed-1', name: 'Resumed local chat' }], available: true },
          chat: { id: 'resumed-1', name: 'Resumed local chat' },
          source: 'kompile',
          sessionId: 'resumed-1'
        },
        {
          project: { id: 'p3', name: 'three', workingDirectory: '/projects/three', chats: [{ id: 'resumed-3', name: 'Resumed external repo', framework: 'codex', nativeSource: 'codex', nativeSessionId: 'cx-3' }], available: true },
          chat: { id: 'resumed-3', name: 'Resumed external repo', framework: 'codex', nativeSource: 'codex', nativeSessionId: 'cx-3' },
          source: 'codex',
          sessionId: 'cx-3'
        }
      ]
    });
    closed.complete();
    fixture.detectChanges();

    expect(ws.projects.some(p => p.id === 'p3')).toBeTrue();
    http.match(r => r.url.includes('/projects/p3/native-folders/'))
      .forEach(req => req.flush({ source: 'codex', name: 'Codex', chats: [] }));
    expect(ws.opened.map(o => o.chat.id)).toContain('resumed-1');
    expect(ws.opened.map(o => o.chat.id)).toContain('resumed-3');
    expect(ws.activeId).toBe('resumed-1');
  });

  it('resolves bare chat IDs via POST /workspace/open, supports Open by ID links, and builds share URLs', () => {
    const ws = fixture.componentInstance;

    // 1. Bare chat ID not yet loaded calls POST /workspace/open and opens the resolved chat.
    ws.connectFromQueryParams({ chatId: 'shared-chat-88' });
    const openReq = http.expectOne(r => r.method === 'POST' && r.url.endsWith('/workspace/open'));
    expect(openReq.request.body).toEqual({ sessionId: 'shared-chat-88' });
    openReq.flush({
      project: {
        id: 'p9',
        name: 'nine',
        workingDirectory: '/projects/nine',
        chats: [{ id: 'shared-chat-88', name: 'Shared Design Review' }],
        available: true
      },
      chat: { id: 'shared-chat-88', name: 'Shared Design Review' },
      source: 'kompile',
      sessionId: 'shared-chat-88'
    });
    http.match(r => r.url.includes('/projects/p9/native-folders/'))
      .forEach(req => req.flush({ source: 'codex', name: 'Codex', chats: [] }));
    expect(ws.activeId).toBe('shared-chat-88');

    // 2. Unknown bare chat ID surfaces a clear 404 error without corrupting active chat.
    ws.connectFromQueryParams({ chatId: 'missing-chat-404' });
    const missingReq = http.expectOne(r => r.method === 'POST' && r.url.endsWith('/workspace/open'));
    missingReq.flush({ message: 'Not found' }, { status: 404, statusText: 'Not Found' });
    expect(ws.error).toContain('missing-chat-404');

    // 3. Open-by-ID form accepts kompile:// peer links and web URLs with mode=preview.
    ws.openChatInput = 'kompile://chat/remote-peer-5?peer=dgx-spark&source=codex&mode=preview';
    ws.submitOpenChatById();
    const previewReq = http.expectOne(r => r.url.includes('/workspace/peer-transcript')
      && r.url.includes('peer=dgx-spark')
      && r.url.includes('sessionId=remote-peer-5'));
    previewReq.flush({
      peer: 'dgx-spark',
      source: 'codex',
      sourceDisplayName: 'Codex',
      title: 'Remote Peer Chat',
      sessionId: 'remote-peer-5',
      turns: [],
      totalTurns: 0,
      startIndex: 0,
      hasMore: false
    });
    expect(ws.peerPreviewTarget?.sessionId).toBe('remote-peer-5');

    // 4. Share URLs include canonical /#/chat/<id> and optional peer params.
    expect(ws.buildShareUrl('shared-chat-88')).toContain('/#/chat/shared-chat-88');
    expect(ws.buildShareUrl('remote-peer-5', { peer: 'dgx-spark', source: 'codex', mode: 'preview' }))
      .toContain('/#/chat/remote-peer-5?peer=dgx-spark&source=codex&mode=preview');
  });

  it('creates and revokes a public read-only share snapshot URL for a workspace chat', () => {
    const ws = fixture.componentInstance;
    ws.createPublicShare(projects[0], projects[0].chats[0]);

    const createReq = http.expectOne(r => r.method === 'POST' && r.url.endsWith('/workspace/shares'));
    expect(createReq.request.body).toEqual(jasmine.objectContaining({
      sessionId: 'c1',
      workingDirectory: '/projects/one'
    }));
    createReq.flush({
      shareId: 'shr_readonly_42',
      sharePath: '/#/share/shr_readonly_42',
      directPath: '/share/shr_readonly_42',
      title: 'Chat 1',
      createdAt: '2027-01-01T00:00:00Z',
      turnCount: 2
    });
    expect(ws.lastPublicShare?.shareId).toBe('shr_readonly_42');
    expect(ws.lastPublicShare?.url).toContain('/share/shr_readonly_42');

    ws.revokePublicShare('shr_readonly_42');
    const delReq = http.expectOne(r => r.method === 'DELETE' && r.url.endsWith('/workspace/shares/shr_readonly_42'));
    delReq.flush({ revoked: true, shareId: 'shr_readonly_42' });
    expect(ws.lastPublicShare).toBeNull();
  });

  it('tails peer transcript previews over SSE, merges live updates without dropping earlier turns, and pauses on toggle', () => {
    const ws = fixture.componentInstance;
    const listeners: Record<string, (ev: MessageEvent) => void> = {};
    const closeSpy = jasmine.createSpy('close');
    const createdUrls: string[] = [];
    const OriginalEventSource = (window as any).EventSource;
    (window as any).EventSource = class FakeEventSource {
      onerror: any = null;
      constructor(url: string) { createdUrls.push(url); }
      addEventListener(type: string, cb: (ev: MessageEvent) => void) { listeners[type] = cb; }
      close() { closeSpy(); }
    };
    try {
      ws.browsePeerChat({
        peer: 'spark',
        sessionId: 'live-peer-1',
        source: 'agy',
        sourceDisplayName: 'Antigravity',
        title: 'Live Peer Session',
        messageCount: 2,
        lastModifiedMillis: Date.now(),
        liveActive: true,
        activeReason: 'Antigravity working'
      });
      const req = http.expectOne(r => r.url.includes('/workspace/peer-transcript') && r.url.includes('sessionId=live-peer-1'));
      req.flush({
        peer: 'spark',
        source: 'agy',
        sourceDisplayName: 'Antigravity',
        title: 'Live Peer Session',
        sessionId: 'live-peer-1',
        turns: [{ role: 'user', content: 'Turn 1' }, { role: 'assistant', content: 'Initial', streaming: true }],
        totalTurns: 2,
        startIndex: 0,
        hasMore: false,
        externallyActive: true,
        activeReason: 'Antigravity working',
        fingerprint: 'fp-1'
      });
      fixture.detectChanges();

      expect(createdUrls.length).toBe(1);
      expect(createdUrls[0]).toContain('/workspace/peer-transcript/live');
      expect(createdUrls[0]).toContain('sinceFingerprint=fp-1');
      expect(ws.peerPreviewLiveLabel()).toContain('Antigravity working');

      // Deliver live SSE snapshot update.
      listeners['snapshot']({
        data: JSON.stringify({
          peer: 'spark',
          source: 'agy',
          sourceDisplayName: 'Antigravity',
          title: 'Live Peer Session',
          sessionId: 'live-peer-1',
          turns: [{ role: 'user', content: 'Turn 1' }, { role: 'assistant', content: 'Updated live!', streaming: false }],
          totalTurns: 2,
          startIndex: 0,
          hasMore: false,
          externallyActive: false,
          fingerprint: 'fp-2'
        })
      } as MessageEvent);
      fixture.detectChanges();

      expect(ws.peerPreview!.turns[1].content).toBe('Updated live!');
      expect(ws.peerPreview!.fingerprint).toBe('fp-2');

      // Pause live tailing closes EventSource.
      ws.togglePeerPreviewLiveTailing();
      expect(ws.peerPreviewLiveTailing).toBeFalse();
      expect(closeSpy).toHaveBeenCalledTimes(1);
      expect(ws.peerPreviewLiveLabel()).toBe('Tail off');

      // Resume live tailing reattaches with latest fingerprint.
      ws.togglePeerPreviewLiveTailing();
      expect(createdUrls.length).toBe(2);
      expect(createdUrls[1]).toContain('sinceFingerprint=fp-2');

      ws.closePeerPreview();
      expect(closeSpy).toHaveBeenCalledTimes(2);
    } finally {
      (window as any).EventSource = OriginalEventSource;
    }
  });
});

import { AfterViewInit, ChangeDetectorRef, Component, ElementRef, Input, NgZone, Optional, Output, EventEmitter, OnDestroy, OnInit, QueryList, ViewChild, ViewChildren } from '@angular/core';
import { HttpClient, HttpContext } from '@angular/common/http';
import { ActivatedRoute, Params, Router } from '@angular/router';
import { BaseService } from '@shared/services/base.service';
import { DesktopBridgeService } from '@shared/services/desktop-bridge.service';
import { MainPanelNavigationService } from '@shared/services/main-panel-navigation.service';
import { SKIP_ERROR_SNACKBAR } from '@shared/services/http-error.interceptor';
import { LocalAgentChatService } from '@shared/services/local-agent-chat.service';
import { MarkdownRendererService } from '@shared/services/markdown-renderer.service';
import { AgentService } from '@shared/services/agent.service';
import { FolderService } from '@shared/services/folder.service';
import { ConversationalRagService } from '@shared/services/conversational-rag.service';
import { UnifiedChatComponent } from '../unified-chat/unified-chat.component';
import { ChatActivity, IDLE_CHAT_ACTIVITY } from '../chat-activity-indicator/chat-activity-indicator.component';
import { Subscription } from 'rxjs';
import { MatDialog } from '@angular/material/dialog';
import { NewChatDialogComponent, NewChatDialogResult, ResumedChatEntry } from '../new-chat-dialog/new-chat-dialog.component';
import { CliTerminalLaunchRequest, CliTerminalView } from '../cli-terminal-console/cli-terminal-console.component';
import { CliAuthDialogComponent, CliAuthDialogData, CliAuthDialogResult, CliAuthDialogTab } from '../cli-auth-dialog/cli-auth-dialog.component';
import { WorkspaceFolderDialogComponent, WorkspaceFolderDialogData, WorkspaceFolderDialogResult } from '../workspace-folder-dialog/workspace-folder-dialog.component';
import { buildPublicShareUrl, buildWebChatShareUrl, parseChatReference } from '../../services/chat-deep-link';

/** framework/model are the launch selection; route is where the chat runs now, after any vendor switch. */
export interface WorkspaceChat { id: string; name: string; framework?: string | null; model?: string | null; nativeSource?: string | null; nativeSessionId?: string | null; route?: string | null; }
interface NativeChat {
  sessionId: string;
  title: string;
  workingDirectory?: string | null;
  lastModifiedMillis?: number;
  model?: string | null;
  provider?: string | null;
  thinkingLevel?: string | null;
}
interface NativeSource { source: string; name: string; }
interface NativeFolder extends NativeSource { chats: NativeChat[]; error?: string | null; loading: boolean; activeSessionReasons?: Record<string, string>; }
interface NativeFramework { id: string; displayName: string; available: boolean; }
export interface WorkspaceProject { id: string; name: string; workingDirectory: string; chats: WorkspaceChat[]; available?: boolean; }
export interface DiscoveredProject { name: string; workingDirectory: string; source: string; registered: boolean; lastActivityMillis?: number; }
interface BrowseEntry { name: string; path: string; gitRepo: boolean; }
interface DirectoryBrowse { path: string; parent?: string | null; directories: BrowseEntry[]; }
interface WorkspaceView {
  enabled: boolean;
  workingDirectory?: string;
  projects: WorkspaceProject[];
  discoveredProjects?: DiscoveredProject[];
  activeCliSessions?: string[];
  activeProcessSessions?: Record<string, number>;
  activeSessionReasons?: Record<string, string>;
  recentSessionMillis?: Record<string, number>;
}
interface ProjectActiveSource { source: string; name: string; count: number; }
interface ProjectActiveBreakdown { total: number; sources: ProjectActiveSource[]; }
interface OpenChat { project: WorkspaceProject; chat: WorkspaceChat; }
export interface PeerSource {
  name: string;
  address?: string;
  hostname?: string | null;
  inboundOnly: boolean;
  reciprocal?: boolean;
  allowChats: boolean;
}
export interface PeerChatItem {
  peer: string;
  sessionId: string;
  source: string;
  sourceDisplayName: string;
  title: string;
  agent?: string | null;
  messageCount: number;
  lastModifiedMillis: number;
  workingDirectory?: string | null;
  projectName?: string | null;
  model?: string | null;
  provider?: string | null;
  thinkingLevel?: string | null;
  liveActive: boolean;
  activeReason?: string | null;
}
interface PeerFolderResponse {
  peer: string;
  available: boolean;
  inboundOnly: boolean;
  chats: PeerChatItem[];
  error?: string | null;
}
interface PeerFolderState extends PeerSource {
  available: boolean;
  chats: PeerChatItem[];
  error?: string | null;
  loading: boolean;
  loaded: boolean;
}
interface PeerToolCallView {
  callId?: string | null;
  tool?: string | null;
  toolName?: string | null;
  input?: string;
  status?: string | null;
  ok?: boolean | null;
  detail?: { displayName?: string | null; preview?: string | null; error?: string | null } | null;
}
interface PeerRichTurn {
  role: string;
  content: string;
  thinking?: string | null;
  toolUses?: PeerToolCallView[];
  timestamp?: string | null;
  streaming?: boolean;
}
interface PeerTranscriptView {
  peer: string;
  source: string;
  sourceDisplayName: string;
  title: string;
  workingDirectory?: string | null;
  projectName?: string | null;
  sessionId: string;
  turns: PeerRichTurn[];
  totalTurns: number;
  startIndex: number;
  hasMore: boolean;
  nextBefore?: number | null;
  externallyActive: boolean;
  activeReason?: string | null;
  fingerprint?: string | null;
  metadata?: {
    source?: string;
    sourceDisplayName?: string;
    provider?: string | null;
    model?: string | null;
    thinkingLevel?: string | null;
    route?: string | null;
    gitBranch?: string | null;
  } | null;
}
interface PeerResumeResponse {
  project: WorkspaceProject;
  chat: WorkspaceChat;
  reused: boolean;
  turnsImported: number;
  peer: string;
  remoteSessionId: string;
  source: string;
  remoteWorkingDirectory?: string | null;
}

/** Each mounted pane owns its transport/state; hiding it never cancels its run. */
@Component({
  selector: 'app-workspace-chat-pane', standalone: false,
  providers: [LocalAgentChatService, AgentService, FolderService, ConversationalRagService],
  template: `<app-unified-chat [workingDirectory]="project.workingDirectory"
    [workspaceChat]="chat" [viewActive]="active" (workspaceNewChat)="newChatRequested.emit()"
    (cliAuthRequested)="cliAuthRequested.emit($event)"></app-unified-chat>`,
  styles: [':host { display:block; height:100%; min-height:0; }',
    '@media(max-width:768px), (max-height:560px) { :host { height:auto; } }']
})
export class WorkspaceChatPaneComponent implements AfterViewInit {
  @Input() project!: WorkspaceProject;
  @Input() chat!: WorkspaceChat;
  @Input() active = true;
  @Output() newChatRequested = new EventEmitter<void>();
  @Output() cliAuthRequested = new EventEmitter<string>();
  @ViewChild(UnifiedChatComponent) view?: UnifiedChatComponent;
  /**
   * A new chat view starts loading while the workspace is mid-check, after its tabs already read this pane.
   * Its state is published from the next pass, so the tabs never see a value change within one check (NG0100).
   */
  private rendered = false;
  constructor(private cdr: ChangeDetectorRef) {}
  ngAfterViewInit(): void { Promise.resolve().then(() => { this.rendered = true; this.cdr.markForCheck(); }); }
  get busy(): boolean { return this.rendered && !!this.view?.lifecycleBusy; }
  get activity(): ChatActivity { return (this.rendered && this.view?.activityIndicator) || IDLE_CHAT_ACTIVITY; }
}

@Component({
  selector: 'app-chat-workspace', standalone: false,
  template: `
    <p *ngIf="loading" role="status">Loading chats…</p>
    <p *ngIf="!loading && !enabled && error" role="alert">{{ error }}</p>
    <!-- Hosted/single-folder launches keep their original chat without granting folder management. -->
    <app-unified-chat #singleChat *ngIf="!loading && !enabled && !error" (cliAuthRequested)="openCliAuth($event)"></app-unified-chat>
    <div class="workspace" *ngIf="enabled" [class.sidebar-collapsed]="sidebarCollapsed" (keydown.escape)="closeFolders()">
      <div class="mobile-folder-toolbar">
        <button #folderToggle mat-stroked-button type="button" class="mobile-drawer-btn" (click)="foldersOpen = !foldersOpen"
          aria-controls="workspace-folders" [attr.aria-expanded]="foldersOpen">
          <mat-icon>menu</mat-icon> Chats
        </button>
        <span class="mobile-active-title" *ngIf="activeChatName" [title]="activeChatName">{{ activeChatName }}</span>
        <button *ngIf="activeProject" mat-icon-button type="button" class="mobile-new-chat-btn"
          (click)="beginDefaultChat()" [disabled]="saving || activeProject.available === false"
          aria-label="New chat" title="New chat"><mat-icon>add</mat-icon></button>
      </div>
      <button type="button" class="folder-backdrop" [class.visible]="foldersOpen"
        tabindex="-1" aria-label="Close chat folders" (click)="closeFolders()"></button>
      <div class="sidebar-expand-rail" *ngIf="sidebarCollapsed">
        <button mat-icon-button type="button" class="expand-sidebar-btn" (click)="sidebarCollapsed = false"
          aria-label="Show chat history sidebar" title="Show chat history sidebar">
          <mat-icon>chevron_right</mat-icon>
        </button>
        <button *ngIf="activeProject" mat-icon-button type="button" (click)="beginDefaultChat()"
          [disabled]="saving || activeProject.available === false"
          aria-label="New chat" title="New chat">
          <mat-icon>add</mat-icon>
        </button>
      </div>
      <aside id="workspace-folders" [class.mobile-open]="foldersOpen" [class.desktop-collapsed]="sidebarCollapsed" aria-label="Chat history and open chats">
        <div class="sidebar-top-bar">
          <button mat-flat-button color="primary" type="button" class="primary-new-chat"
            *ngIf="activeProject" (click)="beginDefaultChat()" [disabled]="saving || activeProject.available === false"
            title="Start a new chat; open chats keep running">
            <mat-icon>add</mat-icon> New chat
          </button>
          <a mat-flat-button color="primary" class="primary-new-chat" *ngIf="!activeProject"
            routerLink="/single-chat" data-testid="sidebar-adhoc-chat-btn"
            title="Start a quick ad-hoc chat not tied to a project folder">
            <mat-icon>add</mat-icon> New chat
          </a>
          <div class="sidebar-top-actions">
            <button mat-icon-button type="button" class="sidebar-icon-btn"
              (click)="openFolderDialog(false)" [disabled]="saving"
              data-testid="workspace-open-folder-dialog"
              aria-label="Open or add project folder"
              title="Browse host folders to add an existing or new project folder"><mat-icon>create_new_folder</mat-icon></button>
            <button mat-icon-button type="button" class="sidebar-icon-btn"
              (click)="openFolderDialog(true)" [disabled]="saving"
              data-testid="workspace-new-folder-dialog"
              aria-label="Create new project folder"
              title="Browse host folders and create a new project folder"><mat-icon>add_box</mat-icon></button>
            <button mat-icon-button type="button" class="sidebar-icon-btn"
              (click)="toggleOpenByIdForm()" [disabled]="saving"
              data-testid="workspace-open-by-id-btn"
              aria-label="Open chat by ID or link"
              title="Open a chat directly by chat ID, Web Harness URL, or kompile:// link"><mat-icon>link</mat-icon></button>
            <a mat-icon-button class="sidebar-icon-btn" routerLink="/single-chat"
              aria-label="Single chat view" title="Switch to single chat view"><mat-icon>chat_bubble_outline</mat-icon></a>
            <button mat-icon-button type="button" class="collapse-sidebar-btn" (click)="sidebarCollapsed = true"
              aria-label="Collapse sidebar" title="Collapse chat history sidebar"><mat-icon>chevron_left</mat-icon></button>
            <button mat-icon-button type="button" class="close-folders" aria-label="Close chat folders"
              (click)="closeFolders()"><mat-icon>close</mat-icon></button>
          </div>
        </div>
        <div class="sidebar-connect-row">
          <button mat-stroked-button type="button" class="connect-project-btn"
            (click)="openResumeDialog()" [disabled]="saving || !!newChatProject"
            data-testid="sidebar-resume-chat-btn"
            title="Search and resume a previous Kompile or third-party CLI chat">
            <mat-icon>history</mat-icon> Resume chat…
          </button>
          <button mat-stroked-button type="button" class="connect-project-btn"
            (click)="openFolderDialog(false)" [disabled]="saving"
            data-testid="sidebar-connect-project-btn"
            title="Browse host directories to connect an existing project directory or create a new one">
            <mat-icon>create_new_folder</mat-icon> Connect project directory…
          </button>
        </div>
        <form *ngIf="projectForm === 'existing'" class="folder-form" (ngSubmit)="addProject()">
          <label for="workspace-directory">Existing folder</label>
          <input id="workspace-directory" name="directory" [(ngModel)]="directory" placeholder="/absolute/project/path" required>
          <div class="form-actions">
            <button mat-flat-button color="primary" type="submit" [disabled]="saving || !directory.trim()">Add folder</button>
            <button mat-stroked-button type="button" (click)="openFolderDialog(false)" [disabled]="saving || browseLoading"
              title="Browse directories on the host">Browse…</button>
            <button mat-button type="button" (click)="projectForm = ''; browseResult = null">Cancel</button>
          </div>
          <div class="folder-browser" *ngIf="browseLoading || browseResult || browseError" data-testid="folder-browser">
            <p *ngIf="browseLoading" class="status-note" role="status">Loading folders…</p>
            <p *ngIf="browseError" role="alert">{{ browseError }}</p>
            <ng-container *ngIf="browseResult as browsed">
              <div class="browse-current">
                <button mat-icon-button type="button" *ngIf="browsed.parent" (click)="browseFolder(browsed.parent)"
                  [disabled]="browseLoading" aria-label="Parent folder" title="Go up to {{ browsed.parent }}"><mat-icon>arrow_upward</mat-icon></button>
                <span class="browse-path" [title]="browsed.path">{{ browsed.path }}</span>
                <button mat-button type="button" class="browse-use-btn" (click)="loadProjectFolder(browsed.path)" [disabled]="saving">Load</button>
              </div>
              <div class="browse-list" *ngIf="browsed.directories.length">
                <button mat-button type="button" class="browse-entry" *ngFor="let entry of browsed.directories"
                  (click)="browseFolder(entry.path)" [title]="entry.path">
                  <mat-icon class="browse-icon">{{ entry.gitRepo ? 'source' : 'folder' }}</mat-icon>
                  <span class="browse-name">{{ entry.name }}</span>
                </button>
              </div>
              <small class="empty-folder-note" *ngIf="!browsed.directories.length">No subfolders here.</small>
            </ng-container>
          </div>
        </form>
        <form *ngIf="projectForm === 'new'" class="folder-form" (ngSubmit)="createProject()">
          <label for="workspace-parent">Existing parent folder</label>
          <input id="workspace-parent" name="parentDirectory" [(ngModel)]="parentDirectory" placeholder="/absolute/parent/path" required>
          <label for="workspace-name">New project folder name</label>
          <input id="workspace-name" name="projectName" [(ngModel)]="projectName" placeholder="my-project" maxlength="128" required>
          <small>Creates a new folder without changing existing files.</small>
          <div class="form-actions">
            <button mat-flat-button color="primary" type="submit" [disabled]="saving || !parentDirectory.trim() || !projectName.trim()">Create</button>
            <button mat-stroked-button type="button" (click)="pickParentDirectory()" [disabled]="saving"
              title="Browse host folders to choose the parent directory">Browse…</button>
            <button mat-button type="button" (click)="projectForm = ''">Cancel</button>
          </div>
        </form>
        <form *ngIf="projectForm === 'open-id'" class="folder-form" (ngSubmit)="submitOpenChatById()" data-testid="open-by-id-form">
          <label for="workspace-open-chat-id">Open chat by ID or link</label>
          <input id="workspace-open-chat-id" name="openChatInput" [(ngModel)]="openChatInput"
            placeholder="chat-id, http://…/#/chat/…, or kompile://chat/…" required>
          <small>Paste a chat ID, shared web URL, or kompile:// deep link.</small>
          <div class="form-actions">
            <button mat-flat-button color="primary" type="submit" [disabled]="saving || !openChatInput.trim()">Open</button>
            <button mat-button type="button" (click)="projectForm = ''; openChatInput = ''">Cancel</button>
          </div>
        </form>
        <div class="public-share-banner" *ngIf="lastPublicShare as pub" role="status" data-testid="public-share-banner">
          <div class="public-share-title">
            <mat-icon class="public-share-icon">public</mat-icon>
            <span>Read-only link ready</span>
          </div>
          <a class="public-share-url" [href]="pub.url" target="_blank" rel="noopener noreferrer" data-testid="public-share-url">{{ pub.url }}</a>
          <div class="public-share-actions">
            <button mat-button type="button" (click)="copyPublicShareUrl(pub.url)" data-testid="public-share-copy-btn">Copy</button>
            <button mat-button type="button" color="warn" (click)="revokePublicShare(pub.shareId)" [disabled]="publicSharing" data-testid="public-share-revoke-btn">Revoke</button>
            <button mat-button type="button" (click)="lastPublicShare = null">Dismiss</button>
          </div>
        </div>
        <p class="status-note" role="status" *ngIf="shareNotice" data-testid="share-link-notice">{{ shareNotice }}</p>
        <p role="alert" *ngIf="error">{{ error }}</p>
        <div class="chat-search">
          <div class="search-input-wrap">
            <mat-icon class="search-prefix-icon">search</mat-icon>
            <input id="workspace-chat-search" type="search" [(ngModel)]="titleSearch" aria-label="Search chat titles" placeholder="Search chats…">
            <button mat-button type="button" class="clear-search-btn" *ngIf="titleSearch" (click)="titleSearch = ''" aria-label="Clear search">Clear</button>
          </div>
        </div>
        <!-- Open chat tabs moved to the left sidebar for a unified ChatGPT/Claude-style rail -->
        <div class="open-chats-section" *ngIf="opened.length">
          <div class="sidebar-group-heading">Open chats ({{ opened.length }})</div>
          <nav aria-label="Open chats" class="left-chat-tabs">
            <span *ngFor="let item of orderedOpened; trackBy: trackChat" class="open-tab-item" [class.selected-tab]="activeId === item.chat.id">
              <button mat-button type="button" class="tab-btn" (click)="open(item.project, item.chat)" [class.selected]="activeId === item.chat.id"
                [title]="item.project.name + ' / ' + item.chat.name + ' (' + item.project.workingDirectory + ')'">
                <span class="tab-text">
                  <span class="tab-name">{{ item.chat.name }}</span>
                  <span class="tab-project">{{ item.project.name }}</span>
                </span>
                <app-chat-activity-indicator [activity]="activity(item.chat.id)"></app-chat-activity-indicator>
              </button>
              <button mat-icon-button type="button" class="copy-chat-link"
                (click)="createPublicShare(item.project, item.chat, $event)"
                [disabled]="publicSharing"
                [attr.data-testid]="'public-share-chat-' + item.chat.id"
                aria-label="Create public read-only share link"
                title="Create a read-only public share URL for this chat">
                <mat-icon>public</mat-icon>
              </button>
              <button mat-icon-button type="button" class="copy-chat-link"
                (click)="copyChatLink(item.chat.id, undefined, $event)"
                [attr.data-testid]="'copy-chat-link-' + item.chat.id"
                aria-label="Copy chat link"
                [title]="copiedLinkId === item.chat.id ? 'Copied link!' : 'Copy shareable link to this chat'">
                <mat-icon>{{ copiedLinkId === item.chat.id ? 'check' : 'link' }}</mat-icon>
              </button>
              <!-- disabledInteractive keeps the reason visible on a running chat; close() re-checks busy(). -->
              <button mat-icon-button type="button" class="close-chat" disabledInteractive (click)="close(item.chat.id)"
                [disabled]="busy(item.chat.id)" aria-label="Close chat"
                [title]="busy(item.chat.id) ? 'Stop the running chat before closing it' : 'Close this chat; it stays listed in history'"><mat-icon>close</mat-icon></button>
            </span>
          </nav>
        </div>
        <div class="history-scroll">
          <div class="sidebar-group-heading history-heading">History</div>
          <section *ngFor="let project of projects; trackBy: trackProject" class="project-group" [class.project-offline]="project.available === false">
            <details class="project-group-details" [open]="!projectCollapsed(project)" (toggle)="rememberProjectCollapse(project, $event)">
              <summary class="project-header">
                <ng-container *ngIf="projectActiveBreakdown(project) as projectActive">
                  <mat-icon class="project-folder-icon">{{ project.available === false ? 'folder_off' : 'folder' }}</mat-icon>
                  <span class="project-title-block" [title]="project.workingDirectory">
                    <h3>{{ project.name }}<span *ngIf="project.available === false" class="offline-tag"> (offline)</span></h3>
                    <small class="project-path">{{ project.workingDirectory }}</small>
                    <span *ngIf="projectActive.sources.length" class="project-active-locations"
                      [attr.data-testid]="'project-active-locations-' + project.id">
                      <button *ngFor="let loc of projectActive.sources" type="button" class="active-location-chip"
                        (click)="revealActiveSource(project, loc.source, $event)"
                        [title]="loc.count + ' active in ' + loc.name + ' — click to expand'">
                        <span class="source-dot" [style.background]="sourceDotColor(loc.source)"></span>
                        <span>{{ loc.name }} ({{ loc.count }})</span>
                      </button>
                    </span>
                  </span>
                  <span *ngIf="projectActive.total > 0" class="project-active-count"
                    [attr.data-testid]="'project-active-count-' + project.id"
                    [title]="projectActive.total + ' active chat' + (projectActive.total === 1 ? '' : 's') + ' with running process'">
                    <span class="active-pulse-dot" aria-hidden="true"></span>{{ projectActive.total }} active
                  </span>
                  <span class="source-count project-total-count"
                    [title]="projectTotalChatCount(project) + ' total chat' + (projectTotalChatCount(project) === 1 ? '' : 's')">{{ projectTotalChatCount(project) }}</span>
                  <div class="project-header-actions">
                    <button mat-icon-button type="button" class="project-action-btn" (click)="$event.stopPropagation(); $event.preventDefault(); beginChat(project)"
                      [disabled]="saving || project.available === false"
                      aria-label="New chat in project" title="New chat in {{ project.name }}"><mat-icon>add</mat-icon></button>
                    <button mat-icon-button type="button" class="project-action-btn" (click)="$event.stopPropagation(); $event.preventDefault(); refreshNativeFolders(project)"
                      [disabled]="nativeLoading || saving || project.available === false"
                      aria-label="Refresh vendor chats" title="Refresh vendor chats for {{ project.name }}"><mat-icon>sync</mat-icon></button>
                    <button mat-icon-button type="button" class="project-action-btn project-remove-btn" (click)="$event.stopPropagation(); $event.preventDefault(); removeProject(project)"
                      [disabled]="saving || projectBusy(project)"
                      aria-label="Remove project from sidebar"
                      [title]="projectBusy(project) ? 'Stop running chats in this project before removing it' : 'Remove ' + project.name + ' from sidebar (files on disk are untouched)'"><mat-icon>delete_outline</mat-icon></button>
                  </div>
                </ng-container>
              </summary>
              <div class="project-body">
                <small *ngIf="project.available === false" class="empty-folder-note" role="status">Folder is no longer available on disk.</small>
                <details *ngIf="showKompileFolder(project)" class="vendor-folder kompile-folder" [open]="!vendorCollapsed(project.id, 'kompile')"
                  (toggle)="rememberVendorCollapse(project.id, 'kompile', $event)">
                  <summary>
                    <span class="source-dot" [style.background]="sourceDotColor('kompile')"></span>
                    <span class="source-label">Kompile</span>
                    <span *ngIf="vendorActiveCount(project, 'kompile') as activeCount" class="vendor-active-count">{{ activeCount }} active</span>
                    <span class="source-count">{{ workspaceChats(project).length }}{{ titleSearch.trim() ? ' / ' + workspaceChatCount(project) : '' }}</span>
                  </summary>
                  <ng-container *ngFor="let chat of visibleWorkspaceChats(project); trackBy: trackWorkspaceChat">
                    <div class="chat-row" [class.active-row]="activeId === chat.id">
                      <button mat-button type="button" class="chat" (click)="open(project, chat)"
                        [class.selected]="activeId === chat.id" [attr.aria-pressed]="activeId === chat.id"
                        [title]="chat.name">
                        <span class="chat-item-body">
                          <span class="chat-title">{{ chat.name }}</span>
                          <span class="chat-subline" *ngIf="routeLabel(chat) as route" data-testid="chat-route">{{ route }}</span>
                        </span>
                        <app-chat-activity-indicator [activity]="activity(chat.id)"></app-chat-activity-indicator>
                      </button>
                      <button mat-icon-button type="button" class="rename-trigger" (click)="startRename(chat)" [disabled]="saving"
                        aria-label="Rename chat" title="Rename chat"><mat-icon>edit</mat-icon></button>
                      <form class="rename-chat" *ngIf="editingId === chat.id" (ngSubmit)="rename(project, chat)">
                        <label [for]="'chat-title-' + chat.id">Chat title</label>
                        <textarea [id]="'chat-title-' + chat.id" name="title" [(ngModel)]="editingTitle" required></textarea>
                        <div class="form-actions">
                          <button mat-button type="submit" [disabled]="saving || !editingTitle.trim()">Save</button>
                          <button mat-button type="button" (click)="editingId = ''" [disabled]="saving">Cancel</button>
                        </div>
                      </form>
                    </div>
                  </ng-container>
                  <button mat-button type="button" class="show-more-chats-btn"
                    *ngIf="hiddenWorkspaceChatCount(project) > 0"
                    (click)="showMoreChats(project.id, 'kompile')">
                    Show more ({{ hiddenWorkspaceChatCount(project) }} more)
                  </button>
                  <small class="empty-folder-note" *ngIf="!workspaceChats(project).length" role="status">{{ titleSearch.trim() ? 'No matching chat titles.' : 'No Kompile chats yet.' }}</small>
                </details>
                <p *ngIf="nativeLoading" class="status-note" role="status">Loading vendor folders…</p>
                <p *ngIf="nativeError" role="alert">{{ nativeError }}</p>
                <details *ngFor="let folder of visibleNativeFolders(project); trackBy: trackVendor" class="vendor-folder native-folder"
                  [open]="!vendorCollapsed(project.id, folder.source)" (toggle)="rememberVendorCollapse(project.id, folder.source, $event)"
                  [attr.aria-busy]="folder.loading">
                  <summary>
                    <span class="source-dot" [style.background]="sourceDotColor(folder.source)"></span>
                    <span class="source-label">{{ folder.name }}</span>
                    <span *ngIf="vendorActiveCount(project, folder.source) as activeCount" class="vendor-active-count">{{ activeCount }} active</span>
                    <span class="source-count">{{ folder.loading ? '…' : nativeChats(folder).length + (titleSearch.trim() ? ' / ' + folder.chats.length : '') }}</span>
                    <button mat-icon-button type="button" class="vendor-config-btn"
                      (click)="$event.stopPropagation(); $event.preventDefault(); openCliAuth(undefined, 'harnesses', folder.source)"
                      [attr.data-testid]="'vendor-config-btn-' + folder.source"
                      [attr.aria-label]="'Locate or configure ' + folder.name + ' install and chat path'"
                      [title]="'Locate ' + folder.name + ' install or chat directory & pull metadata'">
                      <mat-icon>tune</mat-icon>
                    </button>
                    <span class="sr-only" *ngIf="folder.loading"> — Loading chats…</span>
                  </summary>
                  <p *ngIf="folder.loading" class="status-note" role="status">Loading {{ folder.name }} chats…</p>
                  <p *ngIf="folder.error" role="alert">{{ folder.error }}</p>
                  <button *ngIf="!folder.loading && !nativeChats(folder).length && !titleSearch.trim()"
                    mat-stroked-button type="button" class="empty-vendor-configure-btn"
                    [attr.data-testid]="'empty-vendor-configure-' + folder.source"
                    (click)="openCliAuth(undefined, 'harnesses', folder.source)"
                    [title]="'Specify ' + folder.name + ' install location or chat data folder to probe and pull chats'">
                    <mat-icon>folder_open</mat-icon>
                    <span>Locate {{ folder.name }} install / pull chats…</span>
                  </button>
                  <small class="empty-folder-note" *ngIf="!folder.loading && !nativeChats(folder).length && !folder.error && titleSearch.trim()" role="status">No matching chat titles.</small>
                  <button mat-button type="button" class="chat native-chat" *ngFor="let chat of visibleNativeChats(project.id, folder); trackBy: trackNativeChat"
                    [disabled]="saving" (click)="openNative(folder, chat, project)" [title]="chat.title || chat.sessionId">
                    <span class="chat-item-body">
                      <span class="chat-title">{{ chat.title || chat.sessionId }}</span>
                      <span class="chat-subline" *ngIf="nativeChatMetaLabel(chat) as meta" data-testid="native-chat-meta">{{ meta }}</span>
                    </span>
                    <ng-container *ngIf="nativeChatActivity(folder, chat) as nativeAct">
                      <app-chat-activity-indicator *ngIf="nativeAct.active || nativeAct.tone === 'recent'" [activity]="nativeAct"></app-chat-activity-indicator>
                    </ng-container>
                  </button>
                  <button mat-button type="button" class="show-more-chats-btn"
                    *ngIf="hiddenNativeChatCount(project.id, folder) > 0"
                    (click)="showMoreChats(project.id, folder.source)">
                    Show more ({{ hiddenNativeChatCount(project.id, folder) }} more)
                  </button>
                </details>
                <small class="empty-folder-note" *ngIf="projectHasNoVisibleVendors(project)" role="status">No chats in this project yet.</small>
                <button mat-button type="button" class="empty-vendors-toggle" *ngIf="hasToggleableEmptyVendors(project)"
                  (click)="toggleEmptyVendors(project.id)">
                  {{ showEmptyVendors[project.id] ? 'Hide empty vendors' : 'Show ' + hiddenEmptyVendorCount(project) + ' empty vendor' + (hiddenEmptyVendorCount(project) === 1 ? '' : 's') }}
                </button>
              </div>
            </details>
          </section>
          <details class="peer-chats-section" *ngIf="peerFolders.length"
            [open]="peerSectionExpanded" (toggle)="peerSectionExpanded = $any($event.target).open"
            data-testid="peer-chats-section">
            <summary class="discovered-header peer-section-header">
              <mat-icon class="discovered-icon">hub</mat-icon>
              <span>Peer chats</span>
              <span class="source-count">{{ totalPeerChatCount }}</span>
              <button mat-icon-button type="button" class="peer-refresh-btn"
                (click)="refreshAllPeerFolders($event)" [disabled]="peerSourcesLoading"
                aria-label="Refresh peer chats" title="Refresh peer chats">
                <mat-icon>refresh</mat-icon>
              </button>
            </summary>
            <div class="peer-folders-list">
              <details class="vendor-folder peer-folder" *ngFor="let pf of peerFolders; trackBy: trackPeerFolder"
                [open]="peerFolderOpen[pf.name] !== false"
                (toggle)="onPeerFolderToggle(pf, $event)"
                [attr.data-testid]="'peer-folder-' + pf.name">
                <summary [title]="pf.hostname || pf.address || pf.name">
                  <span class="source-dot" [style.background]="pf.inboundOnly ? '#9ca3af' : (pf.error ? '#ef4444' : '#0ea5e9')" aria-hidden="true"></span>
                  <span class="vendor-name">{{ pf.name }}</span>
                  <span class="peer-badge muted" *ngIf="pf.inboundOnly">inbound</span>
                  <span class="source-count" *ngIf="!pf.inboundOnly">{{ filteredPeerChats(pf).length }}</span>
                  <button mat-icon-button type="button" class="peer-refresh-btn" *ngIf="!pf.inboundOnly"
                    (click)="refreshPeerFolder(pf, true, $event)" [disabled]="pf.loading"
                    [attr.aria-label]="'Refresh chats from ' + pf.name" title="Refresh peer">
                    <mat-icon>refresh</mat-icon>
                  </button>
                </summary>
                <div class="peer-folder-body">
                  <small class="status-note" *ngIf="pf.inboundOnly" role="status">
                    Connected inbound without a listener. Start a peer listener on {{ pf.name }} to browse its chats.
                  </small>
                  <small class="status-note" *ngIf="!pf.inboundOnly && pf.loading && !pf.chats.length" role="status">
                    Loading chats from {{ pf.name }}…
                  </small>
                  <small class="status-note peer-error-note" *ngIf="pf.error" role="status">
                    {{ pf.error }}
                  </small>
                  <small class="empty-folder-note" *ngIf="!pf.inboundOnly && !pf.loading && !pf.error && pf.loaded && !filteredPeerChats(pf).length" role="status">
                    {{ titleSearch.trim() ? 'No matching peer chats.' : 'No chats found on this peer.' }}
                  </small>
                  <div class="chat-row peer-chat-row" *ngFor="let chat of filteredPeerChats(pf); trackBy: trackPeerChat">
                    <button mat-button type="button" class="chat peer-chat-btn"
                      [class.selected]="isBrowsingPeerChat(chat)"
                      (click)="browsePeerChat(chat)"
                      [title]="'Browse ' + chat.title + ' on ' + chat.peer"
                      [attr.data-testid]="'peer-chat-' + chat.peer + '-' + chat.sessionId">
                      <span class="source-dot" [style.background]="sourceDotColor(chat.source)" aria-hidden="true"></span>
                      <span class="chat-label-block">
                        <span class="chat-title-row">
                          <span class="chat-title">{{ chat.title }}</span>
                          <span class="peer-live-dot" *ngIf="chat.liveActive" [title]="chat.activeReason || 'Active on peer'" aria-label="Active on peer"></span>
                        </span>
                        <small class="chat-subline">{{ peerChatSubline(chat) }}</small>
                      </span>
                    </button>
                    <button mat-icon-button type="button" class="peer-resume-icon-btn"
                      [disabled]="peerResuming || !availableProjects.length"
                      (click)="resumePeerChat(chat, undefined, false, $event)"
                      [attr.aria-label]="'Resume ' + chat.title + ' locally'"
                      title="Resume this chat locally"
                      [attr.data-testid]="'peer-chat-quick-resume-' + chat.sessionId">
                      <mat-icon>play_arrow</mat-icon>
                    </button>
                  </div>
                </div>
              </details>
            </div>
          </details>
          <details class="discovered-projects-section" *ngIf="unregisteredDiscoveredProjects.length"
            [open]="!projects.length || discoveredExpanded" (toggle)="discoveredExpanded = $any($event.target).open"
            data-testid="discovered-projects-section">
            <summary class="discovered-header">
              <mat-icon class="discovered-icon">travel_explore</mat-icon>
              <span>Code folders (.kompile)</span>
              <span class="source-count">{{ unregisteredDiscoveredProjects.length }}</span>
            </summary>
            <div class="discovered-list">
              <button mat-button type="button" class="discovered-item"
                *ngFor="let folder of unregisteredDiscoveredProjects; trackBy: trackDiscovered"
                [disabled]="saving" (click)="loadProjectFolder(folder.workingDirectory)"
                [title]="'Load ' + folder.workingDirectory + ' (' + folder.source + ')'">
                <mat-icon class="discovered-item-icon">folder_open</mat-icon>
                <span class="discovered-item-text">
                  <span class="discovered-item-name">{{ folder.name }}</span>
                  <small class="discovered-item-path">{{ folder.workingDirectory }}</small>
                </span>
                <span class="discovered-load-tag">Load</span>
              </button>
            </div>
          </details>
        </div>
      </aside>
      <main>
        <div *ngIf="!opened.length && !peerPreview && !peerPreviewLoading" class="empty">
          <p>Select a chat from the sidebar or click <strong>New chat</strong> to begin.</p>
          <div class="empty-actions">
            <a mat-flat-button color="primary" routerLink="/single-chat"
              data-testid="empty-adhoc-chat-btn"
              title="Start a quick chat not tied to a project folder">
              <mat-icon>add</mat-icon> New ad-hoc chat
            </a>
            <button mat-stroked-button color="primary" type="button" (click)="openFolderDialog()" [disabled]="saving"
              data-testid="empty-open-folder-btn">
              <mat-icon>create_new_folder</mat-icon> Open / Add Project Folder…
            </button>
          </div>
          <div *ngIf="unregisteredDiscoveredProjects.length" class="empty-discovered">
            <p class="empty-discovered-heading">Or open a code folder discovered under <code>~/.kompile</code>:</p>
            <div class="empty-discovered-chips">
              <button mat-stroked-button type="button"
                *ngFor="let folder of unregisteredDiscoveredProjects.slice(0, 8); trackBy: trackDiscovered"
                [disabled]="saving" (click)="loadProjectFolder(folder.workingDirectory)"
                [title]="folder.workingDirectory">
                <mat-icon>folder_open</mat-icon> {{ folder.name }}
              </button>
            </div>
          </div>
        </div>
        <section *ngIf="peerPreview || peerPreviewLoading || peerPreviewError" class="peer-browser-pane" data-testid="peer-browser-pane">
          <header class="peer-browser-header">
            <div class="peer-browser-title-group">
              <div class="peer-browser-badges">
                <span class="peer-pill"><mat-icon>hub</mat-icon> {{ peerPreviewTarget?.peer || peerPreview?.peer }}</span>
                <span class="peer-pill muted" *ngIf="(peerPreview?.sourceDisplayName || peerPreviewTarget?.sourceDisplayName)">
                  {{ peerPreview?.sourceDisplayName || peerPreviewTarget?.sourceDisplayName }}
                </span>
                <button type="button" class="peer-pill peer-tail-toggle"
                  *ngIf="peerPreview"
                  [class.live]="peerPreviewLiveTailing && (peerPreview.externallyActive || isPeerPreviewTailStreaming())"
                  [class.muted]="!peerPreviewLiveTailing"
                  (click)="togglePeerPreviewLiveTailing()"
                  data-testid="peer-live-tail-toggle"
                  [title]="peerPreviewLiveTailing ? 'Click to pause live tailing' : 'Click to resume live tailing'">
                  {{ peerPreviewLiveLabel() }}
                </button>
              </div>
              <h3 class="peer-browser-title">{{ peerPreview?.title || peerPreviewTarget?.title || 'Peer chat' }}</h3>
              <div class="peer-browser-meta">
                <span *ngIf="peerPreview?.workingDirectory || peerPreviewTarget?.workingDirectory"
                  [title]="peerPreview?.workingDirectory || peerPreviewTarget?.workingDirectory || ''">
                  Folder: <code>{{ peerPreview?.projectName || peerPreviewTarget?.projectName || peerPreview?.workingDirectory }}</code>
                </span>
                <span *ngIf="peerPreview?.metadata?.model">Model: <code>{{ peerPreview?.metadata?.model }}</code></span>
                <span *ngIf="peerPreview?.metadata?.gitBranch">Branch: <code>{{ peerPreview?.metadata?.gitBranch }}</code></span>
                <span *ngIf="peerPreview">{{ peerPreview.totalTurns }} turn{{ peerPreview.totalTurns === 1 ? '' : 's' }}</span>
              </div>
            </div>
            <div class="peer-browser-actions">
              <label class="peer-target-label" *ngIf="availableProjects.length">
                <span>Resume in:</span>
                <select [(ngModel)]="peerResumeProjectId" [disabled]="peerResuming" data-testid="peer-resume-project-select">
                  <option *ngFor="let proj of availableProjects; trackBy: trackProject" [value]="proj.id">
                    {{ proj.name }}
                  </option>
                </select>
              </label>
              <button mat-flat-button color="primary" type="button"
                *ngIf="peerPreviewTarget"
                (click)="resumePeerChat(peerPreviewTarget, peerResumeProjectId, false)"
                [disabled]="peerResuming || !availableProjects.length"
                data-testid="peer-resume-btn">
                <mat-icon>play_arrow</mat-icon> {{ peerResuming ? 'Resuming…' : 'Resume here' }}
              </button>
              <button mat-stroked-button type="button"
                *ngIf="peerPreviewTarget && availableProjects.length"
                (click)="resumePeerChat(peerPreviewTarget, peerResumeProjectId, true)"
                [disabled]="peerResuming"
                title="Create a fresh local copy instead of reopening an existing resumed continuation"
                data-testid="peer-fork-btn">
                Fork copy
              </button>
              <button mat-icon-button type="button"
                *ngIf="peerPreviewTarget"
                (click)="createPeerPublicShare(peerPreviewTarget, $event)"
                [disabled]="publicSharing"
                data-testid="peer-public-share-btn"
                aria-label="Create public read-only share link for peer chat"
                title="Create a read-only public share URL for this peer chat">
                <mat-icon>public</mat-icon>
              </button>
              <button mat-icon-button type="button"
                *ngIf="peerPreviewTarget"
                (click)="copyChatLink(peerPreviewTarget.sessionId, { peer: peerPreviewTarget.peer, source: peerPreviewTarget.source, mode: 'preview' }, $event)"
                data-testid="peer-copy-link-btn"
                aria-label="Copy peer chat link"
                [title]="copiedLinkId === peerPreviewTarget.sessionId ? 'Copied link!' : 'Copy shareable link to this peer chat'">
                <mat-icon>{{ copiedLinkId === peerPreviewTarget.sessionId ? 'check' : 'link' }}</mat-icon>
              </button>
              <button mat-icon-button type="button" (click)="refreshPeerPreview()" [disabled]="peerPreviewLoading"
                aria-label="Refresh peer transcript" title="Refresh">
                <mat-icon>refresh</mat-icon>
              </button>
              <button mat-icon-button type="button" (click)="closePeerPreview()"
                aria-label="Close peer transcript preview" title="Close">
                <mat-icon>close</mat-icon>
              </button>
            </div>
          </header>
          <div class="peer-browser-banner" *ngIf="!availableProjects.length">
            Add or open a local project folder in the sidebar to resume this peer chat locally.
          </div>
          <p class="status-note" *ngIf="peerPreviewLoading && !peerPreview" role="status">
            Loading transcript from peer…
          </p>
          <p *ngIf="peerPreviewError" role="alert">{{ peerPreviewError }}</p>
          <div class="peer-browser-turns-wrap" *ngIf="peerPreview">
            <div class="peer-browser-turns" #peerTurnsContainer (scroll)="onPeerPreviewScroll($event)">
              <div class="peer-load-older" *ngIf="peerPreview.hasMore && peerPreview.nextBefore != null">
                <button mat-stroked-button type="button" (click)="loadOlderPeerTurns()" [disabled]="peerPreviewLoading"
                  data-testid="peer-load-older-btn">
                  {{ peerPreviewLoading ? 'Loading…' : 'Load earlier turns' }}
                </button>
              </div>
              <p class="empty-folder-note" *ngIf="!peerPreview.turns.length">This peer chat has no recorded turns yet.</p>
              <article *ngFor="let turn of peerPreview.turns" class="peer-turn" [class.peer-turn-user]="turn.role === 'user'"
                [class.peer-turn-system]="turn.role === 'system'">
                <div class="peer-turn-header">
                  <span class="peer-turn-role">{{ turn.role === 'user' ? 'User' : (turn.role === 'system' ? 'System' : (turn.streaming ? 'Assistant (streaming)' : 'Assistant')) }}</span>
                  <small class="peer-turn-ts" *ngIf="turn.timestamp">{{ turn.timestamp }}</small>
                </div>
                <details class="peer-turn-thinking" *ngIf="turn.thinking">
                  <summary>Thinking</summary>
                  <pre>{{ turn.thinking }}</pre>
                </details>
                <div class="peer-turn-tools" *ngIf="turn.toolUses?.length">
                  <details class="peer-tool-card" *ngFor="let tc of turn.toolUses">
                    <summary>
                      <span class="peer-tool-name">{{ formatToolName(tc.detail?.displayName || tc.toolName || tc.tool) }}</span>
                      <span class="peer-tool-summary" *ngIf="peerToolSummary(tc) as summary">{{ summary }}</span>
                      <span class="peer-tool-status" [class.err]="tc.ok === false">{{ tc.ok === false ? 'failed' : (tc.status || 'done') }}</span>
                    </summary>
                    <div class="peer-tool-section" *ngIf="tc.input">
                      <div class="peer-tool-section-label">Input</div>
                      <pre>{{ tc.input }}</pre>
                    </div>
                    <div class="peer-tool-section" *ngIf="tc.detail?.preview">
                      <div class="peer-tool-section-label">Output</div>
                      <pre>{{ tc.detail?.preview }}</pre>
                    </div>
                    <div class="peer-tool-section" *ngIf="tc.detail?.error">
                      <div class="peer-tool-section-label peer-tool-err">Error</div>
                      <pre class="peer-tool-err">{{ tc.detail?.error }}</pre>
                    </div>
                    <p class="peer-tool-empty" *ngIf="!tc.input && !tc.detail?.preview && !tc.detail?.error">
                      No tool arguments or output were recorded for this call.
                    </p>
                  </details>
                </div>
                <pre class="peer-turn-content">{{ turn.content }}</pre>
              </article>
            </div>
            <button *ngIf="!peerPreviewPinnedToBottom && peerPreview.turns.length"
              mat-mini-fab color="primary" type="button" class="peer-jump-bottom-btn"
              (click)="jumpPeerPreviewToBottom()"
              data-testid="peer-jump-bottom-btn"
              aria-label="Jump to latest message" title="Jump to latest message">
              <mat-icon>arrow_downward</mat-icon>
            </button>
          </div>
          <footer class="peer-browser-footer" *ngIf="peerPreview">
            Read-only preview from peer <strong>{{ peerPreview.peer }}</strong>. Click <strong>Resume here</strong> to carry the conversation history into your local workspace and continue chatting.
          </footer>
        </section>
        <ng-container *ngFor="let item of opened; trackBy: trackChat">
          <app-workspace-chat-pane *ngIf="isHydrated(item.chat.id)"
            [style.display]="(!peerPreview && !peerPreviewLoading && !peerPreviewError && activeId === item.chat.id) ? 'block' : 'none'"
            [project]="item.project" [chat]="item.chat" [active]="!peerPreview && !peerPreviewLoading && !peerPreviewError && activeId === item.chat.id"
            (newChatRequested)="beginChat(item.project)"
            (cliAuthRequested)="openCliAuth($event)">
          </app-workspace-chat-pane>
        </ng-container>
      </main>
    </div>
    <!-- Configuration & utility tools moved below the chat input area -->
    <div class="terminal-launcher" *ngIf="!loading" aria-label="Workspace tools and configuration">
      <button *ngIf="enabled || parentDirectory" mat-stroked-button type="button" (click)="terminalMounted = true; terminalVisible = !terminalVisible"
        [attr.aria-expanded]="terminalVisible" aria-controls="workspace-cli-terminal">
        <mat-icon>terminal</mat-icon> CLI terminal
      </button>
      <button *ngIf="enabled" mat-stroked-button type="button" (click)="openFolderDialog(false)" [disabled]="saving"
        data-testid="toolbar-connect-project-btn"
        title="Connect a local project directory or create a new folder in this workspace">
        <mat-icon>create_new_folder</mat-icon> Connect Project Directory
      </button>
      <button mat-stroked-button type="button" (click)="openCliAuth()"
        title="Sign in or manage provider credentials through the local Kompile CLI">
        <mat-icon>vpn_key</mat-icon> Accounts &amp; Sign-In
      </button>
      <button mat-stroked-button type="button" (click)="openCliAuth(undefined, 'harnesses')"
        data-testid="workspace-harnesses-btn"
        title="Configure 3rd-party CLI harness install locations (Codex, Claude, Gemini, Antigravity) and chat store paths">
        <mat-icon>extension</mat-icon> Harnesses &amp; Paths
      </button>
      <a mat-stroked-button routerLink="/sources"
        title="Browse & search harness sources, external transcripts, TLS peers, and blob stores">
        <mat-icon>hub</mat-icon> Sources &amp; Peers
      </a>
      <a mat-stroked-button routerLink="/insights" [queryParams]="insightsQueryParams"
        title="Run /cost, /usage, and /dashboard queries with interactive charts and tables">
        <mat-icon>insights</mat-icon> Dashboard &amp; Cost
      </a>
      <a mat-stroked-button routerLink="/processes"
        title="Inspect and manage background processes, live logs, subagents, and runtime limits">
        <mat-icon>memory</mat-icon> Processes &amp; Subagents
      </a>
    </div>
    <app-cli-terminal-console id="workspace-cli-terminal" *ngIf="terminalMounted"
      [visible]="terminalVisible" [workingDirectory]="terminalDirectory"
      [launchRequest]="terminalLaunchRequest"
      (commandExited)="onTerminalCommandExited($event)"
      (hidden)="terminalVisible = false">
    </app-cli-terminal-console>`,
  styles: [`
    :host {
      display:flex; flex-direction:column; height:100%; min-height:0; width:100%;
      --mdc-text-button-container-height: 30px;
      --mdc-outlined-button-container-height: 30px;
      --mdc-filled-button-container-height: 32px;
      --mat-text-button-touch-target-display: none;
      --mat-outlined-button-touch-target-display: none;
      --mat-filled-button-touch-target-display: none;
      --mat-icon-button-touch-target-display: none;
    }
    /* Native inputs and scrollbars follow the page theme. */
    :host-context(body.dark-theme) { color-scheme: dark; }
    .workspace { position:relative; display:flex; flex:1; min-height:0; width:100%; }
    .terminal-launcher {
      display:flex; align-items:center; flex-wrap:nowrap; gap:4px;
      padding:2px 10px; flex-shrink:0;
      overflow-x:auto; overscroll-behavior-inline:contain; scrollbar-width:thin;
      border-top:1px solid var(--border-color, #dee2e6);
      background:var(--bg-surface, #fff);
      --mdc-outlined-button-container-height: 26px;
    }
    .terminal-launcher > button,
    .terminal-launcher > a { flex:0 0 auto; white-space:nowrap; font-size:0.78rem; }
    .folder-browser { margin-top:6px; border:1px solid var(--border-color, #dee2e6); border-radius:6px; background:var(--bg-body, #f8f9fa); padding:4px; }
    .browse-current { display:flex; align-items:center; gap:4px; padding-bottom:4px; border-bottom:1px solid var(--border-color, #dee2e6); }
    .browse-path { flex:1; min-width:0; font-size:0.72rem; color:var(--text-secondary, #6c757d); overflow:hidden; text-overflow:ellipsis; white-space:nowrap; }
    .browse-use-btn.mat-mdc-button { min-width:0; padding:0 6px; font-size:0.74rem; height:24px; }
    .browse-list { max-height:160px; overflow-y:auto; display:flex; flex-direction:column; margin-top:2px; }
    .browse-entry.mat-mdc-button { justify-content:flex-start; width:100%; min-height:26px; height:26px; padding:0 6px; font-size:0.76rem; }
    .browse-icon { font-size:15px; width:15px; height:15px; margin-right:4px; color:var(--text-secondary, #6c757d); }
    .browse-name { overflow:hidden; text-overflow:ellipsis; white-space:nowrap; }
    .discovered-projects-section { margin:8px 8px 6px; border:1px solid var(--border-color, #dee2e6); border-radius:8px; background:var(--bg-body, #f8f9fa); overflow:hidden; }
    .discovered-header { display:flex; align-items:center; gap:6px; padding:6px 8px; cursor:pointer; font-size:0.78rem; font-weight:600; color:var(--text-secondary, #6c757d); list-style:none; }
    .discovered-header::-webkit-details-marker { display:none; }
    .discovered-icon { font-size:16px; width:16px; height:16px; }
    .discovered-list { display:flex; flex-direction:column; gap:2px; padding:4px; border-top:1px solid var(--border-color, #dee2e6); background:var(--bg-surface, #fff); max-height:220px; overflow-y:auto; }
    .discovered-item.mat-mdc-button { width:100%; justify-content:flex-start; text-align:left; min-height:34px; height:auto; padding:4px 6px; line-height:1.2; }
    .discovered-item-icon { font-size:16px; width:16px; height:16px; flex-shrink:0; color:var(--text-secondary, #6c757d); margin-right:6px; }
    .discovered-item-text { display:flex; flex-direction:column; min-width:0; flex:1; }
    .discovered-item-name { font-size:0.8rem; font-weight:500; color:var(--text-primary, #212529); overflow:hidden; text-overflow:ellipsis; white-space:nowrap; }
    .discovered-item-path { font-size:0.68rem; color:var(--text-tertiary, #868e96); overflow:hidden; text-overflow:ellipsis; white-space:nowrap; }
    .discovered-load-tag { font-size:0.7rem; color:var(--color-primary, #1976d2); margin-left:6px; flex-shrink:0; }
    .empty-discovered { margin-top:14px; max-width:640px; }
    .empty-discovered-heading { font-size:0.84rem; color:var(--text-secondary, #6c757d); margin-bottom:8px; }
    .empty-discovered-chips { display:flex; flex-wrap:wrap; gap:6px; justify-content:center; }
    .mobile-folder-toolbar, .folder-backdrop, .close-folders { display:none; }
    :host > app-unified-chat { display:block; flex:1; min-height:0; }

    /* Desktop collapsed sidebar rail */
    .sidebar-expand-rail {
      display:flex; flex-direction:column; align-items:center; gap:4px;
      padding:8px 4px; flex-shrink:0;
      border-right:1px solid var(--border-color, #dee2e6);
      background:var(--bg-surface, #fff);
    }
    aside.desktop-collapsed { display:none; }

    /* Unified left chat sidebar (Open tabs + History) */
    aside {
      width:276px; flex-shrink:0; display:flex; flex-direction:column; min-height:0;
      background:var(--bg-surface, #fff);
      border-right:1px solid var(--border-color, #dee2e6);
      overflow:hidden;
    }
    aside a { color: var(--text-secondary, #6c757d); }
    .sidebar-top-bar {
      display:flex; align-items:center; gap:6px; padding:10px 10px 6px; flex-shrink:0;
    }
    .primary-new-chat { flex:1; min-width:0; justify-content:flex-start; font-weight:600; }
    .sidebar-title-fallback { flex:1; font-weight:600; font-size:0.95rem; padding-left:4px; }
    .sidebar-top-actions { display:flex; align-items:center; gap:2px; flex-shrink:0; }
    .sidebar-connect-row { display:flex; flex-direction:column; gap:6px; margin-top:2px; padding:0 10px 6px; }
    .connect-project-btn { width:100%; justify-content:flex-start; gap:6px; font-size:12px; }
    .sidebar-icon-btn.mat-mdc-icon-button.mat-mdc-button-base,
    .collapse-sidebar-btn.mat-mdc-icon-button.mat-mdc-button-base,
    .project-action-btn.mat-mdc-icon-button.mat-mdc-button-base,
    .rename-trigger.mat-mdc-icon-button.mat-mdc-button-base {
      --mdc-icon-button-state-layer-size: 28px; --mdc-icon-button-icon-size: 18px; padding: 5px;
      color: var(--text-secondary, #6c757d);
    }
    .folder-form {
      padding:8px 10px; margin:0 10px 8px; border-radius:8px;
      background:var(--bg-body, #f8f9fa); border:1px solid var(--border-color, #dee2e6);
    }
    .form-actions { display:flex; gap:6px; margin-top:4px; }
    .chat-search { padding:4px 10px 8px; flex-shrink:0; }
    .search-input-wrap {
      display:flex; align-items:center; gap:4px; padding:0 8px;
      border:1px solid var(--border-color, #dee2e6); border-radius:8px;
      background:var(--bg-body, #f8f9fa);
    }
    .search-input-wrap:focus-within { border-color:var(--color-primary, #1976d2); }
    .search-prefix-icon { font-size:17px; width:17px; height:17px; color:var(--text-tertiary, #868e96); flex-shrink:0; }
    .search-input-wrap input {
      border:0; margin:0; padding:6px 2px; background:transparent; flex:1; min-width:0; font-size:0.86rem;
    }
    .clear-search-btn { min-width:0; padding:0 6px; font-size:0.78rem; }

    .sidebar-group-heading {
      font-size:0.7rem; font-weight:700; text-transform:uppercase; letter-spacing:0.06em;
      color:var(--text-tertiary, #868e96); padding:6px 12px 4px;
    }
    .open-chats-section {
      flex-shrink:0; max-height:36%; overflow-y:auto;
      border-bottom:1px solid var(--border-color, #dee2e6);
      padding-bottom:6px;
    }
    nav.left-chat-tabs {
      display:flex; flex-direction:column; gap:2px; padding:0 8px;
    }
    .open-tab-item {
      display:flex; align-items:center; gap:2px; min-width:0; border-radius:8px;
      transition:background-color 0.15s ease;
    }
    .open-tab-item:hover { background:var(--bg-body, rgba(0, 0, 0, 0.04)); }
    .open-tab-item.selected-tab { background:var(--color-primary-light, rgba(25, 118, 210, 0.12)); }
    .tab-btn.mat-mdc-button {
      display:flex; flex:1; min-width:0; height:auto; min-height:32px;
      padding:5px 8px; justify-content:space-between; align-items:center; gap:6px;
      text-align:left; border-radius:8px; overflow:hidden;
    }
    .tab-btn ::ng-deep .mdc-button__label {
      display:flex; align-items:center; justify-content:space-between;
      gap:6px; width:100%; min-width:0; overflow:hidden;
    }
    .tab-text { display:flex; flex-direction:column; min-width:0; flex:1; overflow:hidden; }
    .tab-name {
      display:block; max-width:100%; overflow:hidden; text-overflow:ellipsis;
      white-space:nowrap; font-size:0.86rem; font-weight:500; line-height:1.25;
    }
    .tab-project {
      display:block; overflow:hidden; text-overflow:ellipsis; white-space:nowrap;
      font-size:0.72rem; color:var(--text-secondary, #6c757d); line-height:1.2;
    }

    .history-scroll { flex:1; min-height:0; overflow-y:auto; padding:4px 8px 12px; }
    .history-heading { padding-left:4px; }
    .project-group {
      margin-top:8px; border:1px solid var(--border-color, #dee2e6); border-radius:8px;
      background:var(--bg-body, #f8f9fa); overflow:hidden;
    }
    .project-group:first-of-type { margin-top:2px; }
    .project-group.project-offline { opacity:0.78; }
    .project-group-details > summary.project-header {
      display:flex; align-items:center; gap:6px; padding:6px 6px 6px 8px;
      cursor:pointer; list-style:none; user-select:none;
    }
    .project-group-details > summary.project-header::-webkit-details-marker { display:none; }
    .project-group-details > summary.project-header:hover { background:rgba(0, 0, 0, 0.03); }
    .project-folder-icon {
      font-size:17px; width:17px; height:17px; flex-shrink:0;
      color:var(--text-secondary, #6c757d);
    }
    .project-title-block { display:flex; flex-direction:column; flex:1; min-width:0; }
    .project-header h3 {
      margin:0; font-size:0.83rem; font-weight:700; color:var(--text-primary, #212529);
      overflow:hidden; text-overflow:ellipsis; white-space:nowrap; min-width:0; line-height:1.2;
    }
    .offline-tag { font-weight:500; font-size:0.74rem; color:var(--text-secondary, #6c757d); }
    .project-path {
      display:block; font-size:0.69rem; line-height:1.2;
      overflow:hidden; text-overflow:ellipsis; white-space:nowrap;
      color:var(--text-tertiary, #868e96);
    }
    .project-total-count { flex-shrink:0; }
    .project-active-count, .vendor-active-count {
      display:inline-flex; align-items:center; gap:4px; flex-shrink:0;
      font-size:0.7rem; font-weight:600; color:#9a6700;
      background:rgba(183, 121, 0, 0.14); padding:1px 6px; border-radius:10px;
      white-space:nowrap;
    }
    .active-pulse-dot {
      width:6px; height:6px; border-radius:50%; background:#d97706; flex-shrink:0;
    }
    .project-active-locations {
      display:flex; flex-wrap:wrap; gap:4px; margin-top:3px;
    }
    .active-location-chip {
      display:inline-flex; align-items:center; gap:4px;
      font-size:0.68rem; font-weight:600; line-height:1.2;
      padding:1px 6px; border-radius:999px; border:1px solid rgba(183, 121, 0, 0.35);
      background:rgba(183, 121, 0, 0.08); color:var(--text-primary, #212529);
      cursor:pointer; font-family:inherit;
    }
    .active-location-chip:hover { background:rgba(183, 121, 0, 0.18); }
    .active-location-chip .source-dot { width:6px; height:6px; }
    .project-header-actions { display:flex; align-items:center; gap:0; flex-shrink:0; }
    .project-remove-btn { opacity:0.45; }
    .project-header:hover .project-remove-btn, .project-remove-btn:focus-visible { opacity:1; }
    .vendor-config-btn { width:24px !important; height:24px !important; padding:2px !important; opacity:0.65; flex-shrink:0; }
    .vendor-config-btn mat-icon { font-size:15px; width:15px; height:15px; }
    .vendor-config-btn:hover, .vendor-config-btn:focus-visible { opacity:1; }
    .empty-vendor-configure-btn {
      width:calc(100% - 8px); margin:4px; justify-content:flex-start; gap:6px;
      font-size:0.74rem; line-height:1.25; padding:4px 8px !important; min-height:28px !important;
      white-space:normal; text-align:left;
    }
    .empty-vendor-configure-btn mat-icon { font-size:15px; width:15px; height:15px; flex-shrink:0; }
    .project-body {
      padding:2px 6px 6px; border-top:1px solid var(--border-color, #dee2e6);
      background:var(--bg-surface, #fff);
    }
    .empty-vendors-toggle.mat-mdc-button,
    .show-more-chats-btn.mat-mdc-button {
      width:100%; justify-content:flex-start; font-size:0.74rem; min-height:26px; height:26px;
      padding:0 6px; margin-top:2px; color:var(--text-tertiary, #868e96);
    }

    main { flex:1; min-width:0; min-height:0; display:flex; flex-direction:column; }
    app-workspace-chat-pane { flex:1; min-height:0; }

    .vendor-folder { margin:4px 0; border-bottom:1px solid var(--border-color, #dee2e6); padding-bottom:4px; }
    .vendor-folder:last-child { border-bottom:0; }
    .vendor-folder > summary {
      display:flex; align-items:center; gap:6px; cursor:pointer;
      font-size:0.78rem; font-weight:600; color:var(--text-secondary, #6c757d);
      padding:5px 6px; border-radius:6px; list-style:none;
    }
    .vendor-folder > summary::-webkit-details-marker { display:none; }
    .vendor-folder > summary:hover { background:var(--bg-body, rgba(0, 0, 0, 0.04)); }
    .vendor-folder > summary:focus-visible { outline:2px solid var(--color-primary, #1976d2); outline-offset:2px; }
    .source-dot { width:7px; height:7px; border-radius:50%; flex-shrink:0; }
    .source-label { flex:1; min-width:0; overflow:hidden; text-overflow:ellipsis; white-space:nowrap; }
    .source-count {
      font-size:0.72rem; font-weight:600; color:var(--text-tertiary, #868e96);
      background:var(--bg-body, #f1f3f5); padding:1px 6px; border-radius:10px;
    }
    .sr-only { position:absolute; width:1px; height:1px; overflow:hidden; clip:rect(0 0 0 0); white-space:nowrap; }

    label, input { display:block; }
    input { box-sizing:border-box; width:100%; margin:6px 0; padding:6px 8px; font:inherit;
      border:1px solid var(--border-color, #dee2e6); border-radius:6px;
      background: var(--bg-body, #f8f9fa); color: var(--text-primary, #212529); }
    input:focus { outline:none; border-color: var(--color-primary, #1976d2); }

    .chat-row {
      display:flex; flex-wrap:wrap; align-items:center; border-radius:8px; margin:1px 0;
    }
    .chat-row:hover { background:var(--bg-body, rgba(0, 0, 0, 0.04)); }
    .chat-row.active-row { background:var(--color-primary-light, rgba(25, 118, 210, 0.1)); }
    .chat.mat-mdc-button {
      display:flex; flex:1; min-width:0; height:auto; min-height:30px;
      padding:6px 8px; text-align:left; justify-content:space-between; align-items:center; gap:6px;
      white-space:normal; overflow-wrap:anywhere; border-radius:8px;
    }
    .chat-item-body { display:flex; flex-direction:column; min-width:0; flex:1; }
    .chat-title {
      font-size:0.85rem; line-height:1.3; display:-webkit-box; -webkit-line-clamp:2;
      -webkit-box-orient:vertical; overflow:hidden;
    }
    .chat-subline {
      font-size:0.72rem; color:var(--text-tertiary, #868e96);
      overflow:hidden; text-overflow:ellipsis; white-space:nowrap;
    }
    .native-chat.mat-mdc-button { width:100%; justify-content:flex-start; }
    .rename-trigger { opacity:0.55; flex-shrink:0; }
    .chat-row:hover .rename-trigger, .rename-trigger:focus-visible { opacity:1; }
    .rename-chat { width:100%; padding:4px 6px 6px; }
    textarea { box-sizing:border-box; width:100%; min-height:56px; font:inherit; background:var(--bg-body); color:var(--text-primary); }
    .empty-folder-note, .status-note {
      display:block; padding:4px 8px; margin:0; font-size:0.78rem; color:var(--text-secondary, #6c757d);
    }
    .selected.mat-mdc-button-base {
      background: var(--color-primary-light, rgba(25, 118, 210, 0.1));
      --mdc-text-button-label-text-color: var(--color-primary, #1976d2);
      --mdc-outlined-button-label-text-color: var(--color-primary, #1976d2);
      --mdc-outlined-button-outline-color: var(--color-primary, #1976d2);
    }
    .close-chat.mat-mdc-icon-button.mat-mdc-button-base,
    .copy-chat-link.mat-mdc-icon-button.mat-mdc-button-base {
      --mdc-icon-button-state-layer-size: 26px; --mdc-icon-button-icon-size: 16px; padding: 5px;
      flex-shrink:0;
    }
    .close-chat .mat-icon, .copy-chat-link .mat-icon { width: 16px; height: 16px; font-size: 16px; line-height: 16px; }
    .empty { padding:32px 24px; color: var(--text-secondary, #6c757d); font-size:0.95rem; }
    .public-share-banner {
      margin: 4px 8px; padding: 8px 10px; border-radius: 8px;
      border: 1px solid rgba(25, 118, 210, 0.28);
      background: var(--color-primary-light, rgba(25, 118, 210, 0.08));
      display: flex; flex-direction: column; gap: 4px; font-size: 0.78rem;
    }
    .public-share-title { display:flex; align-items:center; gap:5px; font-weight:600; color:var(--color-primary, #1976d2); }
    .public-share-icon { width:15px; height:15px; font-size:15px; line-height:15px; }
    .public-share-url { color:var(--text-primary); word-break:break-all; text-decoration:underline; }
    .public-share-actions { display:flex; align-items:center; gap:4px; flex-wrap:wrap; }
    [role=alert] { color: var(--status-error-text, #c62828); overflow-wrap:anywhere; padding:0 10px; font-size:0.82rem; }
    .peer-chats-section { margin: 8px 6px 4px; border-top: 1px solid var(--border-color, #e0e0e0); padding-top: 6px; }
    .peer-section-header { display:flex; align-items:center; gap:6px; }
    .peer-refresh-btn.mat-mdc-icon-button.mat-mdc-button-base {
      margin-left:auto; --mdc-icon-button-state-layer-size: 24px; --mdc-icon-button-icon-size: 15px; padding: 4px; flex-shrink:0;
    }
    .peer-refresh-btn .mat-icon { width:15px; height:15px; font-size:15px; line-height:15px; }
    .peer-folders-list { display:flex; flex-direction:column; gap:2px; padding-left:4px; }
    .peer-badge {
      font-size:0.68rem; padding:1px 6px; border-radius:999px;
      background: var(--bg-subtle, rgba(0,0,0,0.06)); color: var(--text-secondary, #6c757d);
    }
    .peer-chat-row { display:flex; align-items:center; gap:2px; }
    .peer-chat-btn { flex:1 1 auto; min-width:0; }
    .peer-resume-icon-btn.mat-mdc-icon-button.mat-mdc-button-base {
      --mdc-icon-button-state-layer-size: 26px; --mdc-icon-button-icon-size: 16px; padding: 4px; flex-shrink:0;
      opacity:0.65;
    }
    .peer-chat-row:hover .peer-resume-icon-btn, .peer-resume-icon-btn:focus-visible { opacity:1; }
    .peer-resume-icon-btn .mat-icon { width:16px; height:16px; font-size:16px; line-height:16px; }
    .peer-live-dot {
      display:inline-block; width:7px; height:7px; border-radius:50%; background:#10b981; margin-left:6px; flex-shrink:0;
    }
    .peer-error-note { color: var(--status-error-text, #c62828); }
    .peer-browser-pane {
      display:flex; flex-direction:column; height:100%; min-height:0; overflow:hidden;
      background: var(--bg-surface, #fff);
    }
    .peer-browser-header {
      display:flex; flex-wrap:wrap; align-items:flex-start; justify-content:space-between; gap:12px;
      padding:12px 16px; border-bottom:1px solid var(--border-color, #e0e0e0);
      background: var(--bg-subtle, rgba(0,0,0,0.02));
    }
    .peer-browser-title-group { min-width:0; flex:1 1 280px; }
    .peer-browser-badges { display:flex; flex-wrap:wrap; align-items:center; gap:6px; margin-bottom:4px; }
    .peer-pill {
      display:inline-flex; align-items:center; gap:4px; font-size:0.74rem; font-weight:500;
      padding:2px 8px; border-radius:999px;
      background: var(--color-primary-light, rgba(25, 118, 210, 0.12));
      color: var(--color-primary, #1976d2);
    }
    .peer-pill .mat-icon { width:14px; height:14px; font-size:14px; line-height:14px; }
    .peer-pill.muted { background: var(--bg-subtle, rgba(0,0,0,0.06)); color: var(--text-secondary, #6c757d); }
    .peer-pill.live { background: rgba(16, 185, 129, 0.14); color: #059669; }
    .peer-tail-toggle { border:none; cursor:pointer; font:inherit; }
    .peer-tail-toggle:hover { filter:brightness(0.95); }
    .peer-browser-title { margin:2px 0 4px; font-size:1.05rem; font-weight:600; overflow-wrap:anywhere; }
    .peer-browser-meta { display:flex; flex-wrap:wrap; gap:10px; font-size:0.78rem; color: var(--text-secondary, #6c757d); }
    .peer-browser-actions { display:flex; flex-wrap:wrap; align-items:center; gap:8px; }
    .peer-target-label { display:inline-flex; align-items:center; gap:6px; font-size:0.8rem; color: var(--text-secondary, #6c757d); }
    .peer-target-label select {
      padding:4px 8px; border-radius:6px; border:1px solid var(--border-color, #d0d7de);
      background: var(--bg-body, #fff); color: var(--text-primary, inherit); font:inherit; max-width:200px;
    }
    .peer-browser-banner {
      padding:8px 16px; font-size:0.82rem; background: rgba(245, 158, 11, 0.12); color: #b45309;
      border-bottom:1px solid var(--border-color, #e0e0e0);
    }
    .peer-browser-turns-wrap {
      position:relative; flex:1 1 auto; min-height:0; display:flex; flex-direction:column;
    }
    .peer-browser-turns {
      flex:1 1 auto; min-height:0; overflow-y:auto; padding:14px 18px; display:flex; flex-direction:column; gap:12px;
    }
    .peer-jump-bottom-btn {
      position:absolute; right:20px; bottom:16px; z-index:4;
    }
    .peer-load-older { display:flex; justify-content:center; padding-bottom:4px; }
    .peer-turn {
      border:1px solid var(--border-color, #e5e7eb); border-radius:10px; padding:10px 14px;
      background: var(--bg-body, #fff);
    }
    .peer-turn-user {
      background: var(--color-primary-light, rgba(25, 118, 210, 0.06));
      border-color: rgba(25, 118, 210, 0.22);
    }
    .peer-turn-system { opacity:0.85; font-size:0.85rem; border-style:dashed; }
    .peer-turn-header { display:flex; align-items:center; justify-content:space-between; gap:8px; margin-bottom:6px; }
    .peer-turn-role { font-size:0.76rem; font-weight:600; text-transform:uppercase; letter-spacing:0.03em; color: var(--text-secondary, #6c757d); }
    .peer-turn-ts { font-size:0.72rem; color: var(--text-tertiary, #868e96); }
    .peer-turn-thinking {
      margin:0 0 8px; padding:6px 10px; border-radius:6px; background: var(--bg-subtle, rgba(0,0,0,0.03));
      font-size:0.8rem; color: var(--text-secondary, #6c757d);
    }
    .peer-turn-thinking pre, .peer-tool-card pre {
      margin:6px 0 0; white-space:pre-wrap; word-break:break-word; font-size:0.76rem; max-height:420px; overflow:auto;
    }
    .peer-turn-tools { display:flex; flex-direction:column; gap:6px; margin-bottom:8px; }
    .peer-tool-card {
      border:1px solid var(--border-color, #e0e0e0); border-radius:6px; padding:4px 8px; font-size:0.78rem;
      background: var(--bg-subtle, rgba(0,0,0,0.02));
    }
    .peer-tool-card summary { display:flex; align-items:center; gap:8px; cursor:pointer; min-width:0; }
    .peer-tool-name { font-weight:600; flex-shrink:0; }
    .peer-tool-summary {
      font-family: ui-monospace, SFMono-Regular, Menlo, monospace; font-size:0.72rem;
      color: var(--text-secondary, #6c757d); overflow:hidden; text-overflow:ellipsis; white-space:nowrap;
      flex:1 1 auto; min-width:0;
    }
    .peer-tool-status { font-size:0.7rem; color:#059669; margin-left:auto; flex-shrink:0; }
    .peer-tool-status.err, .peer-tool-err { color: var(--status-error-text, #c62828); }
    .peer-tool-section { margin-top:6px; border-top:1px solid var(--border-color, rgba(0,0,0,0.08)); padding-top:5px; }
    .peer-tool-section-label {
      font-size:0.68rem; font-weight:600; text-transform:uppercase; letter-spacing:0.04em;
      color: var(--text-tertiary, #868e96); margin-bottom:2px;
    }
    .peer-tool-empty { margin:6px 0 2px; font-size:0.74rem; color: var(--text-tertiary, #868e96); font-style:italic; }
    .peer-turn-content {
      margin:0; white-space:pre-wrap; word-break:break-word; font:inherit; line-height:1.5; font-size:0.9rem;
    }
    .peer-browser-footer {
      padding:8px 16px; border-top:1px solid var(--border-color, #e0e0e0); font-size:0.78rem;
      color: var(--text-secondary, #6c757d); background: var(--bg-subtle, rgba(0,0,0,0.02));
    }

    @media(max-width:768px) {
      .workspace { flex-direction:column; }
      .sidebar-expand-rail, .collapse-sidebar-btn, .mobile-folder-toolbar, .terminal-launcher { display:none; }
      aside, aside.desktop-collapsed {
        display:none; position:fixed; top:0; left:0; right:0;
        bottom:calc(54px + env(safe-area-inset-bottom, 0px)); z-index:900;
        box-sizing:border-box; width:100%; max-width:100%;
        background:var(--bg-surface, #fff); overscroll-behavior:contain;
        border-right:0; box-shadow:none;
      }
      aside.mobile-open { display:flex; }
      .close-folders { display:inline-flex; }
      .folder-backdrop.visible { display:none; }
      .open-chats-section { max-height:40%; }
      .mat-mdc-button-base, .chat.mat-mdc-button, .tab-btn.mat-mdc-button { min-height:44px; }
      .close-chat.mat-mdc-icon-button.mat-mdc-button-base, .close-folders.mat-mdc-icon-button.mat-mdc-button-base {
        --mdc-icon-button-state-layer-size:44px; width:44px; height:44px; flex-shrink:0; padding:12px;
      }
      .vendor-folder > summary { box-sizing:border-box; min-height:44px; padding:10px 6px; }
      input, select, textarea { font-size:16px; }
      input, select { min-height:40px; }
    }
    /* The page scrolls on narrow or short viewports (see the app shell), so nothing here
       pins itself to the viewport height. */
    @media(max-width:768px), (max-height:560px) {
      :host, :host > app-unified-chat { height:auto; }
    }
  `]
})
export class ChatWorkspaceComponent extends BaseService implements OnInit, OnDestroy {
  @ViewChildren(WorkspaceChatPaneComponent) panes!: QueryList<WorkspaceChatPaneComponent>;
  @ViewChild('singleChat') singleChat?: UnifiedChatComponent;
  @ViewChild('folderToggle', { read: ElementRef }) folderToggle?: ElementRef<HTMLButtonElement>;
  @ViewChild('peerTurnsContainer') peerTurnsContainer?: ElementRef<HTMLDivElement>;
  terminalMounted = false;
  terminalVisible = false;
  terminalLaunchRequest: CliTerminalLaunchRequest | null = null;
  private terminalLaunchNonce = 0;
  private cachedInsightsDir: string | undefined;
  private cachedInsightsParams: Record<string, string> = { topic: 'cost' };
  get insightsQueryParams(): Record<string, string> {
    const activeDir = this.opened.find(item => item.chat.id === this.activeId)?.project.workingDirectory?.trim() || undefined;
    if (activeDir !== this.cachedInsightsDir) {
      this.cachedInsightsDir = activeDir;
      this.cachedInsightsParams = activeDir ? { topic: 'cost', workingDirectory: activeDir } : { topic: 'cost' };
    }
    return this.cachedInsightsParams;
  }
  get terminalDirectory(): string {
    return this.opened.find(item => item.chat.id === this.activeId)?.project.workingDirectory || this.parentDirectory;
  }
  openCliAuth(provider?: string, tab?: CliAuthDialogTab, harness?: string): void {
    this.dialogs.open<CliAuthDialogComponent, CliAuthDialogData, CliAuthDialogResult>(CliAuthDialogComponent, {
      data: {
        provider: provider?.trim() || undefined,
        tab: tab || (harness ? 'harnesses' : undefined),
        harness: harness?.trim() || undefined
      },
      width: '780px',
      maxWidth: '95vw'
    }).afterClosed().subscribe(result => {
      if (!result?.changed) return;
      this.panes?.forEach(pane => {
        pane.view?.refreshModelCatalog();
        pane.view?.refreshAgents();
      });
      this.singleChat?.refreshModelCatalog();
      this.singleChat?.refreshAgents();
      this.refreshNativeFolders();
    });
  }
  openFolderDialog(startNewFolder = false): void {
    if (!this.enabled || this.saving) return;
    if (!startNewFolder && this.desktopBridge?.isDesktop) {
      void this.desktopBridge.pickDirectory({
        title: 'Connect Project Directory',
        defaultPath: this.directory.trim() || this.parentDirectory || undefined
      }).then(selectedPath => {
        if (typeof selectedPath === 'string' && selectedPath.trim()) {
          this.zone.run(() => {
            this.loadProjectFolder(selectedPath.trim());
            this.cdr.markForCheck();
          });
        }
      }).catch(() => undefined);
      return;
    }
    const ref = this.dialogs.open<WorkspaceFolderDialogComponent, WorkspaceFolderDialogData, WorkspaceFolderDialogResult>(
      WorkspaceFolderDialogComponent,
      {
        width: '660px',
        maxWidth: '94vw',
        data: {
          mode: 'workspace',
          startNewFolder,
          initialPath: this.directory.trim() || this.parentDirectory || undefined,
          workspaceUrl: this.url
        }
      }
    );
    this.subscriptions.add(ref.afterClosed().subscribe(result => {
      const added = result?.project;
      if (!added) return;
      let project: WorkspaceProject = { ...added, available: added.available !== false };
      const existing = this.projects.find(p => p.id === project.id);
      if (existing) {
        existing.chats = project.chats || existing.chats;
        existing.available = true;
        project = existing;
      } else {
        this.projects = [...this.projects, project];
      }
      this.syncNativeProjects();
      this.directory = '';
      this.projectForm = '';
      this.browseResult = null;
      if (project.chats?.length) this.open(project, project.chats[0]);
      else this.beginChat(project);
      this.cdr.markForCheck();
    }));
  }
  pickParentDirectory(): void {
    if (!this.enabled || this.saving) return;
    if (this.desktopBridge?.isDesktop) {
      void this.desktopBridge.pickDirectory({
        title: 'Select Parent Directory',
        defaultPath: this.parentDirectory.trim() || undefined
      }).then(selectedPath => {
        if (typeof selectedPath === 'string' && selectedPath.trim()) {
          this.zone.run(() => {
            this.parentDirectory = selectedPath.trim();
            this.cdr.markForCheck();
          });
        }
      }).catch(() => undefined);
      return;
    }
    const ref = this.dialogs.open<WorkspaceFolderDialogComponent, WorkspaceFolderDialogData, WorkspaceFolderDialogResult>(
      WorkspaceFolderDialogComponent,
      {
        width: '640px',
        maxWidth: '94vw',
        data: {
          mode: 'pick-path',
          initialPath: this.parentDirectory.trim() || undefined,
          title: 'Select Parent Directory',
          subtitle: 'Choose the host directory where the new project folder will be created.',
          confirmLabel: 'Select Directory',
          workspaceUrl: this.url
        }
      }
    );
    this.subscriptions.add(ref.afterClosed().subscribe(result => {
      if (result?.path) {
        this.parentDirectory = result.path;
        this.cdr.markForCheck();
      }
    }));
  }
  onTerminalCommandExited(view: CliTerminalView): void {
    if (view.action !== 'auth-login' || view.exitCode !== 0) return;
    this.panes?.forEach(pane => pane.view?.refreshModelCatalog());
    this.singleChat?.refreshModelCatalog();
  }
  foldersOpen = false;
  sidebarCollapsed = false;
  closeFolders(): void {
    if (!this.foldersOpen) {
      this.mainPanelNav?.setMobileChatsOpen(false);
      return;
    }
    this.foldersOpen = false;
    this.mainPanelNav?.setMobileChatsOpen(false);
    this.folderToggle?.nativeElement.focus();
  }
  get activeProject(): WorkspaceProject | undefined {
    const current = this.opened.find(item => item.chat.id === this.activeId)?.project;
    if (current && current.available !== false) return current;
    return this.projects.find(project => project.available !== false) || this.projects[0];
  }
  get activeChatName(): string {
    return this.opened.find(item => item.chat.id === this.activeId)?.chat.name || '';
  }
  beginDefaultChat(): void {
    const project = this.activeProject;
    if (project) this.beginChat(project);
  }
  sourceDotColor(source: string): string {
    const key = (source || '').toLowerCase();
    if (key.includes('claude')) return '#d97706';
    if (key.includes('codex') || key.includes('openai')) return '#10b981';
    if (key.includes('opencode')) return '#6366f1';
    if (key.includes('gemini') || key.includes('agy') || key.includes('antigravity')) return '#4285f4';
    if (key.includes('qwen')) return '#8b5cf6';
    if (key.includes('pi')) return '#ec4899';
    return '#1976d2';
  }
  projects: WorkspaceProject[] = [];
  discoveredProjects: DiscoveredProject[] = [];
  discoveredExpanded = false;
  browseResult: DirectoryBrowse | null = null;
  browseLoading = false;
  browseError = '';
  opened: OpenChat[] = [];
  private readonly hydratedIds = new Set<string>();
  activeId = '';
  editingId = '';
  editingTitle = '';
  titleSearch = '';
  private readonly collapsedVendors: Record<string, Record<string, boolean>> = {};
  private readonly collapsedProjects: Record<string, boolean> = {};
  readonly showEmptyVendors: Record<string, boolean> = {};
  static readonly MAX_OPEN_PANES = 64;
  private static readonly DEFAULT_VISIBLE_CHATS = 40;
  private static readonly VISIBLE_CHATS_STEP = 50;
  private readonly folderVisibleLimits: Record<string, number> = {};
  private readonly inFlightNativeFolders = new Set<string>();
  private titleRevision = 0;
  directory = '';
  parentDirectory = '';
  projectName = '';
  projectForm: '' | 'existing' | 'new' | 'open-id' = '';
  openChatInput = '';
  copiedLinkId = '';
  shareNotice = '';
  publicSharing = false;
  lastPublicShare: { shareId: string; url: string; title: string } | null = null;
  private copiedLinkTimer?: ReturnType<typeof setTimeout>;
  newChatProject = '';
  newFramework = '';
  newModel = '';
  frameworks: NativeFramework[] = [];
  nativeFolders: Record<string, NativeFolder[]> = {};
  private nativeSources: NativeSource[] = [];
  private nativeSourcesLoaded = false;
  nativeLoading = false;
  nativeError = '';
  peerFolders: PeerFolderState[] = [];
  peerSourcesLoading = false;
  peerSectionExpanded = true;
  readonly peerFolderOpen: Record<string, boolean> = {};
  peerPreviewTarget: PeerChatItem | null = null;
  peerPreview: PeerTranscriptView | null = null;
  peerPreviewLoading = false;
  peerPreviewError = '';
  peerPreviewLiveTailing = true;
  peerPreviewPinnedToBottom = true;
  private peerPreviewEventSource?: EventSource;
  private peerPreviewStreamKey: string | null = null;
  private peerPreviewReconnectTimer?: ReturnType<typeof setTimeout>;
  private peerFolderRefreshTimer?: ReturnType<typeof setInterval>;
  peerResuming = false;
  peerResumeProjectId = '';
  enabled = false;
  loading = true;
  saving = false;
  error = '';
  private readonly subscriptions = new Subscription();
  private readonly url = `${this.backendUrl}/agents/chat/workspace`;
  private readonly openKey = `kompile-workspace-open:${this.backendUrl}`;
  // The child views throttle stream rendering outside Angular; poll only status badges.
  private static readonly MAX_CONCURRENT_NATIVE_FOLDER_FETCHES = 2;
  private activeNativeFolderFetches = 0;
  private readonly nativeFolderQueue: Array<() => void> = [];
  private statusTimer?: ReturnType<typeof setInterval>;
  private titleTimer?: ReturnType<typeof setInterval>;
  private titleReadPending = false;
  private titleRefreshTick = 0;
  private hadActivePane = false;
  private static readonly RECENTLY_ACTIVE_WINDOW_MS = 5 * 60_000;
  private activeCliSessions = new Set<string>();
  private activeProcessSessions: Record<string, number> = {};
  private activeSessionReasons: Record<string, string> = {};
  private recentSessionMillis: Record<string, number> = {};
  private pendingDeepLink: Params | null = null;
  constructor(private http: HttpClient, private cdr: ChangeDetectorRef, private dialogs: MatDialog,
              private zone: NgZone, @Optional() private mainPanelNav?: MainPanelNavigationService,
              @Optional() private route?: ActivatedRoute, @Optional() private router?: Router,
              @Optional() private desktopBridge?: DesktopBridgeService) { super(); }
  ngOnInit(): void {
    if (this.route) {
      const handleRouteParams = (chatIdParam: string | null, qParams: Params) => {
        if ((qParams?.['provider'] || '').trim().toLowerCase() === 'browser-webgpu' && qParams?.['model']) {
          void this.router?.navigate(['/single-chat'], { queryParams: qParams, replaceUrl: true });
          return;
        }
        const merged: Params = { ...(qParams || {}) };
        const cleanParamId = (chatIdParam || '').trim();
        if (cleanParamId && !merged['chatId']) {
          merged['chatId'] = cleanParamId;
        }
        if (merged['chatId'] || merged['sessionId']) {
          if (!this.loading && this.enabled) {
            this.connectFromQueryParams(merged);
          } else {
            this.pendingDeepLink = merged;
          }
        }
      };
      if (this.route.paramMap) {
        this.subscriptions.add(this.route.paramMap.subscribe(pm => {
          handleRouteParams(pm.get('chatId'), this.route?.snapshot?.queryParams || {});
        }));
      }
      this.subscriptions.add(this.route.queryParams.subscribe(params => {
        handleRouteParams(this.route?.snapshot?.paramMap?.get('chatId') || null, params || {});
      }));
    }
    if (this.mainPanelNav) {
      this.subscriptions.add(this.mainPanelNav.mobileChatsOpen$.subscribe(open => {
        if (this.foldersOpen !== open) {
          this.foldersOpen = open;
          this.cdr.markForCheck();
        }
      }));
    }
    // Poll status badges and workspace title refreshes outside Angular so idle workspaces
    // never trigger unnecessary full-tree change detection cycles.
    this.zone.runOutsideAngular(() => {
      this.statusTimer = setInterval(() => {
        const hasActivePane = !!(this.opened.length && this.panes?.some(pane => pane.busy || pane.activity.active));
        if (hasActivePane || this.hadActivePane) {
          this.hadActivePane = hasActivePane;
          this.zone.run(() => this.cdr.markForCheck());
        }
      }, 1000);
      this.titleTimer = setInterval(() => {
        if (this.enabled && !this.loading && !this.saving && !this.titleReadPending
            && document.visibilityState !== 'hidden') {
          this.zone.run(() => this.refreshTitles());
        }
      }, 15_000);
      this.peerFolderRefreshTimer = setInterval(() => {
        if (this.enabled && !this.loading && this.peerSectionExpanded && this.peerFolders.length
            && document.visibilityState !== 'hidden') {
          const openPeers = this.peerFolders.filter(pf => !pf.inboundOnly && !pf.loading && this.peerFolderOpen[pf.name] !== false);
          if (openPeers.length) {
            this.zone.run(() => {
              for (const pf of openPeers) {
                this.refreshPeerFolder(pf, true, undefined, true);
              }
            });
          }
        }
      }, 8_000);
    });
    this.subscriptions.add(this.http.get<WorkspaceView>(this.url).subscribe({
      next: view => {
        this.enabled = view.enabled;
        this.projects = this.dedupeProjects(view.projects || []);
        this.discoveredProjects = view.discoveredProjects || [];
        this.applyActiveSessionMetadata(view);
        this.parentDirectory = view.workingDirectory || '';
        this.loading = false;
        if (this.enabled) {
          this.loadNativeSources();
          this.loadPeerSources();
        }
        this.restoreOpen();
        if (this.enabled && this.pendingDeepLink) {
          const params = this.pendingDeepLink;
          this.pendingDeepLink = null;
          this.connectFromQueryParams(params);
        } else if (this.enabled && this.activeId) {
          this.syncChatUrl(this.activeId);
        } else if (this.enabled && !this.opened.length) {
          const project = this.projects.find(p => p.workingDirectory === view.workingDirectory && p.available !== false);
          if (project) {
            if (project.chats.length) this.open(project, project.chats[0]);
            else this.beginChat(project);
          }
        }
      }, error: err => { this.loading = false; this.fail(err); }
    }));
  }
  private applyActiveSessionMetadata(view: WorkspaceView): void {
    this.activeCliSessions = new Set(view.activeCliSessions || []);
    this.activeProcessSessions = { ...(view.activeProcessSessions || {}) };
    this.activeSessionReasons = { ...(view.activeSessionReasons || {}) };
    this.recentSessionMillis = { ...(view.recentSessionMillis || {}) };
  }

  /**
   * Automatically connects to and loads a target chat session requested via route param (`:chatId`)
   * or URL query params (e.g., `/#/chat/<id>`, shared chat links, or Kourier links):
   * - Remote peer chat (`peer` != 'local') → opens peer preview (`mode=preview`) or auto-resumes into matching local project
   * - Local loaded chat → selects & opens its pane directly and updates the canonical `/#/chat/<id>` URL
   * - Explicit native vendor chat → invokes `/native/open` and opens the live pane
   * - Explicit workingDirectory Kompile chat → registers folder and opens the chat
   * - Bare chat ID (no source/workingDirectory) → resolves via `POST /workspace/open` across Kompile & native stores
   */
  connectFromQueryParams(params: Params): void {
    const rawId = typeof params?.['chatId'] === 'string' && params['chatId'].trim()
      ? params['chatId'].trim()
      : (typeof params?.['sessionId'] === 'string' ? params['sessionId'].trim() : '');
    const sessionId = rawId;
    if (!sessionId || !this.enabled) return;

    const peer = typeof params['peer'] === 'string' ? params['peer'].trim() : '';
    const explicitSource = typeof params['source'] === 'string' ? params['source'].trim().toLowerCase() : '';
    const source = explicitSource || 'kompile';
    const workingDirectory = typeof params['workingDirectory'] === 'string'
      ? params['workingDirectory'].trim()
      : '';
    const title = typeof params['title'] === 'string' && params['title'].trim()
      ? params['title'].trim()
      : sessionId;
    const mode = typeof params['mode'] === 'string' ? params['mode'].trim().toLowerCase() : '';

    // 1. Remote peer chat: preview or carry-over resume into matching local project.
    if (peer && peer.toLowerCase() !== 'local') {
      const peerChat: PeerChatItem = {
        peer,
        sessionId,
        source,
        sourceDisplayName: source,
        title,
        messageCount: 0,
        lastModifiedMillis: Date.now(),
        workingDirectory: workingDirectory || null,
        liveActive: false
      };
      if (mode === 'preview') {
        if (this.isBrowsingPeerChat(peerChat)) return;
        this.browsePeerChat(peerChat);
      } else {
        this.resumePeerChat(peerChat);
      }
      return;
    }

    // Already viewing this exact local chat — avoid redundant navigation or HTTP calls.
    if (this.activeId === sessionId && !this.peerPreviewTarget) {
      this.syncChatUrl(sessionId);
      return;
    }

    // 2. Local chat already present in loaded workspace projects.
    for (const project of this.projects) {
      const existing = (project.chats || []).find(
        c => c.id === sessionId || (c.nativeSessionId && c.nativeSessionId === sessionId)
      );
      if (existing) {
        this.open(project, existing);
        this.cdr.markForCheck();
        return;
      }
    }

    // 3. Unloaded local native vendor chat (claude-code, codex, opencode, agy, etc.).
    if (explicitSource && explicitSource !== 'kompile') {
      const matchedProject = workingDirectory
        ? this.projects.find(p => p.workingDirectory === workingDirectory)
        : undefined;
      this.saving = true;
      this.error = '';
      const payload: Record<string, string> = { source: explicitSource, sessionId };
      if (matchedProject?.id) payload['projectId'] = matchedProject.id;
      if (workingDirectory) payload['workingDirectory'] = workingDirectory;
      this.subscriptions.add(
        this.http.post<{ project: WorkspaceProject; chat: WorkspaceChat }>(`${this.url}/native/open`, payload).subscribe({
          next: selected => {
            let project = this.projects.find(p => p.id === selected.project.id);
            if (project) project.chats = selected.project.chats;
            else { project = selected.project; this.projects = [...this.projects, project]; }
            this.saving = false;
            this.open(project, selected.chat);
            this.cdr.markForCheck();
          },
          error: err => { this.saving = false; this.fail(err); }
        })
      );
      return;
    }

    // 4. Unloaded local Kompile chat with explicit workingDirectory: register its folder and open the matching session.
    if (workingDirectory) {
      this.saving = true;
      this.error = '';
      this.subscriptions.add(
        this.http.post<WorkspaceProject>(`${this.url}/projects`, { workingDirectory }).subscribe({
          next: project => {
            this.saving = false;
            const existingIdx = this.projects.findIndex(p => p.id === project.id);
            if (existingIdx >= 0) {
              this.projects[existingIdx] = project;
              this.projects = [...this.projects];
            } else {
              this.projects = [...this.projects, project];
            }
            const targetChat = (project.chats || []).find(c => c.id === sessionId)
              || { id: sessionId, name: title, framework: 'standard' };
            if (!(project.chats || []).some(c => c.id === targetChat.id)) {
              project.chats = [...(project.chats || []), targetChat];
            }
            this.open(project, targetChat);
            this.cdr.markForCheck();
          },
          error: err => { this.saving = false; this.fail(err); }
        })
      );
      return;
    }

    // 5. Bare chat ID (from `/#/chat/<chatId>` or "Open by ID"): ask backend to resolve across
    // Kompile transcripts and local native vendor stores and register its project folder.
    this.saving = true;
    this.error = '';
    const openPayload: Record<string, string> = { sessionId };
    if (explicitSource) openPayload['source'] = explicitSource;
    this.subscriptions.add(
      this.http.post<ResumedChatEntry>(`${this.url}/open`, openPayload).subscribe({
        next: resolved => {
          this.saving = false;
          this.applyResumedChats([resolved]);
          this.cdr.markForCheck();
        },
        error: err => {
          this.saving = false;
          if (err?.status === 404) {
            this.error = `Chat "${sessionId}" was not found on this machine.`;
          } else {
            this.fail(err);
          }
          this.cdr.markForCheck();
        }
      })
    );
  }

  toggleOpenByIdForm(): void {
    this.projectForm = this.projectForm === 'open-id' ? '' : 'open-id';
    this.error = '';
    this.cdr.markForCheck();
  }

  submitOpenChatById(): void {
    const raw = (this.openChatInput || '').trim();
    if (!raw) return;
    const parsed = parseChatReference(raw);
    if (!parsed) {
      this.error = 'Enter a valid chat ID, Web Harness URL, or kompile://chat/<id> link.';
      this.cdr.markForCheck();
      return;
    }
    this.projectForm = '';
    this.openChatInput = '';
    this.error = '';
    if (parsed.readOnlyShare && this.router) {
      void this.router.navigate(['/share', parsed.chatId]);
      return;
    }
    if (parsed.singleChat && this.router) {
      void this.router.navigate(['/single-chat', parsed.chatId]);
      return;
    }
    const params: Params = { chatId: parsed.chatId };
    if (parsed.peer) params['peer'] = parsed.peer;
    if (parsed.source) params['source'] = parsed.source;
    if (parsed.workingDirectory) params['workingDirectory'] = parsed.workingDirectory;
    if (parsed.title) params['title'] = parsed.title;
    if (parsed.mode) params['mode'] = parsed.mode;
    this.connectFromQueryParams(params);
  }

  buildShareUrl(chatId: string, opts?: { peer?: string | null; source?: string | null; mode?: string | null }): string {
    const origin = typeof window !== 'undefined' && window.location ? window.location.origin : '';
    return buildWebChatShareUrl(origin, chatId, opts);
  }

  copyChatLink(
    chatId: string,
    opts?: { peer?: string | null; source?: string | null; mode?: string | null },
    event?: Event
  ): void {
    if (event) {
      event.preventDefault();
      event.stopPropagation();
    }
    const url = this.buildShareUrl(chatId, opts);
    const finish = (ok: boolean) => {
      this.copiedLinkId = ok ? chatId : '';
      this.shareNotice = ok ? `Copied chat link (${chatId})` : `Share URL: ${url}`;
      if (this.copiedLinkTimer) clearTimeout(this.copiedLinkTimer);
      this.copiedLinkTimer = setTimeout(() => {
        this.copiedLinkId = '';
        this.shareNotice = '';
        this.cdr.markForCheck();
      }, 2800);
      this.cdr.markForCheck();
    };
    if (typeof navigator !== 'undefined' && navigator.clipboard?.writeText) {
      navigator.clipboard.writeText(url).then(() => finish(true), () => finish(false));
    } else {
      finish(false);
    }
  }

  createPublicShare(project: WorkspaceProject, chat: WorkspaceChat, event?: Event): void {
    if (event) {
      event.preventDefault();
      event.stopPropagation();
    }
    if (!this.enabled || this.publicSharing) return;
    this.submitPublicShareRequest({
      sessionId: chat.id,
      workingDirectory: project.workingDirectory,
      title: chat.name
    });
  }

  createPeerPublicShare(chat: PeerChatItem, event?: Event): void {
    if (event) {
      event.preventDefault();
      event.stopPropagation();
    }
    if (!this.enabled || this.publicSharing) return;
    this.submitPublicShareRequest({
      sessionId: chat.sessionId,
      peer: chat.peer,
      source: chat.source || 'kompile',
      title: chat.title
    });
  }

  private submitPublicShareRequest(payload: Record<string, string | undefined>): void {
    this.publicSharing = true;
    this.error = '';
    this.subscriptions.add(
      this.http.post<{ shareId: string; sharePath: string; directPath: string; title: string }>(
        `${this.url}/shares`,
        payload
      ).subscribe({
        next: res => {
          this.publicSharing = false;
          const origin = typeof window !== 'undefined' && window.location ? window.location.origin : '';
          const url = buildPublicShareUrl(origin, res.shareId);
          this.lastPublicShare = { shareId: res.shareId, url, title: res.title || res.shareId };
          this.copyPublicShareUrl(url);
          this.cdr.markForCheck();
        },
        error: err => {
          this.publicSharing = false;
          this.fail(err);
          this.cdr.markForCheck();
        }
      })
    );
  }

  copyPublicShareUrl(url: string): void {
    const finish = (ok: boolean) => {
      this.shareNotice = ok ? 'Copied read-only public share link' : `Public share URL: ${url}`;
      if (this.copiedLinkTimer) clearTimeout(this.copiedLinkTimer);
      this.copiedLinkTimer = setTimeout(() => {
        this.shareNotice = '';
        this.cdr.markForCheck();
      }, 3200);
      this.cdr.markForCheck();
    };
    if (typeof navigator !== 'undefined' && navigator.clipboard?.writeText) {
      navigator.clipboard.writeText(url).then(() => finish(true), () => finish(false));
    } else {
      finish(false);
    }
  }

  revokePublicShare(shareId: string): void {
    if (!shareId || this.publicSharing) return;
    this.publicSharing = true;
    this.error = '';
    this.subscriptions.add(
      this.http.delete<{ revoked: boolean }>(`${this.url}/shares/${encodeURIComponent(shareId)}`).subscribe({
        next: () => {
          this.publicSharing = false;
          if (this.lastPublicShare?.shareId === shareId) {
            this.lastPublicShare = null;
          }
          this.shareNotice = 'Revoked public share link';
          this.cdr.markForCheck();
        },
        error: err => {
          this.publicSharing = false;
          this.fail(err);
          this.cdr.markForCheck();
        }
      })
    );
  }

  private syncChatUrl(chatId: string | null, queryParams?: Params): void {
    if (!this.router) return;
    const hasChatRoute = !!(this.router.config?.length
      && this.router.config.some(r => r.path === 'chat/:chatId' || r.path === 'chat'));
    if (!hasChatRoute) return;
    const target = chatId ? ['/chat', chatId] : ['/chat'];
    const targetUrl = this.router.createUrlTree(target, { queryParams: queryParams || {} }).toString();
    if (this.router.url === targetUrl) return;
    void this.router.navigate(target, { queryParams: queryParams || {}, replaceUrl: true })
      .catch(() => { /* ignore navigation cancellation */ });
  }

  ngOnDestroy(): void {
    this.closePeerLiveStream();
    this.mainPanelNav?.setMobileChatsOpen(false);
    this.subscriptions.unsubscribe(); clearInterval(this.statusTimer); clearInterval(this.titleTimer);
    if (this.peerFolderRefreshTimer) clearInterval(this.peerFolderRefreshTimer);
    if (this.copiedLinkTimer) clearTimeout(this.copiedLinkTimer);
  }
  /** Where the chat runs now; before its first recorded turn, the vendor and model it was created with. */
  routeLabel(chat: WorkspaceChat): string {
    if (chat.route) return chat.route;
    return chat.framework ? chat.framework + (chat.model ? ' / ' + chat.model : '') : '';
  }
  nativeChatMetaLabel(chat: NativeChat): string {
    const parts: string[] = [];
    if (chat.model && chat.model.trim()) parts.push(chat.model.trim());
    if (chat.thinkingLevel && chat.thinkingLevel.trim()) parts.push(chat.thinkingLevel.trim());
    return parts.join(' · ');
  }
  private dedupeProjects(incoming: WorkspaceProject[]): WorkspaceProject[] {
    const byKey = new Map<string, WorkspaceProject>();
    for (const project of incoming) {
      const dirKey = (project.workingDirectory || '').trim().replace(/\/+$/, '') || project.id;
      const existing = byKey.get(project.id) || byKey.get(dirKey);
      if (!existing) {
        byKey.set(project.id, project);
        byKey.set(dirKey, project);
      } else {
        const seen = new Set(existing.chats.map(c => c.id));
        const extra = project.chats.filter(c => !seen.has(c.id));
        if (extra.length) existing.chats = [...existing.chats, ...extra];
      }
    }
    return Array.from(new Set(byKey.values()));
  }
  private dedupeNativeSources(sources: NativeSource[]): NativeSource[] {
    const seenIds = new Set<string>();
    const seenNames = new Set<string>();
    const unique: NativeSource[] = [];
    for (const item of sources || []) {
      const id = (item.source || '').trim().toLowerCase();
      const name = (item.name || '').trim().toLowerCase();
      if (!id || id === 'kompile' || name === 'kompile') continue;
      if (seenIds.has(id) || (name && seenNames.has(name))) continue;
      seenIds.add(id);
      if (name) seenNames.add(name);
      unique.push(item);
    }
    return unique;
  }
  private refreshTitles(): void {
    if (!this.enabled || this.loading || this.saving || this.titleReadPending || document.visibilityState === 'hidden') return;
    this.titleReadPending = true;
    const revision = this.titleRevision;
    this.subscriptions.add(this.http.get<WorkspaceView>(this.url).subscribe({
      next: view => {
        this.titleReadPending = false;
        if (this.saving || revision !== this.titleRevision) return;
        // Keep live pane inputs and transports mounted; update titles on their existing objects.
        this.projects = this.dedupeProjects(view.projects || []).map(incoming => {
          const project = this.projects.find(p => p.id === incoming.id);
          if (!project) return incoming;
          project.name = incoming.name;
          project.available = incoming.available;
          project.chats = incoming.chats.map(chat => {
            const existing = project.chats.find(c => c.id === chat.id);
            if (existing) {
              existing.name = chat.name;
              existing.route = chat.route;
              if (chat.framework !== undefined) existing.framework = chat.framework;
              if (chat.model !== undefined) existing.model = chat.model;
              return existing;
            }
            return chat;
          });
          return project;
        });
        if (view.discoveredProjects) this.discoveredProjects = view.discoveredProjects;
        this.applyActiveSessionMetadata(view);
        this.syncNativeProjects();
        // Every 4th visible tick (~60s), quietly refresh vendor chat lists for expanded projects
        // so newly started or updated external vendor chats appear without thrashing vendor stores.
        this.titleRefreshTick++;
        if (this.titleRefreshTick % 4 === 0) {
          this.refreshExpandedNativeFoldersSilently();
        }
        this.cdr.markForCheck();
      },
      error: () => { this.titleReadPending = false; } // Retry on the next visible interval; retain the last list.
    }));
  }
  private loadNativeSources(): void {
    if (this.nativeLoading) return;
    this.nativeLoading = true; this.nativeError = '';
    this.subscriptions.add(this.http.get<NativeSource[]>(`${this.url}/native-sources`).subscribe({
      next: sources => {
        this.nativeSources = this.dedupeNativeSources(sources);
        this.nativeSourcesLoaded = true; this.nativeLoading = false;
        this.syncNativeProjects(); this.cdr.markForCheck();
      },
      error: err => {
        this.nativeLoading = false;
        this.nativeError = err?.error?.message || err?.message || 'Cannot read vendor folders';
        this.cdr.markForCheck();
      }
    }));
  }
  private syncNativeProjects(): void {
    if (!this.nativeSourcesLoaded) return;
    for (const project of this.projects) {
      if (project.available === false) continue;
      if (!this.nativeFolders[project.id]) this.refreshNativeFolders(project);
    }
  }
  refreshNativeFolders(project?: WorkspaceProject): void {
    if (!this.enabled) return;
    if (!this.nativeSourcesLoaded) { this.loadNativeSources(); return; }
    for (const target of project ? [project] : this.projects) {
      if (target.available === false) continue;
      const folders = this.nativeFolders[target.id] ||= this.nativeSources.map(source => ({ ...source, chats: [], loading: false }));
      for (const folder of folders) {
        const key = `${target.id}\0${folder.source}`;
        if (folder.loading || this.inFlightNativeFolders.has(key)) continue;
        folder.loading = true; folder.error = '';
        this.inFlightNativeFolders.add(key);
        this.enqueueNativeFolderFetch(() => {
          this.subscriptions.add(this.http.get<NativeFolder>(
            `${this.url}/projects/${encodeURIComponent(target.id)}/native-folders/${encodeURIComponent(folder.source)}`,
            { context: new HttpContext().set(SKIP_ERROR_SNACKBAR, true) }).subscribe({
            next: result => {
              // Preserve the last successful list on failure, and keep live panes mounted.
              if (!result.error) {
                folder.chats = result.chats;
                folder.activeSessionReasons = result.activeSessionReasons || {};
              }
              folder.error = result.error; folder.loading = false;
              this.inFlightNativeFolders.delete(key);
              this.completeNativeFolderFetch();
              this.cdr.markForCheck();
            },
            error: err => {
              folder.error = err?.error?.message || err?.message || 'Cannot read vendor chats';
              folder.loading = false;
              this.inFlightNativeFolders.delete(key);
              this.completeNativeFolderFetch();
              this.cdr.markForCheck();
            }
          }));
        });
      }
    }
    this.cdr.markForCheck();
  }
  private refreshExpandedNativeFoldersSilently(): void {
    if (!this.enabled || !this.nativeSourcesLoaded) return;
    for (const target of this.projects) {
      if (target.available === false) continue;
      const folders = this.nativeFolders[target.id];
      if (!folders) continue;
      const hasActiveNative = folders.some(f => Object.keys(f.activeSessionReasons || {}).length > 0);
      if (this.projectCollapsed(target) && !hasActiveNative) continue;
      for (const folder of folders) {
        const key = `${target.id}\0${folder.source}`;
        if (folder.loading || this.inFlightNativeFolders.has(key)) continue;
        this.inFlightNativeFolders.add(key);
        this.enqueueNativeFolderFetch(() => {
          this.subscriptions.add(this.http.get<NativeFolder>(
            `${this.url}/projects/${encodeURIComponent(target.id)}/native-folders/${encodeURIComponent(folder.source)}`,
            { context: new HttpContext().set(SKIP_ERROR_SNACKBAR, true) }).subscribe({
            next: result => {
              if (!result.error && Array.isArray(result.chats)) {
                folder.chats = result.chats;
                folder.activeSessionReasons = result.activeSessionReasons || {};
                folder.error = '';
              }
              this.inFlightNativeFolders.delete(key);
              this.completeNativeFolderFetch();
              this.cdr.markForCheck();
            },
            error: () => {
              this.inFlightNativeFolders.delete(key);
              this.completeNativeFolderFetch();
            }
          }));
        });
      }
    }
  }
  private enqueueNativeFolderFetch(task: () => void): void {
    if (this.activeNativeFolderFetches < ChatWorkspaceComponent.MAX_CONCURRENT_NATIVE_FOLDER_FETCHES) {
      this.activeNativeFolderFetches++;
      task();
    } else {
      this.nativeFolderQueue.push(task);
    }
  }
  private completeNativeFolderFetch(): void {
    this.activeNativeFolderFetches = Math.max(0, this.activeNativeFolderFetches - 1);
    while (this.activeNativeFolderFetches < ChatWorkspaceComponent.MAX_CONCURRENT_NATIVE_FOLDER_FETCHES
      && this.nativeFolderQueue.length) {
      const next = this.nativeFolderQueue.shift()!;
      this.activeNativeFolderFetches++;
      next();
    }
  }
  private folderVisibleLimit(projectId: string, source: string): number {
    const key = `${projectId}\0${source}`;
    const configured = this.folderVisibleLimits[key] ?? ChatWorkspaceComponent.DEFAULT_VISIBLE_CHATS;
    return this.titleSearch.trim() ? Math.max(configured, 80) : configured;
  }
  showMoreChats(projectId: string, source: string): void {
    const key = `${projectId}\0${source}`;
    const current = this.folderVisibleLimit(projectId, source);
    this.folderVisibleLimits[key] = current + ChatWorkspaceComponent.VISIBLE_CHATS_STEP;
    this.cdr.markForCheck();
  }
  visibleWorkspaceChats(project: WorkspaceProject): WorkspaceChat[] {
    const all = this.workspaceChats(project);
    const limit = this.folderVisibleLimit(project.id, 'kompile');
    return all.length > limit ? all.slice(0, limit) : all;
  }
  hiddenWorkspaceChatCount(project: WorkspaceProject): number {
    const total = this.workspaceChats(project).length;
    return Math.max(0, total - this.folderVisibleLimit(project.id, 'kompile'));
  }
  visibleNativeChats(projectId: string, folder: NativeFolder): NativeChat[] {
    const all = this.nativeChats(folder);
    const limit = this.folderVisibleLimit(projectId, folder.source);
    return all.length > limit ? all.slice(0, limit) : all;
  }
  hiddenNativeChatCount(projectId: string, folder: NativeFolder): number {
    const total = this.nativeChats(folder).length;
    return Math.max(0, total - this.folderVisibleLimit(projectId, folder.source));
  }
  get orderedOpened(): OpenChat[] {
    if (this.opened.length <= 1) return this.opened;
    return [...this.opened].sort((a, b) => {
      const aActive = this.isChatActive(a.chat.id) ? 1 : 0;
      const bActive = this.isChatActive(b.chat.id) ? 1 : 0;
      return bActive - aActive;
    });
  }
  workspaceChats(project: WorkspaceProject): WorkspaceChat[] {
    const query = this.titleSearch.trim().toLocaleLowerCase();
    const filtered = project.chats.filter(chat => !chat.nativeSource && chat.name.toLocaleLowerCase().includes(query));
    if (filtered.length <= 1) return filtered;
    return filtered.sort((a, b) => {
      const aActive = this.isChatActive(a.id) ? 1 : 0;
      const bActive = this.isChatActive(b.id) ? 1 : 0;
      return bActive - aActive;
    });
  }
  workspaceChatCount(project: WorkspaceProject): number {
    return project.chats.filter(chat => !chat.nativeSource).length;
  }
  nativeChats(folder: NativeFolder): NativeChat[] {
    const query = this.titleSearch.trim().toLocaleLowerCase();
    const filtered = folder.chats.filter(chat => (chat.title || chat.sessionId).toLocaleLowerCase().includes(query));
    if (filtered.length <= 1) return filtered;
    return filtered.sort((a, b) => {
      const aActive = this.nativeChatActivity(folder, a).active ? 1 : 0;
      const bActive = this.nativeChatActivity(folder, b).active ? 1 : 0;
      return bActive - aActive;
    });
  }
  vendorCollapsed(projectId: string, source: string): boolean {
    return !!this.collapsedVendors[projectId]?.[source];
  }
  rememberVendorCollapse(projectId: string, source: string, event: Event): void {
    const folders = this.collapsedVendors[projectId] ||= {};
    folders[source] = !(event.target as HTMLDetailsElement).open;
  }
  projectTotalChatCount(project: WorkspaceProject): number {
    const kompileCount = this.workspaceChatCount(project);
    const nativeCount = (this.nativeFolders[project.id] || []).reduce((sum, folder) => sum + folder.chats.length, 0);
    return kompileCount + nativeCount;
  }
  projectActiveBreakdown(project: WorkspaceProject): ProjectActiveBreakdown {
    const sources: ProjectActiveSource[] = [];
    const countedNativeKeys = new Set<string>();
    const kompileActive = project.chats.filter(chat => !chat.nativeSource && this.isChatActive(chat.id)).length;
    if (kompileActive > 0) {
      sources.push({ source: 'kompile', name: 'Kompile', count: kompileActive });
    }
    for (const folder of this.nativeFolders[project.id] || []) {
      let count = 0;
      for (const chat of folder.chats) {
        if (this.nativeChatActivity(folder, chat).active) {
          count++;
          countedNativeKeys.add(`${folder.source}\0${chat.sessionId}`);
        }
      }
      if (count > 0) {
        sources.push({ source: folder.source, name: folder.name, count });
      }
    }
    // Include active opened native chats whose vendor folder has not loaded yet.
    const extraBySource = new Map<string, ProjectActiveSource>();
    for (const chat of project.chats) {
      if (!chat.nativeSource || !chat.nativeSessionId || !this.isChatActive(chat.id)) continue;
      const key = `${chat.nativeSource}\0${chat.nativeSessionId}`;
      if (countedNativeKeys.has(key)) continue;
      countedNativeKeys.add(key);
      const existing = sources.find(s => s.source === chat.nativeSource) || extraBySource.get(chat.nativeSource);
      if (existing) {
        existing.count++;
      } else {
        const label = this.nativeSources.find(s => s.source === chat.nativeSource)?.name || chat.nativeSource;
        const entry: ProjectActiveSource = { source: chat.nativeSource, name: label, count: 1 };
        extraBySource.set(chat.nativeSource, entry);
        sources.push(entry);
      }
    }
    const total = sources.reduce((sum, s) => sum + s.count, 0);
    return { total, sources };
  }
  vendorActiveCount(project: WorkspaceProject, source: string): number {
    if (source === 'kompile') {
      return project.chats.filter(chat => !chat.nativeSource && this.isChatActive(chat.id)).length;
    }
    const folder = (this.nativeFolders[project.id] || []).find(f => f.source === source);
    if (!folder) return 0;
    return folder.chats.filter(chat => this.nativeChatActivity(folder, chat).active).length;
  }
  revealActiveSource(project: WorkspaceProject, source: string, event: Event): void {
    event.stopPropagation();
    event.preventDefault();
    this.collapsedProjects[project.id] = false;
    const vendors = this.collapsedVendors[project.id] ||= {};
    vendors[source] = false;
    this.cdr.markForCheck();
  }
  projectCollapsed(project: WorkspaceProject): boolean {
    if (this.collapsedProjects[project.id] !== undefined) return this.collapsedProjects[project.id];
    if (this.titleSearch.trim()) {
      return this.workspaceChats(project).length === 0
        && !this.visibleNativeFolders(project).some(f => f.loading || !!f.error || this.nativeChats(f).length > 0);
    }
    return true;
  }
  rememberProjectCollapse(project: WorkspaceProject, event: Event): void {
    const isCollapsed = !(event.target as HTMLDetailsElement).open;
    if (isCollapsed !== this.projectCollapsed(project)) {
      this.collapsedProjects[project.id] = isCollapsed;
    }
  }
  showKompileFolder(project: WorkspaceProject): boolean {
    return this.workspaceChatCount(project) > 0 || !!this.showEmptyVendors[project.id];
  }
  visibleNativeFolders(project: WorkspaceProject): NativeFolder[] {
    const folders = this.nativeFolders[project.id] || [];
    if (this.showEmptyVendors[project.id]) return folders;
    return folders.filter(folder => folder.loading || !!folder.error || folder.chats.length > 0);
  }
  hiddenEmptyVendorCount(project: WorkspaceProject): number {
    if (this.showEmptyVendors[project.id]) return 0;
    const emptyKompile = this.workspaceChatCount(project) === 0 ? 1 : 0;
    const emptyNative = (this.nativeFolders[project.id] || [])
      .filter(folder => !folder.loading && !folder.error && folder.chats.length === 0).length;
    return emptyKompile + emptyNative;
  }
  hasToggleableEmptyVendors(project: WorkspaceProject): boolean {
    if (project.available === false && this.workspaceChatCount(project) === 0) return false;
    if (this.showEmptyVendors[project.id]) {
      const emptyKompile = this.workspaceChatCount(project) === 0 ? 1 : 0;
      const emptyNative = (this.nativeFolders[project.id] || [])
        .filter(folder => !folder.loading && !folder.error && folder.chats.length === 0).length;
      return emptyKompile + emptyNative > 0;
    }
    return this.hiddenEmptyVendorCount(project) > 0;
  }
  projectHasNoVisibleVendors(project: WorkspaceProject): boolean {
    return !this.nativeLoading && !this.nativeError
      && !this.showKompileFolder(project)
      && this.visibleNativeFolders(project).length === 0;
  }
  toggleEmptyVendors(projectId: string): void {
    this.showEmptyVendors[projectId] = !this.showEmptyVendors[projectId];
  }
  projectBusy(project: WorkspaceProject): boolean {
    return this.opened.some(item => item.project.id === project.id && this.busy(item.chat.id));
  }
  removeProject(project: WorkspaceProject): void {
    if (!this.enabled || this.saving || this.projectBusy(project)) return;
    this.saving = true; this.error = ''; this.titleRevision++;
    this.subscriptions.add(this.http.delete<void>(`${this.url}/projects/${encodeURIComponent(project.id)}`).subscribe({
      next: () => {
        this.opened = this.opened.filter(item => item.project.id !== project.id);
        if (this.activeId && !this.opened.some(item => item.chat.id === this.activeId)) {
          const next = this.opened[0];
          this.activeId = '';
          if (next) this.open(next.project, next.chat);
        }
        this.projects = this.projects.filter(p => p.id !== project.id);
        delete this.nativeFolders[project.id];
        delete this.collapsedProjects[project.id];
        delete this.collapsedVendors[project.id];
        delete this.showEmptyVendors[project.id];
        this.saveOpen();
        this.titleRevision++;
        this.saving = false;
        this.cdr.markForCheck();
      },
      error: err => { this.saving = false; this.fail(err); }
    }));
  }
  trackProject(_index: number, project: WorkspaceProject): string { return project.id; }
  trackVendor(_index: number, folder: NativeSource): string { return folder.source; }
  trackWorkspaceChat(_index: number, chat: WorkspaceChat): string { return chat.id; }
  trackNativeChat(_index: number, chat: NativeChat): string { return chat.sessionId; }
  trackPeerFolder(_index: number, pf: PeerFolderState): string { return pf.name; }
  trackPeerChat(_index: number, chat: PeerChatItem): string { return `${chat.peer}:${chat.source}:${chat.sessionId}`; }

  get availableProjects(): WorkspaceProject[] {
    return this.projects.filter(p => p.available !== false);
  }

  get totalPeerChatCount(): number {
    return this.peerFolders.reduce((sum, pf) => sum + this.filteredPeerChats(pf).length, 0);
  }

  filteredPeerChats(pf: PeerFolderState): PeerChatItem[] {
    const q = this.titleSearch.trim().toLocaleLowerCase();
    if (!q) return pf.chats;
    return pf.chats.filter(c =>
      (c.title || '').toLocaleLowerCase().includes(q)
      || (c.projectName || '').toLocaleLowerCase().includes(q)
      || (c.model || '').toLocaleLowerCase().includes(q)
      || (c.sourceDisplayName || '').toLocaleLowerCase().includes(q)
      || (c.peer || '').toLocaleLowerCase().includes(q)
    );
  }

  peerChatSubline(chat: PeerChatItem): string {
    const parts: string[] = [];
    if (chat.source && chat.source !== 'kompile' && chat.sourceDisplayName) {
      parts.push(chat.sourceDisplayName);
    }
    if (chat.projectName) parts.push(chat.projectName);
    if (chat.model) parts.push(chat.model);
    if (!parts.length && chat.messageCount > 0) {
      parts.push(`${chat.messageCount} msg${chat.messageCount === 1 ? '' : 's'}`);
    }
    return parts.join(' · ') || chat.peer;
  }

  loadPeerSources(forceRefreshFolders = false): void {
    if (!this.enabled || this.peerSourcesLoading) return;
    this.peerSourcesLoading = true;
    this.subscriptions.add(this.http.get<PeerSource[]>(
      `${this.url}/peer-sources`,
      { context: new HttpContext().set(SKIP_ERROR_SNACKBAR, true) }
    ).subscribe({
      next: sources => {
        this.peerSourcesLoading = false;
        const previousByName = new Map(this.peerFolders.map(pf => [pf.name, pf]));
        this.peerFolders = (sources || []).map(src => {
          const prev = previousByName.get(src.name);
          return {
            ...src,
            available: prev ? prev.available : !src.inboundOnly,
            chats: prev ? prev.chats : [],
            error: prev ? prev.error : null,
            loading: false,
            loaded: prev ? prev.loaded : false
          };
        });
        for (const pf of this.peerFolders) {
          if (!pf.inboundOnly && (forceRefreshFolders || !pf.loaded)) {
            this.refreshPeerFolder(pf, forceRefreshFolders);
          }
        }
        this.cdr.markForCheck();
      },
      error: () => {
        this.peerSourcesLoading = false;
        this.cdr.markForCheck();
      }
    }));
  }

  refreshAllPeerFolders(event?: Event): void {
    if (event) { event.preventDefault(); event.stopPropagation(); }
    this.loadPeerSources(true);
  }

  onPeerFolderToggle(pf: PeerFolderState, event: Event): void {
    const open = !!(event.target as HTMLDetailsElement | null)?.open;
    this.peerFolderOpen[pf.name] = open;
    if (open && !pf.inboundOnly && !pf.loaded && !pf.loading) {
      this.refreshPeerFolder(pf, false);
    }
  }

  refreshPeerFolder(pf: PeerFolderState, forceRefresh = false, event?: Event, silent = false): void {
    if (event) { event.preventDefault(); event.stopPropagation(); }
    if (!this.enabled || pf.inboundOnly || pf.loading) return;
    if (!silent) {
      pf.loading = true;
      if (forceRefresh) pf.error = null;
    }
    const query = forceRefresh ? '?refresh=true' : '';
    this.subscriptions.add(this.http.get<PeerFolderResponse>(
      `${this.url}/peer-folders/${encodeURIComponent(pf.name)}${query}`,
      { context: new HttpContext().set(SKIP_ERROR_SNACKBAR, true) }
    ).subscribe({
      next: res => {
        pf.available = !!res.available;
        pf.inboundOnly = !!res.inboundOnly;
        if (!res.error || (res.chats && res.chats.length)) {
          pf.chats = res.chats || [];
        }
        if (!silent || !res.error) {
          pf.error = res.error || null;
        }
        pf.loading = false;
        pf.loaded = true;
        this.cdr.markForCheck();
      },
      error: err => {
        if (!silent) {
          pf.error = err?.error?.message || err?.message || `Unable to reach ${pf.name}`;
        }
        pf.loading = false;
        pf.loaded = true;
        this.cdr.markForCheck();
      }
    }));
  }

  isBrowsingPeerChat(chat: PeerChatItem): boolean {
    return !!this.peerPreviewTarget
      && this.peerPreviewTarget.peer === chat.peer
      && this.peerPreviewTarget.source === chat.source
      && this.peerPreviewTarget.sessionId === chat.sessionId;
  }

  isPeerPreviewTailStreaming(): boolean {
    const turns = this.peerPreview?.turns;
    return !!(turns && turns.length && turns[turns.length - 1]?.streaming);
  }

  peerPreviewLiveLabel(): string {
    const live = !!(this.peerPreview?.externallyActive || this.isPeerPreviewTailStreaming());
    if (live && this.peerPreviewLiveTailing) {
      return `● ${this.peerPreview?.activeReason || 'LIVE'}`;
    }
    if (live) return 'LIVE · paused';
    return this.peerPreviewLiveTailing ? 'Auto-tail' : 'Tail off';
  }

  togglePeerPreviewLiveTailing(): void {
    this.peerPreviewLiveTailing = !this.peerPreviewLiveTailing;
    if (this.peerPreviewLiveTailing && this.peerPreviewTarget) {
      this.attachPeerLiveStream(this.peerPreviewTarget);
    } else {
      this.closePeerLiveStream();
    }
    this.cdr.markForCheck();
  }

  onPeerPreviewScroll(event: Event): void {
    const el = event.target as HTMLElement | null;
    if (!el) return;
    const distanceFromBottom = el.scrollHeight - el.scrollTop - el.clientHeight;
    const nearBottom = distanceFromBottom <= 48;
    if (this.peerPreviewPinnedToBottom !== nearBottom) {
      this.peerPreviewPinnedToBottom = nearBottom;
      this.cdr.markForCheck();
    }
  }

  jumpPeerPreviewToBottom(): void {
    this.peerPreviewPinnedToBottom = true;
    this.scrollPeerPreviewToBottom(true);
    this.cdr.markForCheck();
  }

  private scrollPeerPreviewToBottom(smooth = false): void {
    const run = () => {
      const el = this.peerTurnsContainer?.nativeElement;
      if (!el) return;
      if (smooth && typeof el.scrollTo === 'function') {
        el.scrollTo({ top: el.scrollHeight, behavior: 'smooth' });
      } else {
        el.scrollTop = el.scrollHeight;
      }
    };
    if (typeof requestAnimationFrame === 'function') {
      requestAnimationFrame(() => requestAnimationFrame(run));
    } else {
      setTimeout(run, 0);
    }
  }

  browsePeerChat(chat: PeerChatItem): void {
    if (!this.enabled) return;
    this.closePeerLiveStream();
    this.peerPreviewTarget = chat;
    this.peerPreview = null;
    this.peerPreviewError = '';
    this.peerPreviewLoading = true;
    this.peerPreviewPinnedToBottom = true;
    this.peerResumeProjectId = this.pickDefaultResumeProjectId(chat.workingDirectory || chat.projectName);
    this.closeFolders();
    const q: Params = { peer: chat.peer, mode: 'preview' };
    if (chat.source && chat.source.toLowerCase() !== 'kompile') q['source'] = chat.source;
    this.syncChatUrl(chat.sessionId, q);
    this.fetchPeerTranscript(chat, undefined, false);
    this.cdr.markForCheck();
  }

  refreshPeerPreview(): void {
    if (!this.peerPreviewTarget || this.peerPreviewLoading) return;
    this.peerPreviewLoading = true;
    this.peerPreviewError = '';
    this.fetchPeerTranscript(this.peerPreviewTarget, undefined, false);
    this.cdr.markForCheck();
  }

  loadOlderPeerTurns(): void {
    if (!this.peerPreviewTarget || !this.peerPreview?.hasMore || this.peerPreview.nextBefore == null || this.peerPreviewLoading) {
      return;
    }
    this.peerPreviewPinnedToBottom = false;
    this.peerPreviewLoading = true;
    this.fetchPeerTranscript(this.peerPreviewTarget, this.peerPreview.nextBefore, true);
    this.cdr.markForCheck();
  }

  closePeerPreview(): void {
    this.closePeerLiveStream();
    this.peerPreview = null;
    this.peerPreviewTarget = null;
    this.peerPreviewError = '';
    this.peerPreviewLoading = false;
    this.peerPreviewPinnedToBottom = true;
    this.syncChatUrl(this.activeId || null);
    this.cdr.markForCheck();
  }

  private closePeerLiveStream(): void {
    if (this.peerPreviewReconnectTimer) {
      clearTimeout(this.peerPreviewReconnectTimer);
      this.peerPreviewReconnectTimer = undefined;
    }
    if (this.peerPreviewEventSource) {
      try {
        this.peerPreviewEventSource.close();
      } catch {
        // Ignore close errors.
      }
      this.peerPreviewEventSource = undefined;
    }
    this.peerPreviewStreamKey = null;
  }

  private peerChatKey(chat: PeerChatItem): string {
    return `${chat.peer}::${chat.source || 'kompile'}::${chat.sessionId}`;
  }

  private mergePeerTranscriptTail(current: PeerTranscriptView, latest: PeerTranscriptView): PeerTranscriptView {
    if (current.peer !== latest.peer || current.sessionId !== latest.sessionId) {
      return latest;
    }
    if (current.startIndex < latest.startIndex) {
      const prefixCount = Math.min(latest.startIndex - current.startIndex, current.turns.length);
      const mergedTurns = [...current.turns.slice(0, prefixCount), ...(latest.turns || [])];
      return {
        ...latest,
        startIndex: current.startIndex,
        hasMore: current.hasMore,
        nextBefore: current.nextBefore,
        turns: mergedTurns,
        totalTurns: Math.max(latest.totalTurns || 0, mergedTurns.length)
      };
    }
    return latest;
  }

  private attachPeerLiveStream(chat: PeerChatItem): void {
    if (!this.enabled || !this.peerPreviewLiveTailing || !this.isBrowsingPeerChat(chat)
        || typeof EventSource === 'undefined') {
      return;
    }
    const key = this.peerChatKey(chat);
    if (this.peerPreviewEventSource && this.peerPreviewStreamKey === key) {
      return;
    }
    this.closePeerLiveStream();
    const params = new URLSearchParams({
      peer: chat.peer,
      sessionId: chat.sessionId,
      source: chat.source || 'kompile',
      limit: '100'
    });
    if (this.peerPreview?.fingerprint) {
      params.set('sinceFingerprint', this.peerPreview.fingerprint);
    }
    const url = `${this.url}/peer-transcript/live?${params.toString()}`;
    this.zone.runOutsideAngular(() => {
      let es: EventSource;
      try {
        es = new EventSource(url);
      } catch {
        this.schedulePeerLiveReconnect(chat, 2_500);
        return;
      }
      this.peerPreviewEventSource = es;
      this.peerPreviewStreamKey = key;

      es.addEventListener('snapshot', (event: MessageEvent) => {
        this.zone.run(() => {
          if (!this.isBrowsingPeerChat(chat)) {
            this.closePeerLiveStream();
            return;
          }
          try {
            const next = JSON.parse(event.data) as PeerTranscriptView;
            this.peerPreview = this.peerPreview
              ? this.mergePeerTranscriptTail(this.peerPreview, next)
              : next;
            this.peerPreviewLoading = false;
            this.peerPreviewError = '';
            this.cdr.markForCheck();
            if (this.peerPreviewPinnedToBottom) {
              this.scrollPeerPreviewToBottom(false);
            }
          } catch {
            // Ignore malformed SSE payload.
          }
        });
      });

      es.addEventListener('status', (event: MessageEvent) => {
        this.zone.run(() => {
          if (!this.isBrowsingPeerChat(chat) || !this.peerPreview) return;
          try {
            const payload = JSON.parse(event.data) as {
              externallyActive?: boolean;
              activeReason?: string | null;
              fingerprint?: string | null;
            };
            this.peerPreview = {
              ...this.peerPreview,
              externallyActive: typeof payload.externallyActive === 'boolean'
                ? payload.externallyActive : this.peerPreview.externallyActive,
              activeReason: payload.activeReason !== undefined
                ? payload.activeReason : this.peerPreview.activeReason,
              fingerprint: payload.fingerprint || this.peerPreview.fingerprint
            };
            this.cdr.markForCheck();
          } catch {
            // Ignore malformed SSE payload.
          }
        });
      });

      es.addEventListener('idle', () => {
        this.zone.run(() => {
          if (this.peerPreviewEventSource === es) {
            this.closePeerLiveStream();
            if (this.isBrowsingPeerChat(chat) && this.peerPreviewLiveTailing) {
              this.schedulePeerLiveReconnect(chat, 1_500);
            }
          }
        });
      });

      es.onerror = () => {
        this.zone.run(() => {
          if (this.peerPreviewEventSource === es) {
            this.closePeerLiveStream();
            if (this.isBrowsingPeerChat(chat) && this.peerPreviewLiveTailing) {
              this.schedulePeerLiveReconnect(chat, 3_000);
            }
          }
        });
      };
    });
  }

  private schedulePeerLiveReconnect(chat: PeerChatItem, delayMs: number): void {
    if (this.peerPreviewReconnectTimer) {
      clearTimeout(this.peerPreviewReconnectTimer);
    }
    this.zone.runOutsideAngular(() => {
      this.peerPreviewReconnectTimer = setTimeout(() => {
        this.peerPreviewReconnectTimer = undefined;
        if (document.visibilityState === 'hidden') {
          this.schedulePeerLiveReconnect(chat, 5_000);
          return;
        }
        this.zone.run(() => {
          if (this.isBrowsingPeerChat(chat) && this.peerPreviewLiveTailing) {
            this.attachPeerLiveStream(chat);
          }
        });
      }, delayMs);
    });
  }

  private fetchPeerTranscript(chat: PeerChatItem, before: number | undefined, prepend: boolean): void {
    const params = new URLSearchParams({
      peer: chat.peer,
      sessionId: chat.sessionId,
      source: chat.source || 'kompile',
      limit: '100'
    });
    if (before != null) params.set('before', String(before));
    this.subscriptions.add(this.http.get<PeerTranscriptView>(
      `${this.url}/peer-transcript?${params.toString()}`,
      { context: new HttpContext().set(SKIP_ERROR_SNACKBAR, true) }
    ).subscribe({
      next: res => {
        if (!this.isBrowsingPeerChat(chat)) return;
        const container = this.peerTurnsContainer?.nativeElement;
        const prevScrollHeight = prepend && container ? container.scrollHeight : 0;
        const prevScrollTop = prepend && container ? container.scrollTop : 0;
        if (prepend && this.peerPreview) {
          this.peerPreview = {
            ...res,
            turns: [...(res.turns || []), ...(this.peerPreview.turns || [])],
            totalTurns: Math.max(res.totalTurns || 0, this.peerPreview.totalTurns || 0)
          };
        } else {
          this.peerPreview = this.peerPreview
            ? this.mergePeerTranscriptTail(this.peerPreview, res)
            : res;
          if (!this.peerResumeProjectId) {
            this.peerResumeProjectId = this.pickDefaultResumeProjectId(res.workingDirectory || res.projectName);
          }
        }
        this.peerPreviewLoading = false;
        this.peerPreviewError = '';
        this.cdr.markForCheck();
        if (prepend && container) {
          requestAnimationFrame(() => {
            const delta = container.scrollHeight - prevScrollHeight;
            container.scrollTop = prevScrollTop + Math.max(0, delta);
          });
        } else if (this.peerPreviewPinnedToBottom) {
          this.scrollPeerPreviewToBottom(false);
        }
        if (!prepend && this.peerPreviewLiveTailing) {
          this.attachPeerLiveStream(chat);
        }
      },
      error: err => {
        if (!this.isBrowsingPeerChat(chat)) return;
        this.peerPreviewLoading = false;
        this.peerPreviewError = err?.error?.message || err?.message || `Failed to read transcript from ${chat.peer}`;
        this.cdr.markForCheck();
      }
    }));
  }

  private pickDefaultResumeProjectId(remoteHint?: string | null): string {
    const avail = this.availableProjects;
    if (!avail.length) return '';
    if (remoteHint && remoteHint.trim()) {
      const normalized = remoteHint.trim().replace(/\\/g, '/').replace(/\/+$/, '');
      const base = normalized.includes('/') ? normalized.slice(normalized.lastIndexOf('/') + 1) : normalized;
      if (base) {
        const matched = avail.find(p => p.name.toLocaleLowerCase() === base.toLocaleLowerCase());
        if (matched) return matched.id;
      }
    }
    return this.activeProject?.id || avail[0].id;
  }

  resumePeerChat(chat: PeerChatItem, projectId?: string, forceNew = false, event?: Event): void {
    if (event) { event.preventDefault(); event.stopPropagation(); }
    if (!this.enabled || this.peerResuming) return;
    const chosenProjectId = projectId || this.pickDefaultResumeProjectId(chat.workingDirectory || chat.projectName);
    this.peerResuming = true;
    this.error = '';
    this.peerPreviewError = '';
    const payload: Record<string, unknown> = {
      peer: chat.peer,
      sessionId: chat.sessionId,
      source: chat.source || 'kompile',
      forceNew
    };
    if (chosenProjectId) payload['projectId'] = chosenProjectId;
    if (chat.workingDirectory) payload['remoteWorkingDirectory'] = chat.workingDirectory;

    this.subscriptions.add(this.http.post<PeerResumeResponse>(`${this.url}/peer/resume`, payload).subscribe({
      next: res => {
        this.peerResuming = false;
        let project = this.projects.find(p => p.id === res.project.id);
        if (project) {
          if (Array.isArray(res.project.chats) && res.project.chats.length) {
            project.chats = res.project.chats;
          } else if (!project.chats.some(c => c.id === res.chat.id)) {
            project.chats = [...project.chats, res.chat];
          }
        } else {
          project = {
            ...res.project,
            chats: (res.project.chats && res.project.chats.length) ? res.project.chats : [res.chat],
            available: true
          };
          this.projects = [...this.projects, project];
        }
        this.titleRevision++;
        this.open(project, res.chat);
        this.cdr.markForCheck();
      },
      error: err => {
        this.peerResuming = false;
        const msg = err?.error?.message || err?.message || `Unable to resume chat from ${chat.peer}`;
        if (this.peerPreviewTarget) this.peerPreviewError = msg;
        else this.error = msg;
        this.cdr.markForCheck();
      }
    }));
  }
  openNative(folder: NativeFolder, native: NativeChat, project?: WorkspaceProject): void {
    if (!this.enabled || this.saving) return;
    // open() enforces the pane limit after resolving the reference, allowing an existing pane to reopen.
    this.saving = true; this.error = ''; this.titleRevision++;
    const payload: { source: string; sessionId: string; projectId?: string; workingDirectory?: string } = {
      source: folder.source, sessionId: native.sessionId
    };
    if (project?.id) payload.projectId = project.id;
    if (project?.workingDirectory) payload.workingDirectory = project.workingDirectory;
    this.subscriptions.add(this.http.post<{ project: WorkspaceProject; chat: WorkspaceChat }>(`${this.url}/native/open`, payload).subscribe({
      next: selected => {
        let project = this.projects.find(p => p.id === selected.project.id);
        if (project) project.chats = selected.project.chats;
        else { project = selected.project; this.projects = [...this.projects, project]; }
        this.saving = false;
        this.open(project, selected.chat);
        this.cdr.markForCheck();
      }, error: err => { this.saving = false; this.fail(err); }
    }));
  }
  startRename(chat: WorkspaceChat): void {
    this.editingId = chat.id;
    this.editingTitle = chat.name;
    this.error = '';
  }
  rename(project: WorkspaceProject, chat: WorkspaceChat): void {
    if (this.saving || !this.editingTitle.trim()) return;
    this.saving = true; this.error = ''; this.titleRevision++;
    this.subscriptions.add(this.http.put<WorkspaceChat>(
      `${this.url}/projects/${encodeURIComponent(project.id)}/chats/${encodeURIComponent(chat.id)}/title`,
      { name: this.editingTitle.trim() }).subscribe({
      next: updated => {
        chat.name = updated.name;
        this.titleRevision++; this.saving = false; this.editingId = '';
        this.cdr.markForCheck();
      }, error: err => { this.saving = false; this.fail(err); }
    }));
  }
  get unregisteredDiscoveredProjects(): DiscoveredProject[] {
    const query = this.titleSearch.trim().toLocaleLowerCase();
    const registeredDirs = new Set(this.projects.map(p => (p.workingDirectory || '').trim().replace(/\/+$/, '')));
    return this.discoveredProjects.filter(item => {
      const normalized = (item.workingDirectory || '').trim().replace(/\/+$/, '');
      if (registeredDirs.has(normalized)) return false;
      if (!query) return true;
      return item.name.toLocaleLowerCase().includes(query)
        || item.workingDirectory.toLocaleLowerCase().includes(query);
    });
  }
  trackDiscovered(_index: number, item: DiscoveredProject): string { return item.workingDirectory; }
  browseFolder(path?: string): void {
    if (!this.enabled || this.browseLoading) return;
    this.browseLoading = true;
    this.browseError = '';
    const query = path && path.trim() ? `?path=${encodeURIComponent(path.trim())}` : '';
    this.subscriptions.add(this.http.get<DirectoryBrowse>(`${this.url}/browse${query}`).subscribe({
      next: result => {
        this.browseResult = result;
        this.directory = result.path;
        this.browseLoading = false;
        this.cdr.markForCheck();
      },
      error: err => {
        this.browseLoading = false;
        this.browseError = err?.error?.message || err?.message || 'Cannot browse folder';
        this.cdr.markForCheck();
      }
    }));
  }
  loadProjectFolder(workingDirectory: string): void {
    if (!this.enabled || this.saving || !workingDirectory?.trim()) return;
    this.directory = workingDirectory.trim();
    this.browseResult = null;
    this.addProject();
  }
  addProject(): void {
    if (!this.enabled || this.saving || !this.directory.trim()) return;
    this.saving = true; this.error = '';
    this.subscriptions.add(this.http.post<WorkspaceProject>(`${this.url}/projects`, { workingDirectory: this.directory.trim() }).subscribe({
      next: project => {
        const existing = this.projects.find(p => p.id === project.id);
        if (existing) {
          existing.chats = project.chats;
          project = existing; // Keep existing panes and the folder list on the same project object.
        } else this.projects = [...this.projects, project];
        this.syncNativeProjects();
        this.directory = ''; this.projectForm = ''; this.browseResult = null; this.saving = false;
        if (project.chats.length) this.open(project, project.chats[0]);
        else this.beginChat(project);
      }, error: err => { this.saving = false; this.fail(err); }
    }));
  }
  createProject(): void {
    if (!this.enabled || this.saving || !this.parentDirectory.trim() || !this.projectName.trim()) return;
    this.saving = true; this.error = '';
    this.subscriptions.add(this.http.post<WorkspaceProject>(`${this.url}/projects/new`, {
      parentDirectory: this.parentDirectory.trim(), name: this.projectName.trim()
    }).subscribe({
      next: project => {
        this.projects = [...this.projects, project];
        this.syncNativeProjects();
        this.projectName = ''; this.projectForm = ''; this.saving = false;
        this.beginChat(project);
      }, error: err => { this.saving = false; this.fail(err); }
    }));
  }
  beginChat(project: WorkspaceProject, initialMode: 'setup' | 'resume' | 'resume-all' = 'setup'): void {
    if (!this.enabled || this.saving || this.newChatProject) return;
    if (initialMode === 'setup' && this.opened.length >= ChatWorkspaceComponent.MAX_OPEN_PANES) {
      this.error = `Close a chat tab before opening another (limit ${ChatWorkspaceComponent.MAX_OPEN_PANES}).`;
      return;
    }
    this.newChatProject = project.id; this.error = '';
    const dialog = this.dialogs.open(NewChatDialogComponent, {
      width: '880px', maxWidth: '96vw', maxHeight: '94vh', autoFocus: 'first-heading',
      data: {
        url: `${this.url}/projects/${encodeURIComponent(project.id)}`,
        workspaceUrl: this.url,
        projectId: project.id,
        workingDirectory: project.workingDirectory,
        name: `Chat ${project.chats.length + 1}`,
        ...(initialMode !== 'setup' ? { initialMode } : {})
      }
    });
    this.subscriptions.add(dialog.afterClosed().subscribe((result?: NewChatDialogResult) => {
      this.newChatProject = '';
      if (result?.resumed?.length) {
        this.applyResumedChats(result.resumed);
      } else if (result?.chat) {
        const chat: WorkspaceChat = result.chat;
        project.chats = [...project.chats, chat]; this.titleRevision++;
        this.open(project, chat);
      } else if (result?.refresh) this.refreshNativeFolders(project);
      this.cdr.markForCheck();
    }));
  }
  openResumeDialog(project?: WorkspaceProject): void {
    if (!this.enabled || this.saving || this.newChatProject) return;
    const targetProject = project || this.activeProject;
    if (targetProject && targetProject.available !== false) {
      this.beginChat(targetProject, 'resume');
      return;
    }
    this.newChatProject = '__resume__';
    this.error = '';
    const dialog = this.dialogs.open(NewChatDialogComponent, {
      width: '880px', maxWidth: '96vw', maxHeight: '94vh', autoFocus: 'first-heading',
      data: {
        url: '',
        workspaceUrl: this.url,
        workingDirectory: '',
        name: 'New Chat',
        initialMode: 'resume'
      }
    });
    this.subscriptions.add(dialog.afterClosed().subscribe((result?: NewChatDialogResult) => {
      this.newChatProject = '';
      if (result?.resumed?.length) {
        this.applyResumedChats(result.resumed);
      }
      this.cdr.markForCheck();
    }));
  }
  private applyResumedChats(entries: ResumedChatEntry[]): void {
    let addedProject = false;
    const resolvedTargets: Array<{ project: WorkspaceProject; chat: WorkspaceChat }> = [];
    for (const entry of entries) {
      if (!entry?.project || !entry?.chat) continue;
      let targetProject = this.projects.find(
        p => p.id === entry.project.id || p.workingDirectory === entry.project.workingDirectory
      );
      const chat: WorkspaceChat = entry.chat;
      if (targetProject) {
        const idx = targetProject.chats.findIndex(c => c.id === chat.id);
        if (idx >= 0) {
          targetProject.chats = targetProject.chats.map((c, i) => (i === idx ? chat : c));
        } else {
          targetProject.chats = [...targetProject.chats, chat];
        }
      } else {
        const chats = (entry.project.chats && entry.project.chats.some(c => c.id === chat.id))
          ? [...entry.project.chats]
          : [...(entry.project.chats || []), chat];
        targetProject = {
          id: entry.project.id,
          name: entry.project.name,
          workingDirectory: entry.project.workingDirectory,
          chats,
          available: entry.project.available ?? true
        };
        this.projects = [...this.projects, targetProject];
        addedProject = true;
      }
      resolvedTargets.push({ project: targetProject, chat });
    }
    if (addedProject) {
      this.syncNativeProjects();
    }
    this.titleRevision++;
    let openedCount = 0;
    let skippedCount = 0;
    let firstOpened: { project: WorkspaceProject; chat: WorkspaceChat } | undefined;
    for (const item of resolvedTargets) {
      const alreadyOpen = this.opened.some(o => o.chat.id === item.chat.id);
      if (alreadyOpen || this.opened.length < ChatWorkspaceComponent.MAX_OPEN_PANES) {
        this.open(item.project, item.chat);
        if (!firstOpened) firstOpened = item;
        openedCount++;
      } else {
        skippedCount++;
      }
    }
    if (resolvedTargets.length > 1 && firstOpened) {
      this.activeId = firstOpened.chat.id;
      this.saveOpen();
    }
    if (skippedCount > 0) {
      this.error = `Resumed ${openedCount} of ${resolvedTargets.length} chats; close an open chat tab to open the rest (limit ${ChatWorkspaceComponent.MAX_OPEN_PANES}).`;
    }
  }
  newChat(project: WorkspaceProject, framework?: string, model?: string): void {
    if (!this.enabled || this.saving) return;
    this.saving = true; this.error = '';
    this.subscriptions.add(this.http.post<WorkspaceChat>(`${this.url}/projects/${project.id}/chats`, {
      name: `Chat ${project.chats.length + 1}`, ...(framework ? { framework } : {}), ...(model ? { model } : {})
    }).subscribe({
      next: chat => { project.chats = [...project.chats, chat]; this.saving = false; this.newChatProject = ''; this.open(project, chat); },
      error: err => { this.saving = false; this.fail(err); }
    }));
  }
  isHydrated(id: string): boolean { return this.hydratedIds.has(id); }
  open(project: WorkspaceProject, chat: WorkspaceChat): void {
    this.closePeerLiveStream();
    this.peerPreview = null;
    this.peerPreviewTarget = null;
    this.peerPreviewError = '';
    this.peerPreviewLoading = false;
    const alreadyOpen = this.opened.some(item => item.chat.id === chat.id);
    if (!alreadyOpen) {
      if (this.opened.length >= ChatWorkspaceComponent.MAX_OPEN_PANES) {
        this.error = `Close an idle chat before opening another (${ChatWorkspaceComponent.MAX_OPEN_PANES} open panes maximum).`;
        return;
      }
      this.opened = [...this.opened, { project, chat }];
    }
    this.error = '';
    const alreadyHydrated = this.hydratedIds.has(chat.id);
    this.hydratedIds.add(chat.id);
    if (alreadyOpen && alreadyHydrated) {
      // Re-open an idle pane from persisted CLI history, not its stale browser cache.
      this.panes?.find(pane => pane.chat.id === chat.id)?.view?.refreshWorkspaceTranscript();
    }
    this.activeId = chat.id; this.saveOpen();
    this.syncChatUrl(chat.id);
    this.closeFolders();
  }
  close(id: string): void {
    if (this.busy(id)) return;
    this.opened = this.opened.filter(item => item.chat.id !== id);
    this.hydratedIds.delete(id);
    if (this.activeId === id) {
      const next = this.opened[0];
      this.activeId = '';
      if (next) this.open(next.project, next.chat);
      else this.syncChatUrl(null);
    }
    this.saveOpen();
  }
  busy(id: string): boolean { return !!this.panes?.find(p => p.chat.id === id)?.busy; }
  isChatActive(id: string): boolean {
    return this.busy(id) || this.activity(id).active;
  }
  private isRecentlyActiveTimestamp(lastModifiedMillis?: number): boolean {
    if (!lastModifiedMillis || lastModifiedMillis <= 0) return false;
    const age = Date.now() - lastModifiedMillis;
    return age >= 0 && age < ChatWorkspaceComponent.RECENTLY_ACTIVE_WINDOW_MS;
  }
  activity(id: string): ChatActivity {
    const paneActivity = this.panes?.find(p => p.chat.id === id)?.activity;
    const procCount = this.activeProcessSessions[id] || 0;
    const reason = this.activeSessionReasons[id];
    const cliActive = this.activeCliSessions.has(id);
    if (paneActivity && paneActivity.active) {
      if (procCount > 0 && !/process/i.test(paneActivity.label || '')) {
        const procLabel = `${procCount} process${procCount === 1 ? '' : 'es'}`;
        return {
          active: true,
          label: paneActivity.label ? `${paneActivity.label} · ${procLabel}` : `Running ${procLabel}`,
          tone: 'work'
        };
      }
      return paneActivity;
    }
    if (reason || cliActive || procCount > 0) {
      const label = reason
        || (procCount > 0 ? `${procCount} active process${procCount === 1 ? '' : 'es'}` : 'CLI responding');
      return { active: true, label, tone: procCount > 0 ? 'work' : 'agent' };
    }
    if (this.isRecentlyActiveTimestamp(this.recentSessionMillis[id])) {
      return { active: false, label: 'Recently active', tone: 'recent' };
    }
    return paneActivity || IDLE_CHAT_ACTIVITY;
  }
  nativeChatActivity(folder: NativeFolder, chat: NativeChat): ChatActivity {
    const openedMatch = this.opened.find(
      item => item.chat.nativeSource === folder.source && item.chat.nativeSessionId === chat.sessionId);
    if (openedMatch) {
      const openedActivity = this.activity(openedMatch.chat.id);
      if (openedActivity.active) return openedActivity;
    }
    const sid = chat.sessionId;
    const procCount = this.activeProcessSessions[sid] || 0;
    const reason = folder.activeSessionReasons?.[sid] || this.activeSessionReasons[sid];
    const cliActive = this.activeCliSessions.has(sid);
    if (reason || cliActive || procCount > 0) {
      const label = reason
        || (procCount > 0 ? `${procCount} active process${procCount === 1 ? '' : 'es'}` : 'CLI responding');
      return { active: true, label, tone: procCount > 0 ? 'work' : 'agent' };
    }
    if (this.isRecentlyActiveTimestamp(chat.lastModifiedMillis)) {
      return { active: false, label: 'Recently active', tone: 'recent' };
    }
    return IDLE_CHAT_ACTIVITY;
  }
  formatToolName(name: string | null | undefined): string {
    return MarkdownRendererService.prettifyToolName(name || 'tool');
  }

  peerToolSummary(tc: PeerToolCallView | null | undefined): string {
    const raw = (tc?.input || '').trim();
    if (!raw) return '';
    if (raw.startsWith('{')) {
      try {
        const parsed = JSON.parse(raw) as Record<string, unknown>;
        for (const key of ['toolSummary', 'file_path', 'filePath', 'Path', 'path', 'command', 'cmd', 'pattern', 'query', 'url']) {
          const val = parsed[key];
          if (typeof val === 'string' && val.trim()) {
            const oneLine = val.trim().replace(/\s+/g, ' ');
            return oneLine.length > 90 ? oneLine.slice(0, 89) + '…' : oneLine;
          }
        }
      } catch {
        // Fall through to first-line summary for partial/truncated JSON.
      }
    }
    const firstLine = raw.split(/\r?\n/).find(line => line.trim().length > 0)?.trim() || '';
    return firstLine.length > 90 ? firstLine.slice(0, 89) + '…' : firstLine;
  }

  trackChat(_: number, item: OpenChat): string { return item.chat.id; }
  /** Open tabs and the one in front survive a reload, a closed tab and a restarted phone browser. */
  private saveOpen(): void {
    try {
      localStorage.setItem(this.openKey, JSON.stringify({ open: this.opened.map(item => item.chat.id), active: this.activeId }));
    } catch { /* Storage full or blocked: the tabs still work, they just start over next load. */ }
  }
  private restoreOpen(): void {
    let ids: unknown[] = [];
    let activeId: unknown = null;
    try {
      // Before tabs were kept per browser, they were kept per page as a bare id list.
      const saved: any = JSON.parse(localStorage.getItem(this.openKey) || sessionStorage.getItem(this.openKey) || 'null');
      if (Array.isArray(saved)) ids = saved;
      else if (saved && Array.isArray(saved.open)) { ids = saved.open; activeId = saved.active; }
    } catch { try { localStorage.removeItem(this.openKey); } catch { /* Storage blocked: nothing to restore. */ } }
    const find = (id: unknown) => {
      for (const project of this.projects) {
        const chat = project.chats.find(c => c.id === id);
        if (chat) return { project, chat };
      }
      return null;
    };
    const restored: OpenChat[] = [];
    for (const id of ids) {
      const found = find(id);
      if (found && !restored.some(item => item.chat.id === found.chat.id) && restored.length < ChatWorkspaceComponent.MAX_OPEN_PANES) {
        restored.push(found);
      }
    }
    if (!restored.length) return;
    this.opened = restored;
    const front = restored.find(item => item.chat.id === activeId) || restored[restored.length - 1];
    this.hydratedIds.add(front.chat.id);
    this.activeId = front.chat.id;
    this.saveOpen();
  }
  private fail(err: any): void { this.error = err?.error?.message || err?.message || 'Workspace request failed'; }
}

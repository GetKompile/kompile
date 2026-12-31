import { Component, Inject, OnDestroy, OnInit, Optional } from '@angular/core';
import { CommonModule } from '@angular/common';
import { FormsModule } from '@angular/forms';
import { HttpClient, HttpParams } from '@angular/common/http';
import { MAT_DIALOG_DATA, MatDialog, MatDialogModule, MatDialogRef } from '@angular/material/dialog';
import { MatButtonModule } from '@angular/material/button';
import { Subscription } from 'rxjs';
import { CliTerminalConsoleComponent, CliTerminalLaunchRequest, CliTerminalView } from '../cli-terminal-console/cli-terminal-console.component';
import { CliAuthDialogComponent, CliAuthDialogResult } from '../cli-auth-dialog/cli-auth-dialog.component';
import {
  ChatRouteFieldsComponent, ChatSetupCatalog, ChatSetupSelection, Profile, clearRouteDependents, mergeRouteCatalog
} from '../chat-route-fields/chat-route-fields.component';

export type { ChatSetupCatalog, ChatSetupSelection } from '../chat-route-fields/chat-route-fields.component';
export interface NewChatDialogData {
  url: string;
  workspaceUrl?: string;
  projectId?: string;
  workingDirectory: string;
  name: string;
  initialMode?: 'setup' | 'resume' | 'resume-all';
}
export interface ResumedChatEntry {
  project: {
    id: string;
    name: string;
    workingDirectory: string;
    chats: Array<{
      id: string;
      name: string;
      framework?: string | null;
      model?: string | null;
      nativeSource?: string | null;
      nativeSessionId?: string | null;
      route?: string | null;
    }>;
    available?: boolean;
  };
  chat: {
    id: string;
    name: string;
    framework?: string | null;
    model?: string | null;
    nativeSource?: string | null;
    nativeSessionId?: string | null;
    route?: string | null;
  };
  source?: string;
  sessionId?: string;
}
export interface NewChatDialogResult {
  chat?: { id: string; name: string; framework?: string; model?: string };
  resumed?: ResumedChatEntry[];
  refresh?: boolean;
}
export interface ResumableChatItem {
  sessionId: string;
  source: string;
  sourceDisplayName: string;
  title: string;
  agent?: string | null;
  model?: string | null;
  provider?: string | null;
  workingDirectory?: string | null;
  projectId?: string | null;
  projectName?: string | null;
  messageCount: number;
  lastModifiedMillis: number;
  active: boolean;
  activeReason?: string | null;
}
export interface ResumableSourceOption { source: string; name: string; }
export interface ResumableChatsResponse {
  sessions: ResumableChatItem[];
  sources: ResumableSourceOption[];
  warnings?: string[];
  totalMatching?: number;
}
interface ResumeChatsResponse {
  resumed: ResumedChatEntry[];
  errors?: Array<{ source: string; sessionId: string; error: string }>;
}

const RESUME_WINDOW_OPTIONS: ReadonlyArray<{ minutes: number; label: string }> = [
  { minutes: 0, label: 'Any time' },
  { minutes: 30, label: 'Last 30 minutes' },
  { minutes: 60, label: 'Last 1 hour' },
  { minutes: 120, label: 'Last 2 hours' },
  { minutes: 240, label: 'Last 4 hours' },
  { minutes: 480, label: 'Last 8 hours' },
  { minutes: 1440, label: 'Last 24 hours' }
];

/** Setup discovery/validation is owned by the CLI; no vendor or model catalog is duplicated here. */
@Component({
  selector: 'app-new-chat-dialog', standalone: true,
  imports: [CommonModule, FormsModule, MatDialogModule, MatButtonModule, CliTerminalConsoleComponent, ChatRouteFieldsComponent],
  template: `
    <h2 mat-dialog-title>{{ resumeMode && !fullWizard ? 'Resume chat' : 'New chat' }}</h2>
    <mat-dialog-content>
      <p class="directory" *ngIf="data.workingDirectory">{{ data.workingDirectory }}</p>
      <p>Existing chats keep their own configuration and continue running.</p>
      <div class="tabs">
        <button *ngIf="hasProject" mat-stroked-button type="button" (click)="openBrowserSetup()" [disabled]="saving"
          [attr.aria-pressed]="!fullWizard && !resumeMode" data-testid="new-chat-tab-setup">Browser setup</button>
        <button mat-stroked-button type="button" (click)="openResumeTab()" [disabled]="saving"
          [attr.aria-pressed]="!fullWizard && resumeMode" data-testid="new-chat-tab-resume">Resume chat</button>
        <button *ngIf="hasProject" mat-stroked-button type="button" (click)="openWizard()" [disabled]="saving"
          [attr.aria-pressed]="fullWizard" data-testid="new-chat-tab-wizard">Complete CLI wizard</button>
      </div>
      <p *ngIf="error" role="alert">{{ error }}</p>
      <p *ngIf="loading && !resumeMode" role="status">Discovering setup options…</p>
      <section [hidden]="!fullWizard" *ngIf="wizardMounted">
        <p>The original CLI wizard runs here in this folder. Use <strong>Launch kompile chat</strong> below.
          It includes new sign-in and credential management, installed/downloaded local models (Hugging Face repository, revision or local path),
          workflow templates and team creation (roles, permissions, lead, routing, delegation, approval gates and participant models),
          saved profiles, judge creation/replacement/deletion and fallback defaults, resume and bulk resume, and terminal/browser destination.
          Browser-form selections are not submitted to this separate wizard.</p>
        <app-cli-terminal-console [workingDirectory]="data.workingDirectory" [visible]="fullWizard"
          [launchRequest]="terminalLaunchRequest" (commandExited)="onTerminalExited($event)"></app-cli-terminal-console>
        <button mat-button type="button" (click)="reload(true)" [disabled]="loading || saving">Reload saved profiles and teams</button>
      </section>
      <form [hidden]="fullWizard" (ngSubmit)="create()">
        <label *ngIf="!resumeMode">Chat title<input name="title" [(ngModel)]="name" required maxlength="256" [disabled]="saving"></label>
        <fieldset *ngIf="hasProject && (catalog || !resumeMode)" [disabled]="loading || saving || !catalog">
          <legend>1 · Chat mode and saved configuration</legend>
          <label>Mode<select name="mode" [(ngModel)]="selection.mode" (ngModelChange)="change('mode')">
            <option *ngFor="let m of catalog?.modes" [value]="m.id">{{m.label}}</option>
          </select></label>
          <label *ngIf="!resumeMode">Saved project profile<select name="profile" [(ngModel)]="selection.profile" (ngModelChange)="change('profile')">
            <option value="">Fresh setup / folder defaults</option><option *ngFor="let p of catalog?.profiles" [value]="p.name">{{p.label}} · {{p.mode}}</option>
          </select></label>
          <label *ngIf="selection.mode === 'workflow'">Lead mode<select name="leadMode" [(ngModel)]="selection.leadMode" (ngModelChange)="change('leadMode')">
            <option *ngFor="let l of catalog?.leadModes" [value]="l.id">{{l.label}}</option>
          </select></label>
        </fieldset>
        <fieldset *ngIf="resumeMode" class="resume-panel" [disabled]="saving" data-testid="resume-chat-panel">
          <legend>{{ bulkResumeMode ? 'Resume recent chats in the web harness' : 'Resume a previous chat in the web harness' }}</legend>
          <div class="resume-submodes">
            <button mat-stroked-button type="button" (click)="setResumeSubMode('resume')" [attr.aria-pressed]="!bulkResumeMode"
              data-testid="resume-submode-single">Single chat</button>
            <button mat-stroked-button type="button" (click)="setResumeSubMode('resume-all')" [attr.aria-pressed]="bulkResumeMode"
              data-testid="resume-submode-bulk">Bulk / recent</button>
            <button mat-button type="button" class="resume-refresh-btn" (click)="loadResumable(true)" [disabled]="resumableLoading || saving"
              data-testid="resume-refresh-btn">{{ resumableLoading ? 'Refreshing…' : 'Refresh list' }}</button>
          </div>
          <div class="resume-filters">
            <label *ngIf="hasProject">Scope<select name="resumeScope" [(ngModel)]="resumeScope" (ngModelChange)="onResumeScopeChange()" data-testid="resume-scope-select">
              <option value="project">This project</option>
              <option value="all">All projects</option>
            </select></label>
            <label>Source<select name="resumeSource" [(ngModel)]="resumeSource" data-testid="resume-source-select">
              <option value="all">All sources</option>
              <option *ngFor="let s of resumableSources" [value]="s.source">{{ s.name }}</option>
            </select></label>
            <label>Activity<select name="resumeWindow" [(ngModel)]="resumeWindowMinutes" data-testid="resume-window-select">
              <option *ngFor="let w of resumeWindowOptions" [ngValue]="w.minutes">{{ w.label }}</option>
            </select></label>
          </div>
          <label class="resume-search-label">Search conversations
            <input type="search" name="resumeQuery" [(ngModel)]="resumeQuery"
              placeholder="Filter by title, project, model, source, or session ID…" data-testid="resume-search-input">
          </label>
          <div class="resume-bulk-bar" *ngIf="bulkResumeMode && filteredResumableChats.length">
            <span>{{ selectedResumeTargets.length }} selected of {{ filteredResumableChats.length }} shown</span>
            <div class="resume-bulk-actions">
              <button mat-button type="button" (click)="selectAllFilteredResumable()" data-testid="resume-select-all">Select all shown</button>
              <button mat-button type="button" (click)="clearResumableSelection()" [disabled]="selectedResumeKeys.size === 0" data-testid="resume-clear-selection">Clear</button>
            </div>
          </div>
          <p *ngIf="resumableWarnings.length" class="resume-warnings" role="status">{{ resumableWarnings.join(' · ') }}</p>
          <p *ngIf="resumableLoading && !resumableChats.length" role="status">Loading resumable conversations…</p>
          <div *ngIf="!resumableLoading && !filteredResumableChats.length" class="resume-empty" data-testid="resume-empty-state">
            <p>No matching conversations found.</p>
            <div class="resume-empty-actions">
              <button *ngIf="hasProject && resumeScope === 'project'" mat-stroked-button type="button" (click)="resumeScope = 'all'; onResumeScopeChange()">Search all projects</button>
              <button *ngIf="resumeWindowMinutes > 0" mat-stroked-button type="button" (click)="resumeWindowMinutes = 0">Show any time</button>
              <button *ngIf="resumeQuery.trim() || resumeSource !== 'all'" mat-stroked-button type="button" (click)="resumeQuery = ''; resumeSource = 'all'">Clear filters</button>
            </div>
          </div>
          <div class="resume-list" *ngIf="filteredResumableChats.length" role="listbox" [attr.aria-multiselectable]="bulkResumeMode" data-testid="resume-chat-list">
            <button type="button" class="resume-row" *ngFor="let item of filteredResumableChats; trackBy: trackResumable"
              [class.selected]="isResumeSelected(item)"
              [attr.aria-selected]="isResumeSelected(item)"
              [attr.data-session-id]="item.sessionId"
              [attr.data-source]="item.source"
              data-testid="resume-chat-item"
              (click)="toggleResumeItem(item)"
              (dblclick)="!bulkResumeMode && resumeSingleItem(item)">
              <input *ngIf="bulkResumeMode" type="checkbox" class="resume-checkbox"
                [checked]="isResumeSelected(item)" tabindex="-1" aria-hidden="true">
              <span class="resume-source-dot" [style.background]="sourceColor(item.source)"></span>
              <span class="resume-row-body">
                <span class="resume-row-top">
                  <span class="resume-title" [title]="item.title">{{ item.title }}</span>
                  <span class="resume-source-badge">{{ item.sourceDisplayName }}</span>
                  <span *ngIf="item.active" class="resume-active-badge">{{ item.activeReason || 'Active' }}</span>
                </span>
                <span class="resume-row-meta">
                  <span *ngIf="resumeScope === 'all' && item.projectName" [title]="item.workingDirectory || ''">{{ item.projectName }}</span>
                  <span *ngIf="item.model">{{ item.model }}</span>
                  <span *ngIf="item.messageCount > 0">{{ item.messageCount }} {{ item.messageCount === 1 ? 'msg' : 'msgs' }}</span>
                  <span *ngIf="item.lastModifiedMillis > 0">{{ formatRelativeTime(item.lastModifiedMillis) }}</span>
                  <span class="resume-session-id">{{ shortSessionId(item.sessionId) }}</span>
                </span>
              </span>
            </button>
          </div>
          <div class="resume-footer-actions">
            <button mat-flat-button color="primary" type="submit" [disabled]="saving || resumableLoading || !canResume"
              data-testid="resume-submit-btn">{{ resumeSubmitLabel }}</button>
            <button *ngIf="hasProject" mat-button type="button" (click)="openWizard()" [disabled]="saving"
              data-testid="resume-open-wizard-btn">Open CLI resume wizard</button>
          </div>
        </fieldset>
        <app-chat-route-fields *ngIf="!resumeMode" [catalog]="catalog" [selection]="selection" [disabled]="loading || saving"
          [nativeMode]="nativeMode" [firstStep]="2" (fieldChange)="change($event)" (refresh)="reload(true)"
          (wizard)="openWizard()" (authLogin)="openAuthLogin($event)"></app-chat-route-fields>
        <fieldset *ngIf="selection.mode === 'workflow'" [disabled]="loading || saving || !catalog">
          <legend>4 · Workflow</legend>
          <label>Saved team<select name="workflow" [(ngModel)]="selection.workflow"><option value="">Choose a team</option>
            <option *ngFor="let w of catalog?.workflows" [value]="w.name">{{w.label}}</option></select></label>
          <button mat-button type="button" (click)="openWizard()">Templates / create or edit a team in the complete wizard</button>
        </fieldset>
        <fieldset *ngIf="!resumeMode" [disabled]="loading || saving || !catalog">
          <legend>5 · Destination, profile and judge defaults</legend>
          <label>Destination<select name="destination" [(ngModel)]="destination"><option value="web">Web chat</option><option value="terminal">CLI terminal</option></select></label>
          <label>Configuration save scope<select name="saveScope" [(ngModel)]="selection.saveScope"><option value="session">This session only</option>
            <option value="project">Project defaults</option><option value="global">Global defaults</option></select></label>
          <label>Save as project profile (optional)<input name="saveProfile" [(ngModel)]="selection.saveProfile"></label>
          <label><input name="replace" type="checkbox" [(ngModel)]="selection.replaceProfile"> Replace a profile with that name</label>
          <p>Judge defaults do not enable judges or change chat authentication.</p>
          <label *ngFor="let vendor of judgeVendors">{{vendor}} judge profile<select [name]="'judge-' + vendor" [(ngModel)]="judges[vendor]">
            <option value="">Keep current default</option><option *ngFor="let j of judgeProfiles(vendor)" [value]="j.name">{{j.label}} · {{j.model}}</option></select></label>
          <button mat-button type="button" (click)="openWizard()">Create / replace / delete judge profiles and edit fallbacks</button>
        </fieldset>
        <p *ngIf="!resumeMode && terminalRequired">This launch needs the complete CLI wizard. Browser selections are not silently saved or discarded as a web session.</p>
        <button *ngIf="!resumeMode" mat-flat-button type="submit" [disabled]="loading || saving || !catalog || (!terminalRequired && !canCreate)">{{saving ? 'Creating…' : terminalRequired ? 'Continue in complete wizard' : 'Create chat'}}</button>
      </form>
    </mat-dialog-content>
    <mat-dialog-actions align="end"><button mat-button type="button" (click)="close()" [disabled]="saving">{{wizardMounted ? 'Close (CLI keeps running)' : 'Cancel'}}</button></mat-dialog-actions>
  `,
  styles: [`:host {display:block;} .directory {overflow-wrap:anywhere; font-size:.85em;} .tabs {display:flex;gap:8px;flex-wrap:wrap;margin-bottom:16px;}
    .tabs button[aria-pressed="true"] {border-color:var(--accent-color,#1976d2);background:color-mix(in srgb, var(--accent-color,#1976d2) 12%, transparent);font-weight:600;}
    fieldset {border:1px solid var(--border-color,#ccc);border-radius:8px;padding:16px;margin:16px 0;min-width:0;}
    legend {font-weight:600;} label {display:block;margin:10px 0;} input:not([type=checkbox]), select {display:block;box-sizing:border-box;width:100%;padding:8px;font:inherit;
      color:var(--text-primary,#212529);background:var(--bg-body,#fff);border:1px solid var(--border-color,#ccc);border-radius:4px;}
    input[type=checkbox] {margin-right:8px;} [role=alert] {color:var(--status-error-text,#c62828);} section {min-width:0;} [hidden] {display:none!important;}
    .resume-submodes {display:flex;gap:8px;flex-wrap:wrap;align-items:center;margin-bottom:12px;}
    .resume-submodes button[aria-pressed="true"] {border-color:var(--accent-color,#1976d2);background:color-mix(in srgb, var(--accent-color,#1976d2) 12%, transparent);font-weight:600;}
    .resume-refresh-btn {margin-left:auto;}
    .resume-filters {display:grid;grid-template-columns:repeat(auto-fit,minmax(160px,1fr));gap:10px;margin-bottom:8px;}
    .resume-filters label {margin:0;}
    .resume-search-label {margin:8px 0 12px;}
    .resume-bulk-bar {display:flex;justify-content:space-between;align-items:center;flex-wrap:wrap;gap:8px;font-size:.88em;margin-bottom:8px;opacity:.9;}
    .resume-bulk-actions {display:flex;gap:4px;}
    .resume-warnings {font-size:.85em;opacity:.8;margin:6px 0;}
    .resume-empty {padding:16px;text-align:center;border:1px dashed var(--border-color,#ccc);border-radius:6px;margin:8px 0;}
    .resume-empty p {margin:0 0 10px;}
    .resume-empty-actions {display:flex;gap:8px;justify-content:center;flex-wrap:wrap;}
    .resume-list {display:flex;flex-direction:column;gap:6px;max-height:320px;overflow-y:auto;padding-right:2px;margin:8px 0 14px;}
    .resume-row {display:flex;align-items:flex-start;gap:10px;width:100%;text-align:left;padding:10px 12px;border:1px solid var(--border-color,#ccc);
      border-radius:6px;background:var(--bg-body,#fff);color:var(--text-primary,#212529);cursor:pointer;font:inherit;}
    .resume-row:hover {border-color:var(--accent-color,#1976d2);}
    .resume-row.selected {border-color:var(--accent-color,#1976d2);background:color-mix(in srgb, var(--accent-color,#1976d2) 10%, var(--bg-body,#fff));}
    .resume-checkbox {margin:3px 0 0;pointer-events:none;flex:0 0 auto;}
    .resume-source-dot {width:9px;height:9px;border-radius:50%;margin-top:6px;flex:0 0 auto;}
    .resume-row-body {display:flex;flex-direction:column;gap:4px;min-width:0;flex:1;}
    .resume-row-top {display:flex;align-items:center;gap:8px;flex-wrap:wrap;}
    .resume-title {font-weight:600;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;max-width:100%;flex:1 1 auto;min-width:0;}
    .resume-source-badge {font-size:.75em;padding:1px 7px;border-radius:999px;border:1px solid var(--border-color,#ccc);opacity:.9;white-space:nowrap;}
    .resume-active-badge {font-size:.75em;padding:1px 7px;border-radius:999px;background:color-mix(in srgb, #10b981 18%, transparent);color:#047857;font-weight:600;white-space:nowrap;}
    .resume-row-meta {display:flex;flex-wrap:wrap;gap:6px 12px;font-size:.82em;opacity:.78;}
    .resume-session-id {font-family:monospace;font-size:.92em;}
    .resume-footer-actions {display:flex;align-items:center;justify-content:space-between;gap:12px;flex-wrap:wrap;margin-top:12px;}
    :host-context(body.dark-theme) {color-scheme:dark;}
    :host-context(body.dark-theme) .resume-active-badge {color:#34d399;}
    @media(max-width:600px) {fieldset {padding:10px;} input,select {font-size:16px;min-height:44px;}}`]
})
export class NewChatDialogComponent implements OnInit, OnDestroy {
  readonly resumeWindowOptions = RESUME_WINDOW_OPTIONS;
  catalog?: ChatSetupCatalog;
  selection: ChatSetupSelection = { mode: 'standard', profile: '', saveScope: 'session' };
  judges: Record<string, string> = {};
  name: string;
  destination = 'web';
  loading = false;
  saving = false;
  error = '';
  fullWizard = false;
  wizardMounted = false;
  terminalLaunchRequest: CliTerminalLaunchRequest | null = null;

  // Browser resume picker state
  resumableChats: ResumableChatItem[] = [];
  resumableSources: ResumableSourceOption[] = [];
  resumableWarnings: string[] = [];
  resumableLoading = false;
  resumableLoaded = false;
  resumeScope: 'project' | 'all' = 'project';
  resumeSource = 'all';
  resumeQuery = '';
  resumeWindowMinutes = 0;
  selectedResumeKeys = new Set<string>();

  private terminalLaunchNonce = 0;
  private catalogRequest?: Subscription;
  private createRequest?: Subscription;
  private resumableRequest?: Subscription;

  constructor(@Inject(MAT_DIALOG_DATA) public data: NewChatDialogData, private http: HttpClient,
    private dialog: MatDialogRef<NewChatDialogComponent, NewChatDialogResult>,
    @Optional() private dialogs?: MatDialog) {
    this.name = data.name;
    this.resumeScope = this.hasProject ? 'project' : 'all';
  }

  ngOnInit(): void {
    if (this.data.initialMode === 'resume' || this.data.initialMode === 'resume-all') {
      this.selection.mode = this.data.initialMode;
      this.resumeWindowMinutes = this.data.initialMode === 'resume-all' ? 30 : 0;
      this.loadResumable();
      return;
    }
    this.reload();
  }

  ngOnDestroy(): void {
    this.catalogRequest?.unsubscribe();
    this.createRequest?.unsubscribe();
    this.resumableRequest?.unsubscribe();
    delete this.selection.apiKey;
  }

  get workspaceUrl(): string {
    if (this.data.workspaceUrl) return this.data.workspaceUrl;
    return (this.data.url || '').replace(/\/projects\/[^/]+$/, '');
  }
  get projectId(): string {
    if (this.data.projectId) return this.data.projectId;
    const match = (this.data.url || '').match(/\/projects\/([^/]+)$/);
    return match ? decodeURIComponent(match[1]) : '';
  }
  get hasProject(): boolean { return Boolean(this.data.url && this.projectId); }
  get nativeMode(): boolean { return this.selection.mode === 'passthrough' || (this.selection.mode === 'workflow' && this.selection.leadMode === 'passthrough'); }
  get resumeMode(): boolean { return this.selection.mode === 'resume' || this.selection.mode === 'resume-all'; }
  get bulkResumeMode(): boolean { return this.selection.mode === 'resume-all'; }
  /** The CLI decides whether the discovered route can run in a browser; the dialog never guesses. */
  get terminalRequired(): boolean { return this.destination === 'terminal' || (!this.resumeMode && !!this.catalog && !this.catalog.webSupported); }
  get judgeVendors(): string[] { return [...new Set((this.catalog?.judgeProfiles || []).map(j => j.provider!).filter(Boolean))]; }
  judgeProfiles(provider: string): Profile[] { return this.catalog?.judgeProfiles.filter(j => j.provider === provider) || []; }
  get canCreate(): boolean { return !!this.name.trim() && (this.nativeMode ? !!this.selection.passthroughAgent : !!this.selection.model?.trim()) && (this.selection.mode !== 'workflow' || !!this.selection.workflow); }

  get filteredResumableChats(): ResumableChatItem[] {
    const now = Date.now();
    const cutoff = this.resumeWindowMinutes > 0 ? now - this.resumeWindowMinutes * 60_000 : -Infinity;
    const needle = this.resumeQuery.trim().toLowerCase();
    return this.resumableChats.filter(item => {
      if (this.resumeSource !== 'all' && item.source.toLowerCase() !== this.resumeSource.toLowerCase()) return false;
      if (cutoff > -Infinity && !item.active && item.lastModifiedMillis < cutoff) return false;
      if (!needle) return true;
      return [item.title, item.sessionId, item.projectName, item.workingDirectory,
        item.source, item.sourceDisplayName, item.agent, item.model, item.provider]
        .some(v => !!v && v.toLowerCase().includes(needle));
    });
  }

  get selectedResumeTargets(): ResumableChatItem[] {
    return this.filteredResumableChats.filter(item => this.selectedResumeKeys.has(this.resumeKey(item)));
  }

  get canResume(): boolean { return this.selectedResumeTargets.length > 0; }

  get resumeSubmitLabel(): string {
    if (this.saving) return 'Resuming…';
    if (!this.bulkResumeMode) return 'Resume chat';
    const count = this.selectedResumeTargets.length;
    if (count === 0) return 'Resume selected chats';
    return `Resume ${count} ${count === 1 ? 'chat' : 'chats'}`;
  }

  openBrowserSetup(): void {
    if (this.saving || !this.hasProject) return;
    this.fullWizard = false;
    if (this.resumeMode) {
      this.selection.mode = 'standard';
      if (!this.catalog) this.reload();
    }
  }

  openResumeTab(): void {
    if (this.saving) return;
    this.fullWizard = false;
    this.error = '';
    if (!this.resumeMode) {
      this.selection.mode = 'resume';
    }
    this.catalogRequest?.unsubscribe();
    this.loading = false;
    if (!this.resumableLoaded) {
      this.loadResumable();
    }
  }

  setResumeSubMode(mode: 'resume' | 'resume-all'): void {
    if (this.saving || this.selection.mode === mode) return;
    this.selection.mode = mode;
    if (mode === 'resume-all') {
      if (this.resumeWindowMinutes === 0) this.resumeWindowMinutes = 30;
      if (this.selectedResumeKeys.size === 0) this.selectAllFilteredResumable();
    } else {
      // Keep at most one selection when switching back to single-chat resume.
      const first = this.selectedResumeTargets[0];
      this.selectedResumeKeys = first ? new Set([this.resumeKey(first)]) : new Set();
    }
  }

  onResumeScopeChange(): void {
    this.selectedResumeKeys.clear();
    this.loadResumable(false);
  }

  loadResumable(refresh = false): void {
    if (this.saving) return;
    const base = this.workspaceUrl;
    if (!base) {
      this.error = 'Workspace resume endpoint is unavailable.';
      return;
    }
    this.resumableRequest?.unsubscribe();
    this.resumableLoading = true;
    this.error = '';
    let params = new HttpParams().set('scope', this.hasProject ? this.resumeScope : 'all');
    if (this.hasProject && this.projectId) params = params.set('projectId', this.projectId);
    if (refresh) params = params.set('refresh', 'true');
    this.resumableRequest = this.http.get<ResumableChatsResponse>(`${base}/resumable`, { params }).subscribe({
      next: res => {
        this.resumableLoading = false;
        this.resumableLoaded = true;
        this.resumableChats = res.sessions || [];
        this.resumableSources = res.sources || [];
        this.resumableWarnings = res.warnings || [];
        // Drop stale selections no longer in list.
        const validKeys = new Set(this.resumableChats.map(item => this.resumeKey(item)));
        this.selectedResumeKeys = new Set([...this.selectedResumeKeys].filter(k => validKeys.has(k)));
        if (this.bulkResumeMode && this.selectedResumeKeys.size === 0) {
          this.selectAllFilteredResumable();
        }
      },
      error: err => {
        this.resumableLoading = false;
        this.error = err?.error?.message || 'Cannot load resumable conversations';
      }
    });
  }

  resumeKey(item: ResumableChatItem): string { return `${item.source}\0${item.sessionId}`; }
  trackResumable(_index: number, item: ResumableChatItem): string { return `${item.source}\0${item.sessionId}`; }
  isResumeSelected(item: ResumableChatItem): boolean { return this.selectedResumeKeys.has(this.resumeKey(item)); }

  toggleResumeItem(item: ResumableChatItem): void {
    const key = this.resumeKey(item);
    if (this.bulkResumeMode) {
      if (this.selectedResumeKeys.has(key)) this.selectedResumeKeys.delete(key);
      else this.selectedResumeKeys.add(key);
    } else {
      this.selectedResumeKeys = new Set([key]);
    }
  }

  selectAllFilteredResumable(): void {
    const next = new Set(this.selectedResumeKeys);
    for (const item of this.filteredResumableChats) next.add(this.resumeKey(item));
    this.selectedResumeKeys = next;
  }

  clearResumableSelection(): void { this.selectedResumeKeys.clear(); }

  resumeSingleItem(item: ResumableChatItem): void {
    this.selectedResumeKeys = new Set([this.resumeKey(item)]);
    this.resumeSelected();
  }

  resumeSelected(): void {
    if (this.saving || this.resumableLoading) return;
    const chosen = this.selectedResumeTargets;
    if (!chosen.length) return;
    const base = this.workspaceUrl;
    if (!base) {
      this.error = 'Workspace resume endpoint is unavailable.';
      return;
    }
    this.saving = true;
    this.error = '';
    this.dialog.disableClose = true;
    const sessions = chosen.map(item => ({
      source: item.source,
      sessionId: item.sessionId,
      projectId: item.projectId || (this.resumeScope === 'project' ? this.projectId || undefined : undefined),
      workingDirectory: item.workingDirectory || (this.resumeScope === 'project' ? this.data.workingDirectory || undefined : undefined)
    }));
    this.createRequest = this.http.post<ResumeChatsResponse>(`${base}/resume`, { sessions }).subscribe({
      next: res => {
        this.saving = false;
        this.dialog.disableClose = false;
        if (res.resumed && res.resumed.length) {
          this.dialog.close({ resumed: res.resumed });
        } else {
          this.error = res.errors?.[0]?.error || 'Unable to resume selected conversation';
        }
      },
      error: err => {
        this.saving = false;
        this.dialog.disableClose = false;
        this.error = err?.error?.message || 'Unable to resume conversation';
      }
    });
  }

  sourceColor(source: string): string {
    const key = (source || '').toLowerCase();
    if (key.includes('claude')) return '#d97706';
    if (key.includes('codex') || key.includes('openai')) return '#10b981';
    if (key.includes('opencode')) return '#6366f1';
    if (key.includes('gemini') || key.includes('agy') || key.includes('antigravity')) return '#4285f4';
    if (key.includes('qwen')) return '#8b5cf6';
    if (key.includes('pi')) return '#ec4899';
    return '#1976d2';
  }

  shortSessionId(sessionId: string): string {
    if (!sessionId || sessionId.length <= 12) return sessionId || '';
    return `${sessionId.slice(0, 8)}…`;
  }

  formatRelativeTime(millis: number): string {
    if (!millis || millis <= 0) return '';
    const diffSec = Math.max(0, Math.floor((Date.now() - millis) / 1000));
    if (diffSec < 60) return 'just now';
    const diffMin = Math.floor(diffSec / 60);
    if (diffMin < 60) return `${diffMin}m ago`;
    const diffHours = Math.floor(diffMin / 60);
    if (diffHours < 24) return `${diffHours}h ago`;
    const diffDays = Math.floor(diffHours / 24);
    if (diffDays < 30) return `${diffDays}d ago`;
    return new Date(millis).toLocaleDateString();
  }

  openWizard(): void { if (this.saving) return; this.fullWizard = true; this.wizardMounted = true; delete this.selection.apiKey; }
  openAuthLogin(provider?: string): void {
    if (this.saving) return;
    if (this.dialogs) {
      this.dialogs.open<CliAuthDialogComponent, { provider?: string }, CliAuthDialogResult>(CliAuthDialogComponent, {
        data: { provider: provider?.trim() || undefined },
        width: '760px',
        maxWidth: '95vw'
      }).afterClosed().subscribe(result => {
        if (result?.changed) this.reload(true);
      });
      return;
    }
    this.openWizard();
    this.terminalLaunchRequest = {
      action: 'auth-login',
      provider: provider?.trim() || undefined,
      nonce: ++this.terminalLaunchNonce
    };
  }
  onTerminalExited(view: CliTerminalView): void {
    if (view.action === 'auth-login' && view.exitCode === 0) this.reload(true);
  }
  close(): void { this.dialog.close(this.wizardMounted ? {refresh: true} : undefined); }
  change(field: string): void {
    if (field === 'mode' && this.resumeMode) {
      this.catalogRequest?.unsubscribe();
      this.loading = false;
      if (this.selection.mode === 'resume-all' && this.resumeWindowMinutes === 0) {
        this.resumeWindowMinutes = 30;
      }
      if (!this.resumableLoaded) {
        this.loadResumable();
      } else if (this.bulkResumeMode && this.selectedResumeKeys.size === 0) {
        this.selectAllFilteredResumable();
      }
      return;
    }
    clearRouteDependents(this.selection, field);
    if (field === 'model' && this.catalog) {
      const selectedModel = this.catalog.models.find(m => m.id === this.selection.model);
      if (selectedModel?.thinkingOptions) {
        const fastModeSupported = selectedModel.fastModeSupported ?? this.catalog.fastModeSupported;
        this.catalog = { ...this.catalog, thinkingOptions: selectedModel.thinkingOptions, fastModeSupported };
        if (!fastModeSupported) this.selection.fastMode = false;
        if (this.selection.thinking && !selectedModel.thinkingOptions.some(t => t.value === this.selection.thinking)) {
          delete this.selection.thinking;
        }
        return;
      }
    }
    if (field === 'profile' && this.selection.profile) {
      const profile = this.catalog?.profiles.find(p => p.name === this.selection.profile);
      if (profile && this.selection.mode !== 'workflow') this.selection.mode = profile.mode;
    }
    this.reload();
  }
  reload(refresh = false): void {
    if (this.saving || this.resumeMode || !this.hasProject) return;
    this.catalogRequest?.unsubscribe(); this.loading = true; this.error = '';
    // Discovery never receives a newly typed secret. Only create submits it over the request body.
    const {apiKey, judges, saveProfile, replaceProfile, ...selection} = this.selection;
    const body: { selection: typeof selection; refresh?: boolean } = refresh ? { selection, refresh: true } : { selection };
    this.catalogRequest = this.http.post<ChatSetupCatalog>(`${this.data.url}/chat-setup/options`, body).subscribe({
      next: catalog => {
        this.loading = false;
        if (!catalog.available) { this.error = catalog.status || 'CLI setup is unavailable. Check the local CLI installation.'; return; }
        this.catalog = catalog;
        this.selection = mergeRouteCatalog(catalog, selection, {apiKey: apiKey || undefined, saveProfile: saveProfile || undefined, replaceProfile});
      }, error: err => { this.loading = false; this.error = err?.error?.message || 'Cannot discover setup options'; }
    });
  }
  create(): void {
    if (this.resumeMode) { this.resumeSelected(); return; }
    if (this.loading || this.saving || !this.catalog) return;
    if (this.terminalRequired) { this.openWizard(); return; }
    if (!this.canCreate) return;
    this.saving = true; this.error = ''; this.dialog.disableClose = true;
    const judges = Object.entries(this.judges).filter(([,profile]) => !!profile).map(([provider, profile]) => ({action: 'activate', provider, profile}));
    this.createRequest = this.http.post<NewChatDialogResult['chat']>(`${this.data.url}/chat-setup/create`, {name: this.name.trim(), selection: {...this.selection, judges}}).subscribe({
      next: chat => { this.saving = false; this.dialog.disableClose = false; delete this.selection.apiKey; this.dialog.close({chat}); },
      error: err => { this.saving = false; this.dialog.disableClose = false; this.error = err?.error?.message || 'Cannot create chat'; }
    });
  }
}

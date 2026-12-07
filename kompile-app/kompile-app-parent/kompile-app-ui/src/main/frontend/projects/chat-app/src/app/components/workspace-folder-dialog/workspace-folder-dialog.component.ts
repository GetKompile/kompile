/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */

import { CommonModule } from '@angular/common';
import { HttpClient } from '@angular/common/http';
import { Component, Inject, OnInit, Optional } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { MatButtonModule } from '@angular/material/button';
import { MAT_DIALOG_DATA, MatDialogModule, MatDialogRef } from '@angular/material/dialog';
import { MatIconModule } from '@angular/material/icon';
import { BaseService } from '@shared/services/base.service';

export interface HostBrowseEntry {
  name: string;
  path: string;
  gitRepo: boolean;
}

export interface HostDirectoryBrowse {
  path: string;
  parent: string | null;
  directories: HostBrowseEntry[];
  roots?: string[];
  home?: string | null;
}

export interface WorkspaceFolderDialogProject {
  id: string;
  name: string;
  workingDirectory: string;
  chats: any[];
  available?: boolean;
}

export interface WorkspaceFolderDialogData {
  /** 'workspace' registers/creates a multi-project workspace folder; 'pick-path' returns a selected host path. */
  mode?: 'workspace' | 'pick-path';
  title?: string;
  subtitle?: string;
  confirmLabel?: string;
  initialPath?: string;
  includeHidden?: boolean;
  startNewFolder?: boolean;
  /** Override browse endpoint (defaults to workspace browse in workspace mode, auth browse in pick-path mode). */
  browseUrl?: string;
  workspaceUrl?: string;
}

export interface WorkspaceFolderDialogResult {
  path?: string;
  project?: WorkspaceFolderDialogProject;
  created?: boolean;
}

/**
 * Proper modal host folder picker for adding/creating multi-project workspace folders
 * and for choosing custom 3rd-party harness install or chat data directories.
 */
@Component({
  selector: 'app-workspace-folder-dialog',
  standalone: true,
  imports: [CommonModule, FormsModule, MatButtonModule, MatDialogModule, MatIconModule],
  template: `
    <div class="folder-dialog" data-testid="workspace-folder-dialog">
      <div class="dialog-header">
        <div>
          <h2>{{ dialogTitle }}</h2>
          <p class="dialog-sub">{{ dialogSubtitle }}</p>
        </div>
        <button mat-icon-button type="button" (click)="close()" aria-label="Close folder browser">
          <mat-icon>close</mat-icon>
        </button>
      </div>

      <!-- Path navigation bar -->
      <form class="path-bar" (ngSubmit)="browse(pathInput)">
        <button mat-icon-button type="button" (click)="goUp()" [disabled]="loading || !current?.parent"
          aria-label="Parent folder" title="Go to parent folder">
          <mat-icon>arrow_upward</mat-icon>
        </button>
        <button mat-icon-button type="button" *ngIf="current?.home" (click)="browse(current!.home!)"
          [disabled]="loading" aria-label="Home folder" title="Go to home directory">
          <mat-icon>home</mat-icon>
        </button>
        <input type="text" class="path-input" name="pathInput" [(ngModel)]="pathInput"
          placeholder="Enter absolute folder path (e.g. C:\\Users\\you\\code or /home/you/code)"
          [disabled]="loading || saving" data-testid="folder-dialog-path-input">
        <button mat-stroked-button type="submit" [disabled]="loading || saving || !pathInput.trim()">Go</button>
      </form>

      <!-- Windows drive / filesystem root switcher + hidden folder toggle -->
      <div class="toolbar-row">
        <div class="roots-bar" *ngIf="roots.length > 1" aria-label="Host drives">
          <span class="roots-label">Drives:</span>
          <button mat-stroked-button type="button" class="root-chip" *ngFor="let root of roots"
            [class.active]="isUnderRoot(root)" (click)="browse(root)" [disabled]="loading || saving"
            [attr.data-testid]="'folder-dialog-root-' + root">
            {{ root }}
          </button>
        </div>
        <label class="hidden-toggle">
          <input type="checkbox" name="includeHidden" [(ngModel)]="includeHidden"
            (ngModelChange)="browse(current?.path || pathInput)" [disabled]="loading || saving">
          Show hidden folders
        </label>
        <button *ngIf="isWorkspaceMode" mat-stroked-button type="button" class="new-folder-toggle"
          (click)="toggleNewFolder()" [disabled]="loading || saving || !current?.path"
          data-testid="folder-dialog-new-toggle">
          <mat-icon>create_new_folder</mat-icon> New folder here
        </button>
      </div>

      <!-- Inline new-folder creation form inside the browsed directory -->
      <form *ngIf="isWorkspaceMode && showNewFolder" class="new-folder-bar" (ngSubmit)="createNewFolder()"
        data-testid="folder-dialog-new-form">
        <input type="text" name="newFolderName" [(ngModel)]="newFolderName"
          placeholder="New project folder name" [disabled]="saving" data-testid="folder-dialog-new-name" required>
        <button mat-flat-button color="primary" type="submit" [disabled]="saving || !newFolderName.trim() || !current?.path"
          data-testid="folder-dialog-new-submit">
          {{ saving ? 'Creating…' : 'Create & Add' }}
        </button>
        <button mat-button type="button" (click)="showNewFolder = false; newFolderName = ''" [disabled]="saving">Cancel</button>
      </form>

      <div *ngIf="error" class="dialog-error" role="alert" data-testid="folder-dialog-error">{{ error }}</div>

      <!-- Directory listing -->
      <div class="dir-list-panel" data-testid="folder-dialog-list">
        <div *ngIf="loading" class="dir-status" role="status">Loading folders…</div>
        <ng-container *ngIf="!loading && current">
          <div *ngIf="!current.directories.length" class="dir-status">
            No subfolders in <code>{{ current.path }}</code>.
          </div>
          <div *ngFor="let entry of current.directories; trackBy: trackEntry"
            class="dir-row"
            [class.selected]="selectedPath === entry.path"
            (click)="selectEntry(entry)"
            (dblclick)="browse(entry.path)"
            [attr.data-testid]="'folder-dialog-entry-' + entry.name">
            <mat-icon class="dir-icon" [class.git]="entry.gitRepo">{{ entry.gitRepo ? 'source' : 'folder' }}</mat-icon>
            <span class="dir-name" [title]="entry.path">{{ entry.name }}</span>
            <span *ngIf="entry.gitRepo" class="git-badge">git</span>
            <button mat-icon-button type="button" class="open-sub-btn"
              (click)="$event.stopPropagation(); browse(entry.path)"
              aria-label="Open subfolder" title="Open {{ entry.name }}">
              <mat-icon>chevron_right</mat-icon>
            </button>
          </div>
        </ng-container>
      </div>

      <!-- Footer showing active target path & primary confirm button -->
      <div class="dialog-footer">
        <div class="target-preview" [title]="effectiveTargetPath">
          <span class="target-label">Selected:</span>
          <code>{{ effectiveTargetPath || '—' }}</code>
        </div>
        <div class="footer-actions">
          <button mat-button type="button" (click)="close()" [disabled]="saving">Cancel</button>
          <button mat-flat-button color="primary" type="button"
            (click)="confirmSelection()"
            [disabled]="saving || loading || !effectiveTargetPath"
            data-testid="folder-dialog-confirm">
            {{ saving ? 'Adding…' : confirmLabel }}
          </button>
        </div>
      </div>
    </div>
  `,
  styles: [`
    :host {
      display: block;
      color: var(--text-primary, #111827);
      background: var(--bg-surface, #ffffff);
    }
    .folder-dialog {
      display:flex; flex-direction:column; gap:12px; padding:18px 20px; width:100%; box-sizing:border-box;
      background: var(--bg-surface, #ffffff);
      color: var(--text-primary, #111827);
    }
    .dialog-header { display:flex; justify-content:space-between; align-items:flex-start; gap:12px; }
    .dialog-header h2 { margin:0; font-size:18px; font-weight:600; color: var(--text-primary, #111827); }
    .dialog-sub { margin:4px 0 0; font-size:13px; color: var(--text-secondary, #4b5563); }
    .path-bar { display:flex; align-items:center; gap:6px; }
    .path-input {
      flex:1; min-width:0; padding:8px 10px;
      border:1px solid var(--border-color, #cbd5e1);
      border-radius:6px; font-family:monospace; font-size:13px;
      background: var(--bg-body, #f8fafc);
      color: var(--text-primary, #111827);
    }
    .path-input::placeholder, .new-folder-bar input::placeholder { color: var(--text-secondary, #6b7280); opacity: 0.9; }
    .path-input:focus, .new-folder-bar input:focus {
      outline: 2px solid var(--color-primary, #1976d2);
      outline-offset: -1px;
    }
    .toolbar-row { display:flex; flex-wrap:wrap; align-items:center; gap:10px; justify-content:space-between; }
    .roots-bar { display:flex; flex-wrap:wrap; align-items:center; gap:4px; }
    .roots-label { font-size:12px; font-weight:500; color: var(--text-secondary, #4b5563); margin-right:2px; }
    .root-chip {
      min-width:0; padding:0 10px; line-height:28px; height:28px; font-size:12px; font-family:monospace;
      color: var(--text-primary, #111827); border-color: var(--border-color, #cbd5e1);
    }
    .root-chip.active {
      border-color: var(--color-primary, #1976d2);
      background: rgba(25, 118, 210, 0.12);
      color: var(--color-primary, #1976d2);
      font-weight:600;
    }
    .hidden-toggle {
      display:inline-flex; align-items:center; gap:6px; font-size:12px; cursor:pointer; user-select:none;
      color: var(--text-primary, #1f2937);
    }
    .new-folder-toggle { height:32px; font-size:12px; }
    .new-folder-bar {
      display:flex; align-items:center; gap:8px; padding:8px 10px;
      border:1px solid var(--border-color, #cbd5e1); border-radius:6px;
      background: var(--bg-surface-elevated, #f1f5f9);
    }
    .new-folder-bar input {
      flex:1; min-width:0; padding:6px 8px;
      border:1px solid var(--border-color, #cbd5e1);
      border-radius:4px; font-size:13px;
      background: var(--bg-body, #ffffff);
      color: var(--text-primary, #111827);
    }
    .dialog-error {
      padding:8px 10px; border-radius:6px; font-size:13px;
      background:rgba(211, 47, 47, 0.12); color:#dc2626; border:1px solid rgba(211, 47, 47, 0.35);
    }
    .dir-list-panel {
      border:1px solid var(--border-color, #cbd5e1); border-radius:8px;
      height:320px; overflow-y:auto;
      background: var(--bg-body, #f8fafc);
      color: var(--text-primary, #111827);
    }
    .dir-status { padding:20px; text-align:center; font-size:13px; color: var(--text-secondary, #4b5563); }
    .dir-row {
      display:flex; align-items:center; gap:8px; padding:7px 8px 7px 12px;
      border-bottom:1px solid var(--border-color, #e2e8f0);
      color: var(--text-primary, #111827);
      cursor:pointer; user-select:none;
      transition: background-color 0.12s ease;
    }
    .dir-row:hover { background: rgba(25, 118, 210, 0.10); }
    .dir-row.selected {
      background: rgba(25, 118, 210, 0.20);
      font-weight: 600;
    }
    .dir-icon { font-size:18px; width:18px; height:18px; color: var(--text-secondary, #4b5563); flex-shrink:0; }
    .dir-icon.git { color: var(--color-primary, #1976d2); }
    .dir-name {
      flex:1; min-width:0; overflow:hidden; text-overflow:ellipsis; white-space:nowrap;
      font-size:13px; color: var(--text-primary, #111827);
    }
    .git-badge {
      font-size:10px; text-transform:uppercase; padding:2px 7px; border-radius:10px;
      background: rgba(25, 118, 210, 0.15); color: var(--color-primary, #1976d2); font-weight:600;
    }
    .open-sub-btn {
      width:28px; height:28px; padding:2px; display:inline-flex; align-items:center; justify-content:center;
      color: var(--text-secondary, #4b5563);
    }
    .dialog-footer {
      display:flex; flex-wrap:wrap; align-items:center; justify-content:space-between; gap:10px;
      padding-top:8px; border-top:1px solid var(--border-color, #e2e8f0);
    }
    .target-preview {
      flex:1; min-width:180px; overflow:hidden; text-overflow:ellipsis; white-space:nowrap;
      font-size:12px; color: var(--text-secondary, #4b5563);
    }
    .target-preview code { color: var(--text-primary, #111827); font-weight: 500; }
    .target-label { font-weight:600; margin-right:6px; color: var(--text-primary, #111827); }
    .footer-actions { display:flex; align-items:center; gap:8px; flex-shrink:0; }

    :host-context(body.dark-theme) {
      color-scheme: dark;
      color: var(--text-primary, #f1f5f9);
      background: var(--bg-surface, #1e2128);
    }
    :host-context(body.dark-theme) .folder-dialog {
      background: var(--bg-surface, #1e2128);
      color: var(--text-primary, #f1f5f9);
    }
    :host-context(body.dark-theme) .dialog-header h2,
    :host-context(body.dark-theme) .dir-name,
    :host-context(body.dark-theme) .hidden-toggle,
    :host-context(body.dark-theme) .target-label,
    :host-context(body.dark-theme) .target-preview code {
      color: var(--text-primary, #f1f5f9);
    }
    :host-context(body.dark-theme) .dialog-sub,
    :host-context(body.dark-theme) .roots-label,
    :host-context(body.dark-theme) .dir-status,
    :host-context(body.dark-theme) .dir-icon,
    :host-context(body.dark-theme) .open-sub-btn,
    :host-context(body.dark-theme) .target-preview {
      color: var(--text-secondary, #cbd5e1);
    }
    :host-context(body.dark-theme) .path-input,
    :host-context(body.dark-theme) .dir-list-panel,
    :host-context(body.dark-theme) .new-folder-bar input {
      background: var(--bg-body, #14171d);
      color: var(--text-primary, #f1f5f9);
      border-color: var(--border-color, #334155);
    }
    :host-context(body.dark-theme) .new-folder-bar {
      background: var(--bg-surface-elevated, #262a33);
      border-color: var(--border-color, #334155);
    }
    :host-context(body.dark-theme) .dir-row {
      border-bottom-color: rgba(148, 163, 184, 0.16);
    }
    :host-context(body.dark-theme) .dir-row:hover { background: rgba(96, 165, 250, 0.14); }
    :host-context(body.dark-theme) .dir-row.selected { background: rgba(96, 165, 250, 0.24); }
    :host-context(body.dark-theme) .dir-icon.git,
    :host-context(body.dark-theme) .git-badge,
    :host-context(body.dark-theme) .root-chip.active { color: #93c5fd; border-color: #60a5fa; }
    :host-context(body.dark-theme) .git-badge { background: rgba(96, 165, 250, 0.2); }
    :host-context(body.dark-theme) .dialog-error { color: #fca5a5; background: rgba(239, 68, 68, 0.16); }
  `]
})
export class WorkspaceFolderDialogComponent implements OnInit {
  current: HostDirectoryBrowse | null = null;
  pathInput = '';
  selectedPath = '';
  includeHidden = false;
  loading = false;
  saving = false;
  error = '';
  showNewFolder = false;
  newFolderName = '';

  constructor(
    private readonly http: HttpClient,
    private readonly base: BaseService,
    private readonly dialogRef: MatDialogRef<WorkspaceFolderDialogComponent, WorkspaceFolderDialogResult>,
    @Optional() @Inject(MAT_DIALOG_DATA) private readonly data?: WorkspaceFolderDialogData
  ) {
    this.includeHidden = this.data?.includeHidden ?? !this.isWorkspaceMode;
    this.showNewFolder = !!this.data?.startNewFolder && this.isWorkspaceMode;
  }

  get isWorkspaceMode(): boolean {
    return (this.data?.mode || 'workspace') === 'workspace';
  }

  get dialogTitle(): string {
    return this.data?.title || (this.isWorkspaceMode ? 'Add Project Folder to Workspace' : 'Select Folder');
  }

  get dialogSubtitle(): string {
    return this.data?.subtitle || (this.isWorkspaceMode
      ? 'Browse to an existing project folder or create a new one. Double-click a folder to open it.'
      : 'Browse to a directory on this host and click Select Folder.');
  }

  get confirmLabel(): string {
    return this.data?.confirmLabel || (this.isWorkspaceMode ? 'Add Folder to Workspace' : 'Select Folder');
  }

  get roots(): string[] {
    return this.current?.roots || [];
  }

  get effectiveTargetPath(): string {
    return (this.selectedPath || this.current?.path || this.pathInput || '').trim();
  }

  private get workspaceUrl(): string {
    return this.data?.workspaceUrl || `${this.base.backendUrl}/agents/chat/workspace`;
  }

  private get browseUrl(): string {
    if (this.data?.browseUrl) return this.data.browseUrl;
    return this.isWorkspaceMode
      ? `${this.workspaceUrl}/browse`
      : `${this.base.backendUrl}/agents/chat/auth/browse`;
  }

  ngOnInit(): void {
    const startPath = (this.data?.initialPath || '').trim();
    this.pathInput = startPath;
    this.browse(startPath || undefined);
  }

  trackEntry(_index: number, entry: HostBrowseEntry): string {
    return entry.path;
  }

  isUnderRoot(root: string): boolean {
    const cur = (this.current?.path || '').toLowerCase();
    return !!cur && cur.startsWith(root.toLowerCase());
  }

  browse(path?: string): void {
    if (this.loading || this.saving) return;
    this.loading = true;
    this.error = '';
    const params: string[] = [];
    if (path && path.trim()) {
      params.push(`path=${encodeURIComponent(path.trim())}`);
    }
    if (this.includeHidden) {
      params.push('includeHidden=true');
    }
    const qs = params.length ? `?${params.join('&')}` : '';
    this.http.get<HostDirectoryBrowse>(`${this.browseUrl}${qs}`).subscribe({
      next: result => {
        this.current = result;
        this.pathInput = result.path;
        this.selectedPath = '';
        this.loading = false;
      },
      error: err => {
        this.loading = false;
        // If an initial custom path did not exist yet (e.g. first time configuring a path), fall back to default browse.
        if (path && !this.current) {
          this.browse(undefined);
          return;
        }
        this.error = err?.error?.message || err?.message || 'Cannot browse directory';
      }
    });
  }

  goUp(): void {
    if (this.current?.parent) {
      this.browse(this.current.parent);
    }
  }

  selectEntry(entry: HostBrowseEntry): void {
    this.selectedPath = this.selectedPath === entry.path ? '' : entry.path;
  }

  toggleNewFolder(): void {
    this.showNewFolder = !this.showNewFolder;
    this.error = '';
    if (!this.showNewFolder) {
      this.newFolderName = '';
    }
  }

  createNewFolder(): void {
    const parent = (this.current?.path || '').trim();
    const name = this.newFolderName.trim();
    if (!this.isWorkspaceMode || this.saving || !parent || !name) return;
    this.saving = true;
    this.error = '';
    this.http.post<WorkspaceFolderDialogProject>(`${this.workspaceUrl}/projects/new`, {
      parentDirectory: parent,
      name
    }).subscribe({
      next: project => {
        this.saving = false;
        this.dialogRef.close({ path: project.workingDirectory, project, created: true });
      },
      error: err => {
        this.saving = false;
        this.error = err?.error?.message || err?.message || 'Failed to create project folder';
      }
    });
  }

  confirmSelection(): void {
    const target = this.effectiveTargetPath;
    if (!target || this.saving) return;
    if (!this.isWorkspaceMode) {
      this.dialogRef.close({ path: target });
      return;
    }
    this.saving = true;
    this.error = '';
    this.http.post<WorkspaceFolderDialogProject>(`${this.workspaceUrl}/projects`, {
      workingDirectory: target
    }).subscribe({
      next: project => {
        this.saving = false;
        this.dialogRef.close({ path: project.workingDirectory, project, created: false });
      },
      error: err => {
        this.saving = false;
        this.error = err?.error?.message || err?.message || 'Failed to add folder to workspace';
      }
    });
  }

  close(): void {
    this.dialogRef.close();
  }
}

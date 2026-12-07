/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
import { CommonModule } from '@angular/common';
import { Component, OnInit, Optional } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { MatButtonModule } from '@angular/material/button';
import { MatCardModule } from '@angular/material/card';
import { MatCheckboxModule } from '@angular/material/checkbox';
import { MatDialog, MatDialogModule } from '@angular/material/dialog';
import { MatFormFieldModule } from '@angular/material/form-field';
import {
  WorkspaceFolderDialogComponent,
  WorkspaceFolderDialogData,
  WorkspaceFolderDialogResult
} from '../workspace-folder-dialog/workspace-folder-dialog.component';
import { MatIconModule } from '@angular/material/icon';
import { MatInputModule } from '@angular/material/input';
import { MatProgressBarModule } from '@angular/material/progress-bar';
import { MatProgressSpinnerModule } from '@angular/material/progress-spinner';
import { MatSelectModule } from '@angular/material/select';
import { MatSlideToggleModule } from '@angular/material/slide-toggle';
import { MatSnackBar, MatSnackBarModule } from '@angular/material/snack-bar';
import { MatTabsModule } from '@angular/material/tabs';
import { MatTooltipModule } from '@angular/material/tooltip';
import { finalize } from 'rxjs/operators';
import {
  ArchivedSessionEntryDto,
  BrowseEntryDto,
  CacheChildEntryDto,
  GcActionKind,
  GcConfigDto,
  GcExecuteRequestDto,
  GcExecuteResponse,
  GcTargetResultDto,
  HarnessStorageService,
  HotSessionEntryDto,
  LogRetentionConfigDto,
  ManagedCacheEntryDto,
  SessionScratchEntryDto,
  StorageBrowseResponse,
  StorageBrowseRoot,
  StorageCategoryDto,
  StorageOverviewResponse
} from './storage-page.service';

interface PendingConfirmation {
  action: GcActionKind;
  targets: string[];
  irreversibleIds: string[];
  label: string;
}

interface PendingCacheClear {
  kind: 'cache' | 'system-tmp';
  cacheId?: string;
  subpath?: string | null;
  label: string;
  sizeFormatted: string;
}

@Component({
  selector: 'app-storage-page',
  standalone: true,
  imports: [
    CommonModule,
    FormsModule,
    MatButtonModule,
    MatCardModule,
    MatCheckboxModule,
    MatDialogModule,
    MatFormFieldModule,
    MatIconModule,
    MatInputModule,
    MatProgressBarModule,
    MatProgressSpinnerModule,
    MatSelectModule,
    MatSlideToggleModule,
    MatSnackBarModule,
    MatTabsModule,
    MatTooltipModule
  ],
  templateUrl: './storage-page.component.html',
  styleUrls: ['./storage-page.component.css']
})
export class StoragePageComponent implements OnInit {
  selectedTabIndex = 0;

  loadingOverview = false;
  loadingBrowse = false;
  runningGc = false;
  savingGcConfig = false;
  savingLogConfig = false;
  busySessionId = '';
  clearingCacheKey = '';

  error = '';
  workingDirectory = '';

  overview: StorageOverviewResponse | null = null;
  browseRoot: StorageBrowseRoot = 'kompile-home';
  browsePath = '';
  browseFilter = '';
  browseResult: StorageBrowseResponse | null = null;

  // Managed Caches & Tmp state
  cacheScopeFilter: 'all' | 'kompile-cache' | 'external' | 'project' = 'all';
  pendingCacheClear: PendingCacheClear | null = null;

  // GC Console state
  selectedTargets = new Set<string>();
  targetCategoryFilter = 'all';
  gcOlderThanDays: number | null = null;
  gcGraceDays: number | null = null;
  gcSessionId = '';
  gcOutput: GcExecuteResponse | null = null;
  pendingConfirmation: PendingConfirmation | null = null;

  // Sessions filter
  sessionSearch = '';

  // Editable retention configs
  gcConfigDraft: GcConfigDto = {
    configPath: '',
    exists: false,
    chatMaxAgeDays: 30,
    chatMaxTotalMb: 0,
    chatMaxPerSource: 0,
    trashGraceDays: 7,
    sessionTmpMaxIdleDays: 7,
    processOutputMaxIdleDays: 7,
    auxMaxAgeDays: 30,
    memoryBackupsKeep: 5,
    libBackupsKeep: 2,
    autoArchiveAtStartup: true
  };

  logRetentionDraft: LogRetentionConfigDto = {
    configPath: '',
    exists: false,
    maxAgeDays: 30,
    maxTotalMb: 2048,
    maxFilesPerAgent: 100,
    archiveEnabled: true,
    coldRetentionDays: 90
  };

  constructor(
    private readonly storage: HarnessStorageService,
    private readonly snackBar: MatSnackBar,
    @Optional() private readonly dialog?: MatDialog
  ) {}

  browseProjectDirectory(): void {
    if (!this.dialog) return;
    const ref = this.dialog.open<WorkspaceFolderDialogComponent, WorkspaceFolderDialogData, WorkspaceFolderDialogResult>(
      WorkspaceFolderDialogComponent,
      {
        width: '640px',
        maxWidth: '94vw',
        data: {
          mode: 'pick-path',
          initialPath: this.workingDirectory.trim() || undefined,
          title: 'Select Project Directory',
          subtitle: 'Choose a project directory to inspect its storage and caches.',
          confirmLabel: 'Select Directory'
        }
      }
    );
    ref.afterClosed().subscribe(result => {
      if (result?.path) {
        this.workingDirectory = result.path;
        this.refreshAll();
      }
    });
  }

  ngOnInit(): void {
    this.refreshAll();
  }

  refreshAll(): void {
    this.loadOverview();
    this.loadBrowse(this.browseRoot, this.browsePath);
  }

  loadOverview(): void {
    this.loadingOverview = true;
    this.error = '';
    this.storage.getOverview(this.workingDirectory)
      .pipe(finalize(() => { this.loadingOverview = false; }))
      .subscribe({
        next: res => {
          this.overview = res;
          if (res.config) {
            this.gcConfigDraft = { ...res.config };
          }
          if (res.logRetention) {
            this.logRetentionDraft = { ...res.logRetention };
          }
          if (this.selectedTargets.size === 0 && res.targets?.length) {
            res.targets.filter(t => t.defaultSelected).forEach(t => this.selectedTargets.add(t.id));
          }
        },
        error: err => {
          this.error = this.extractError(err, 'Failed to load disk space overview');
        }
      });
  }

  loadBrowse(root: StorageBrowseRoot = this.browseRoot, path = ''): void {
    this.browseRoot = root;
    this.browsePath = path;
    this.loadingBrowse = true;
    this.storage.browse(root, path, this.workingDirectory)
      .pipe(finalize(() => { this.loadingBrowse = false; }))
      .subscribe({
        next: res => {
          this.browseResult = res;
        },
        error: err => {
          this.error = this.extractError(err, 'Failed to browse storage directory');
        }
      });
  }

  switchBrowseRoot(root: StorageBrowseRoot): void {
    if ((root === 'project-kompile' || root === 'project') && !this.workingDirectory.trim()) {
      this.snackBar.open('Enter a project working directory first to browse project storage', 'OK', { duration: 3500 });
      return;
    }
    this.browseFilter = '';
    this.loadBrowse(root, '');
  }

  openBrowseEntry(entry: BrowseEntryDto): void {
    if (entry.type === 'dir') {
      this.browseFilter = '';
      this.loadBrowse(this.browseRoot, entry.relativePath);
    }
  }

  navigateBrowseUp(): void {
    const rel = this.browseResult?.relativePath || '';
    if (!rel) return;
    const idx = rel.lastIndexOf('/');
    this.loadBrowse(this.browseRoot, idx > 0 ? rel.substring(0, idx) : '');
  }

  inspectCategory(cat: StorageCategoryDto): void {
    this.selectedTabIndex = 0;
    const topDir = cat.topEntries?.find(e => e.type === 'dir');
    if (topDir) {
      this.loadBrowse('kompile-home', topDir.relativePath);
    } else {
      this.loadBrowse('kompile-home', '');
    }
  }

  openCacheSubdir(relativePath: string): void {
    this.selectedTabIndex = 0;
    this.loadBrowse('kompile-home', relativePath);
  }

  browseManagedCache(cache: ManagedCacheEntryDto, subpath?: string): void {
    this.selectedTabIndex = 0;
    this.browseFilter = '';
    const rel = subpath
      ? (cache.browsePath ? `${cache.browsePath}/${subpath}` : subpath)
      : cache.browsePath;
    this.loadBrowse(cache.browseRoot, rel);
  }

  openCachesTmpTab(): void {
    this.selectedTabIndex = 2;
  }

  openSessionsTab(): void {
    this.selectedTabIndex = 3;
  }

  get isLowDisk(): boolean {
    const fs = this.overview?.filesystem;
    return Boolean(fs?.available && fs.usedPercent >= 90);
  }

  get externalBrowseCaches(): ManagedCacheEntryDto[] {
    return (this.overview?.managedCaches || []).filter(c => c.scope === 'external');
  }

  get filteredManagedCaches(): ManagedCacheEntryDto[] {
    const all = this.overview?.managedCaches || [];
    if (this.cacheScopeFilter === 'all') return all;
    return all.filter(c => c.scope === this.cacheScopeFilter);
  }

  requestClearCache(cache: ManagedCacheEntryDto, child?: CacheChildEntryDto): void {
    this.pendingCacheClear = {
      kind: 'cache',
      cacheId: cache.id,
      subpath: child ? child.subpath : null,
      label: child ? `${cache.label} / ${child.name}` : cache.label,
      sizeFormatted: child ? child.sizeFormatted : cache.sizeFormatted
    };
  }

  requestClearSystemTmp(): void {
    const tmp = this.overview?.tmpSummary;
    if (!tmp) return;
    this.pendingCacheClear = {
      kind: 'system-tmp',
      label: `Kompile system tmp leftovers (${tmp.systemTmpDir || '/tmp'})`,
      sizeFormatted: tmp.systemTmpFormatted
    };
  }

  cancelPendingCacheClear(): void {
    this.pendingCacheClear = null;
  }

  confirmPendingCacheClear(): void {
    const pending = this.pendingCacheClear;
    if (!pending) return;
    this.pendingCacheClear = null;
    this.error = '';
    if (pending.kind === 'system-tmp') {
      this.clearingCacheKey = 'system-tmp';
      this.storage.clearSystemTmp(true)
        .pipe(finalize(() => { this.clearingCacheKey = ''; }))
        .subscribe({
          next: res => {
            this.snackBar.open(
              `Cleared ${res.items} system tmp entr${res.items === 1 ? 'y' : 'ies'} (${res.reclaimedFormatted} freed)`,
              'OK',
              { duration: 4000 }
            );
            this.refreshAll();
          },
          error: err => {
            this.error = this.extractError(err, 'Failed to clear system tmp leftovers');
          }
        });
      return;
    }

    const cacheId = pending.cacheId || '';
    this.clearingCacheKey = pending.subpath ? `${cacheId}:${pending.subpath}` : cacheId;
    this.storage.clearCache(cacheId, pending.subpath || null, true, this.workingDirectory)
      .pipe(finalize(() => { this.clearingCacheKey = ''; }))
      .subscribe({
        next: res => {
          this.snackBar.open(
            `Cleared ${pending.label} (${res.reclaimedFormatted} freed)`,
            'OK',
            { duration: 4000 }
          );
          this.refreshAll();
        },
        error: err => {
          this.error = this.extractError(err, `Failed to clear ${pending.label}`);
        }
      });
  }

  get filteredBrowseEntries(): BrowseEntryDto[] {
    const entries = this.browseResult?.entries || [];
    const q = this.browseFilter.trim().toLowerCase();
    if (!q) return entries;
    return entries.filter(e =>
      e.name.toLowerCase().includes(q)
      || (e.gcTargetId && e.gcTargetId.toLowerCase().includes(q))
      || (e.sessionId && e.sessionId.toLowerCase().includes(q))
    );
  }

  get filteredTargets(): GcTargetResultDto[] {
    const targets = this.overview?.targets || [];
    if (this.targetCategoryFilter === 'all') return targets;
    if (this.targetCategoryFilter === 'cleanable') return targets.filter(t => !t.reportOnly);
    if (this.targetCategoryFilter === 'purge') return targets.filter(t => t.purgeTarget || !t.reversible);
    if (this.targetCategoryFilter === 'report-only') return targets.filter(t => t.reportOnly);
    return targets.filter(t => t.category === this.targetCategoryFilter);
  }

  get filteredHotSessions(): HotSessionEntryDto[] {
    const list = this.overview?.hotSessions || [];
    const q = this.sessionSearch.trim().toLowerCase();
    if (!q) return list;
    return list.filter(s =>
      s.sessionId.toLowerCase().includes(q)
      || (s.title && s.title.toLowerCase().includes(q))
    );
  }

  get filteredScratchSessions(): SessionScratchEntryDto[] {
    const list = this.overview?.sessionScratch || [];
    const q = this.sessionSearch.trim().toLowerCase();
    if (!q) return list;
    return list.filter(s => s.sessionId.toLowerCase().includes(q));
  }

  get filteredArchivedSessions(): ArchivedSessionEntryDto[] {
    const list = this.overview?.archivedSessions || [];
    const q = this.sessionSearch.trim().toLowerCase();
    if (!q) return list;
    return list.filter(s => s.sessionId.toLowerCase().includes(q));
  }

  isTargetSelected(id: string): boolean {
    return this.selectedTargets.has(id);
  }

  toggleTarget(target: GcTargetResultDto, checked: boolean): void {
    if (target.reportOnly) return;
    if (checked) {
      this.selectedTargets.add(target.id);
    } else {
      this.selectedTargets.delete(target.id);
    }
    this.pendingConfirmation = null;
  }

  selectDefaultTargets(): void {
    this.selectedTargets.clear();
    (this.overview?.targets || [])
      .filter(t => t.defaultSelected)
      .forEach(t => this.selectedTargets.add(t.id));
    this.pendingConfirmation = null;
  }

  clearSelectedTargets(): void {
    this.selectedTargets.clear();
    this.pendingConfirmation = null;
  }

  get cliCommandPreview(): string {
    const ids = Array.from(this.selectedTargets);
    const hasPurge = ids.some(id => id === 'trash' || id === 'journals');
    const action = hasPurge ? 'purge' : 'run';
    const parts = ['kompile', 'gc', action, ...ids];
    if (this.gcOlderThanDays != null && this.gcOlderThanDays >= 0) {
      parts.push('--older-than', String(this.gcOlderThanDays));
    }
    if (this.gcGraceDays != null && this.gcGraceDays >= 1) {
      parts.push('--grace', String(this.gcGraceDays));
    }
    if (this.gcSessionId.trim()) {
      parts.push('--session', this.gcSessionId.trim());
    }
    return parts.join(' ');
  }

  runQuickAction(action: GcActionKind, apply: boolean, explicitTargets?: string[]): void {
    const targets = explicitTargets ?? (action === 'run' ? Array.from(this.selectedTargets) : []);
    if (apply && action !== 'report') {
      const irreversible = this.findIrreversibleTargets(action, targets);
      if (irreversible.length > 0) {
        this.pendingConfirmation = {
          action,
          targets,
          irreversibleIds: irreversible,
          label: `kompile gc ${action}${targets.length ? ' ' + targets.join(' ') : ''} --yes`
        };
        return;
      }
    }
    this.executeGcNow({
      action,
      targets,
      apply,
      confirmIrreversible: false,
      olderThanDays: this.gcOlderThanDays,
      graceDays: this.gcGraceDays,
      sessionId: this.gcSessionId.trim() || null,
      workingDirectory: this.workingDirectory.trim() || null
    });
  }

  previewSingleTarget(targetId: string): void {
    this.selectedTabIndex = 1;
    this.selectedTargets.clear();
    this.selectedTargets.add(targetId);
    const action: GcActionKind = (targetId === 'trash' || targetId === 'journals') ? 'purge' : 'run';
    this.runQuickAction(action, false, [targetId]);
  }

  confirmPendingGc(): void {
    if (!this.pendingConfirmation) return;
    const pending = this.pendingConfirmation;
    this.pendingConfirmation = null;
    this.executeGcNow({
      action: pending.action,
      targets: pending.targets,
      apply: true,
      confirmIrreversible: true,
      olderThanDays: this.gcOlderThanDays,
      graceDays: this.gcGraceDays,
      sessionId: this.gcSessionId.trim() || null,
      workingDirectory: this.workingDirectory.trim() || null
    });
  }

  cancelPendingGc(): void {
    this.pendingConfirmation = null;
  }

  private findIrreversibleTargets(action: GcActionKind, targets: string[]): string[] {
    if (action === 'chats' || action === 'compress' || action === 'memory' || action === 'report') {
      return [];
    }
    if (action === 'drafts') {
      return ['drafts'];
    }
    const meta = new Map((this.overview?.targets || []).map(t => [t.id, t]));
    const effective = action === 'purge' && targets.length === 0
      ? ['trash', 'journals', 'search-index']
      : (targets.length === 0
        ? (this.overview?.targets || []).filter(t => t.defaultSelected).map(t => t.id)
        : targets);
    return effective.filter(id => {
      if (id === 'drafts' || id === 'trash' || id === 'journals') return true;
      const t = meta.get(id);
      return t ? !t.reversible : false;
    });
  }

  private executeGcNow(request: GcExecuteRequestDto): void {
    this.runningGc = true;
    this.error = '';
    this.storage.executeGc(request)
      .pipe(finalize(() => { this.runningGc = false; }))
      .subscribe({
        next: res => {
          this.gcOutput = res;
          const verb = res.applied ? 'Cleaned' : 'Previewed';
          const msg = `${verb}: ${res.totalReclaimedFormatted} ${res.applied ? 'reclaimed' : 'reclaimable'}`;
          this.snackBar.open(msg, 'OK', { duration: 4000 });
          if (res.applied) {
            this.refreshAll();
          }
        },
        error: err => {
          this.error = this.extractError(err, 'GC command failed');
        }
      });
  }

  togglePin(sessionId: string, currentlyPinned: boolean): void {
    this.busySessionId = sessionId;
    this.storage.pinSession(sessionId, !currentlyPinned)
      .pipe(finalize(() => { this.busySessionId = ''; }))
      .subscribe({
        next: res => {
          this.snackBar.open(
            res.pinned ? `Pinned ${sessionId} (protected from GC)` : `Unpinned ${sessionId}`,
            'OK',
            { duration: 3000 }
          );
          this.refreshAll();
        },
        error: err => {
          this.error = this.extractError(err, `Failed to update pin for ${sessionId}`);
        }
      });
  }

  restoreArchived(sessionId: string): void {
    this.busySessionId = sessionId;
    this.storage.restoreSession(sessionId)
      .pipe(finalize(() => { this.busySessionId = ''; }))
      .subscribe({
        next: () => {
          this.snackBar.open(`Restored archived conversation ${sessionId}`, 'OK', { duration: 3500 });
          this.refreshAll();
        },
        error: err => {
          this.error = this.extractError(err, `Failed to restore ${sessionId}`);
        }
      });
  }

  clearScratch(sessionId: string): void {
    this.busySessionId = sessionId;
    this.storage.cleanSessionTmp(sessionId)
      .pipe(finalize(() => { this.busySessionId = ''; }))
      .subscribe({
        next: res => {
          this.snackBar.open(
            `Cleared scratch for ${sessionId} (${res.reclaimedFormatted || '0 B'} freed)`,
            'OK',
            { duration: 3500 }
          );
          this.refreshAll();
        },
        error: err => {
          this.error = this.extractError(err, `Failed to clear scratch for ${sessionId}`);
        }
      });
  }

  saveGcConfig(resetDefaults = false): void {
    this.savingGcConfig = true;
    this.error = '';
    const payload = resetDefaults
      ? { resetDefaults: true }
      : {
          chatMaxAgeDays: Number(this.gcConfigDraft.chatMaxAgeDays),
          chatMaxTotalMb: Number(this.gcConfigDraft.chatMaxTotalMb),
          chatMaxPerSource: Number(this.gcConfigDraft.chatMaxPerSource),
          trashGraceDays: Number(this.gcConfigDraft.trashGraceDays),
          sessionTmpMaxIdleDays: Number(this.gcConfigDraft.sessionTmpMaxIdleDays),
          processOutputMaxIdleDays: Number(this.gcConfigDraft.processOutputMaxIdleDays),
          auxMaxAgeDays: Number(this.gcConfigDraft.auxMaxAgeDays),
          memoryBackupsKeep: Number(this.gcConfigDraft.memoryBackupsKeep),
          libBackupsKeep: Number(this.gcConfigDraft.libBackupsKeep),
          autoArchiveAtStartup: Boolean(this.gcConfigDraft.autoArchiveAtStartup)
        };
    this.storage.updateGcConfig(payload)
      .pipe(finalize(() => { this.savingGcConfig = false; }))
      .subscribe({
        next: res => {
          this.gcConfigDraft = { ...res.config };
          this.snackBar.open(resetDefaults ? 'Reset gc-config.json to defaults' : 'Saved gc-config.json', 'OK', { duration: 3000 });
          this.loadOverview();
        },
        error: err => {
          this.error = this.extractError(err, 'Failed to save gc-config.json');
        }
      });
  }

  saveLogRetention(resetDefaults = false): void {
    this.savingLogConfig = true;
    this.error = '';
    const payload = resetDefaults
      ? { resetDefaults: true }
      : {
          maxAgeDays: Number(this.logRetentionDraft.maxAgeDays),
          maxTotalMb: Number(this.logRetentionDraft.maxTotalMb),
          maxFilesPerAgent: Number(this.logRetentionDraft.maxFilesPerAgent),
          archiveEnabled: Boolean(this.logRetentionDraft.archiveEnabled),
          coldRetentionDays: Number(this.logRetentionDraft.coldRetentionDays)
        };
    this.storage.updateLogRetention(payload)
      .pipe(finalize(() => { this.savingLogConfig = false; }))
      .subscribe({
        next: res => {
          this.logRetentionDraft = { ...res.logRetention };
          this.snackBar.open(resetDefaults ? 'Reset log-retention.json to defaults' : 'Saved log-retention.json', 'OK', { duration: 3000 });
          this.loadOverview();
        },
        error: err => {
          this.error = this.extractError(err, 'Failed to save log-retention.json');
        }
      });
  }

  get totalScratchCount(): number {
    return this.overview?.sessionScratch?.length || 0;
  }

  get totalArchivedCount(): number {
    return this.overview?.archivedSessions?.length || 0;
  }

  get totalHotSessionCount(): number {
    return this.overview?.hotSessions?.length || 0;
  }

  private extractError(err: any, fallback: string): string {
    return err?.error?.error || err?.error?.message || err?.message || fallback;
  }
}

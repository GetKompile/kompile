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
import { Component, OnDestroy, OnInit, Optional } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { ActivatedRoute, Router, RouterLink } from '@angular/router';
import { MatButtonModule } from '@angular/material/button';
import { MatCheckboxModule } from '@angular/material/checkbox';
import { MatIconModule } from '@angular/material/icon';
import { MatProgressBarModule } from '@angular/material/progress-bar';
import { MatProgressSpinnerModule } from '@angular/material/progress-spinner';
import { MatTooltipModule } from '@angular/material/tooltip';
import { Subscription } from 'rxjs';

import { Fact, FactSheet, formatFileSize } from '@shared/models/api-models';
import { AppInteropService } from '@shared/services/app-interop.service';
import { ConfigService } from '@shared/services/config.service';
import { FactSheetService } from '@shared/services/fact-sheet.service';
import {
  ActiveKgraphState,
  KgraphActivationService,
  KgraphArchiveItem
} from '@shared/services/kgraph-activation.service';
import {
  ConnectorDescriptor,
  CrawlCapabilitiesResponse,
  CrawlLaunchResponse,
  CrawlResultResponse,
  CrawlRunRecord,
  CrawlTargetMode,
  FactSheetSourcesService,
  GraphLinkInfo,
  IntegrationsOverviewResponse,
  ManagedSource,
  PipelineOption,
  StepOption
} from '@shared/services/fact-sheet-sources.service';

type WorkspaceTab = 'sources' | 'crawl' | 'facts';
type AddSourceMode = 'upload' | 'text' | 'path' | 'url' | 'connector';

/**
 * Unified Fact Sheet & Managed .kgraph Workspace for Contextual Intelligence (:8083).
 *
 * Treats every Fact Sheet as a curated set of sources (uploaded PDFs/docs, inline plain-text
 * notes, local file/folder/code paths, and web URLs) linked bidirectionally with portable
 * .kgraph artifacts, and delegates crawling to the Kompile CLI MCP harness.
 */
@Component({
  selector: 'ci-fact-sheet-workspace',
  standalone: true,
  imports: [
    CommonModule,
    FormsModule,
    RouterLink,
    MatButtonModule,
    MatCheckboxModule,
    MatIconModule,
    MatProgressBarModule,
    MatProgressSpinnerModule,
    MatTooltipModule
  ],
  template: `
    <div class="fsw-shell">
      <!-- Left Sidebar: Unified Fact Sheets + Portable .kgraph Archives -->
      <aside class="fsw-sidebar">
        <div class="fsw-sidebar-head">
          <div>
            <h2 class="fsw-sidebar-title">Fact Sheets</h2>
            <p class="fsw-sidebar-sub">Editable source collections</p>
          </div>
          <button
            mat-stroked-button
            color="primary"
            class="fsw-mini-btn"
            (click)="toggleCreateSheet()"
            matTooltip="Create a new Fact Sheet">
            <mat-icon>add</mat-icon>
            New
          </button>
        </div>

        <!-- Inline Create Sheet Form -->
        <div class="fsw-create-box" *ngIf="showCreateSheet">
          <input
            type="text"
            class="fsw-input"
            [(ngModel)]="newSheetName"
            placeholder="Fact Sheet name (e.g. Q4 Research)"
            (keydown.enter)="createSheet()" />
          <input
            type="text"
            class="fsw-input"
            [(ngModel)]="newSheetDesc"
            placeholder="Short description (optional)"
            (keydown.enter)="createSheet()" />
          <div class="fsw-row-end">
            <button mat-button (click)="showCreateSheet = false">Cancel</button>
            <button
              mat-flat-button
              color="primary"
              [disabled]="!newSheetName.trim() || creatingSheet"
              (click)="createSheet()">
              {{ creatingSheet ? 'Creating…' : 'Create' }}
            </button>
          </div>
        </div>

        <!-- Sheet List -->
        <div class="fsw-sheet-list" *ngIf="!loadingSheets; else sheetsLoadingTpl">
          <div
            *ngFor="let sheet of sheets; trackBy: trackSheet"
            class="fsw-sheet-item"
            [class.active]="selectedSheet?.id === sheet.id"
            (click)="selectSheet(sheet)">
            <span class="fsw-color-dot" [style.background]="sheet.color || '#2563eb'"></span>
            <div class="fsw-sheet-meta">
              <div class="fsw-sheet-name-row">
                <span class="fsw-sheet-name">{{ sheet.name }}</span>
                <span class="fsw-active-pill" *ngIf="sheet.isActive">Active</span>
                <span class="fsw-kgraph-tag" *ngIf="isSheetBackedByExternalKgraph(sheet)" matTooltip="Mounted external .kgraph archive">
                  .kgraph
                </span>
              </div>
              <div class="fsw-sheet-counts">
                {{ sheet.factCount || 0 }} facts
                <span *ngIf="cleanSheetDescription(sheet)"> · {{ cleanSheetDescription(sheet) | slice:0:32 }}</span>
              </div>
            </div>
          </div>

          <div class="fsw-empty-side" *ngIf="sheets.length === 0">
            No Fact Sheets yet. Click <strong>New</strong> to create one.
          </div>
        </div>

        <ng-template #sheetsLoadingTpl>
          <div class="fsw-loading-inline">
            <mat-spinner diameter="20"></mat-spinner>
            <span>Loading Fact Sheets…</span>
          </div>
        </ng-template>

        <!-- Portable .kgraph Archives Section -->
        <div class="fsw-side-divider"></div>

        <div class="fsw-sidebar-head">
          <div>
            <h3 class="fsw-sidebar-section-title">Portable .kgraph</h3>
            <p class="fsw-sidebar-sub">{{ kgraphArchives.length }} discovered on disk</p>
          </div>
          <button
            mat-icon-button
            class="fsw-icon-sm"
            matTooltip="Rescan workspace for .kgraph archives"
            (click)="refreshKgraphArchives()">
            <mat-icon>refresh</mat-icon>
          </button>
        </div>

        <div class="fsw-archive-list" *ngIf="kgraphArchives.length > 0; else noArchivesTpl">
          <div
            *ngFor="let arch of kgraphArchives; trackBy: trackArchive"
            class="fsw-archive-item"
            [class.active]="activeKgraph?.active && activeKgraph?.path === arch.path"
            [matTooltip]="arch.path">
            <button type="button" class="fsw-archive-main" (click)="openArchiveSheet(arch)">
              <div class="fsw-archive-name-row">
                <mat-icon class="fsw-archive-icon">hub</mat-icon>
                <span class="fsw-archive-name">{{ arch.name }}</span>
                <span class="fsw-active-pill" *ngIf="activeKgraph?.active && activeKgraph?.path === arch.path">Active</span>
              </div>
              <div class="fsw-sheet-counts">
                {{ arch.entityCount }} entities · {{ arch.linkCount }} relations
              </div>
            </button>
            <div class="fsw-archive-actions">
              <button
                mat-icon-button
                class="fsw-icon-sm"
                matTooltip="Seed this .kgraph into the selected Fact Sheet"
                [disabled]="!selectedSheet || kgraphActionBusy"
                (click)="attachArchiveToCurrentSheet(arch.path)">
                <mat-icon>input</mat-icon>
              </button>
              <button
                mat-icon-button
                class="fsw-icon-sm"
                matTooltip="Fork into a new editable Fact Sheet"
                [disabled]="kgraphActionBusy"
                (click)="forkArchiveToEditableSheet(arch)">
                <mat-icon>call_split</mat-icon>
              </button>
              <button
                mat-icon-button
                class="fsw-icon-sm"
                matTooltip="Inspect in .kgraph view"
                (click)="inspectInKgraphView(arch.path)">
                <mat-icon>scatter_plot</mat-icon>
              </button>
            </div>
          </div>
        </div>

        <ng-template #noArchivesTpl>
          <div class="fsw-empty-side">
            No <code>.kgraph</code> archives found yet. Crawling a Fact Sheet creates one automatically.
          </div>
        </ng-template>
      </aside>

      <!-- Main Workspace -->
      <main class="fsw-main" *ngIf="selectedSheet as sheet; else noSheetTpl">
        <!-- Workspace Header -->
        <header class="fsw-header">
          <div class="fsw-header-left">
            <div class="fsw-title-row">
              <span class="fsw-color-dot lg" [style.background]="sheet.color || '#2563eb'"></span>
              <ng-container *ngIf="!renamingSheet; else renameTpl">
                <h1 class="fsw-title">{{ sheet.name }}</h1>
                <span class="fsw-active-pill" *ngIf="sheet.isActive">Active Workspace</span>
              </ng-container>
              <ng-template #renameTpl>
                <input
                  type="text"
                  class="fsw-input fsw-rename-input"
                  [(ngModel)]="renameValue"
                  (keydown.enter)="saveRename()"
                  (keydown.escape)="renamingSheet = false" />
                <button mat-flat-button color="primary" (click)="saveRename()">Save</button>
                <button mat-button (click)="renamingSheet = false">Cancel</button>
              </ng-template>
            </div>
            <p class="fsw-desc" *ngIf="cleanSheetDescription(sheet)">{{ cleanSheetDescription(sheet) }}</p>

            <div class="fsw-badges">
              <span class="fsw-badge">
                <mat-icon>folder_open</mat-icon>
                {{ sources.length }} {{ sources.length === 1 ? 'source' : 'sources' }}
              </span>
              <span class="fsw-badge">
                <mat-icon>description</mat-icon>
                {{ facts.length }} {{ facts.length === 1 ? 'fact' : 'facts' }}
              </span>
              <span
                class="fsw-badge"
                *ngIf="graphLink"
                [class.ok]="graphLink.backingKind === 'MANAGED'"
                [class.ext]="graphLink.backingKind === 'EXTERNAL_KGRAPH'"
                [matTooltip]="graphLink.activeKgraphPath || 'No .kgraph file linked yet'">
                <mat-icon>{{ graphLink.backingKind === 'EXTERNAL_KGRAPH' ? 'lock_outline' : 'hub' }}</mat-icon>
                <ng-container *ngIf="graphLink.backingKind === 'EXTERNAL_KGRAPH'">
                  External .kgraph (Read-Only · {{ graphLink.entityCount }} entities)
                </ng-container>
                <ng-container *ngIf="graphLink.backingKind === 'MANAGED'">
                  Managed Graph ({{ graphLink.entityCount }} entities{{ graphLink.relationCount ? ' · ' + graphLink.relationCount + ' relations' : '' }})
                </ng-container>
                <ng-container *ngIf="graphLink.backingKind === 'EMPTY'">
                  No graph built yet
                </ng-container>
              </span>
              <span
                class="fsw-badge"
                [class.ok]="capabilities?.discoverySource === 'live-mcp'"
                [class.warn]="capabilities && capabilities.discoverySource !== 'live-mcp'"
                [matTooltip]="capabilities?.warning || capabilities?.harnessBinary || 'MCP crawl harness status'">
                <mat-icon>{{ capabilities?.discoverySource === 'live-mcp' ? 'check_circle' : 'bolt' }}</mat-icon>
                {{ capabilities?.discoverySource === 'live-mcp' ? 'MCP Harness Ready' : 'Built-in Pipeline Catalog' }}
              </span>
            </div>
          </div>

          <div class="fsw-header-actions">
            <button
              mat-stroked-button
              *ngIf="!sheet.isActive"
              color="primary"
              (click)="activateSelectedSheet()">
              <mat-icon>check_circle_outline</mat-icon>
              Set Active
            </button>
            <button mat-icon-button matTooltip="Rename Fact Sheet" (click)="startRename()">
              <mat-icon>edit</mat-icon>
            </button>
            <button mat-icon-button matTooltip="Clone (Derive) Fact Sheet" (click)="deriveSelectedSheet()">
              <mat-icon>content_copy</mat-icon>
            </button>
            <button
              mat-icon-button
              color="warn"
              matTooltip="Delete Fact Sheet"
              [disabled]="sheets.length <= 1"
              (click)="deleteSelectedSheet()">
              <mat-icon>delete_outline</mat-icon>
            </button>

            <span class="fsw-divider"></span>

            <a mat-stroked-button routerLink="/explore">
              <mat-icon>hub</mat-icon>
              Explore Graph
            </a>
            <a mat-stroked-button routerLink="/ask">
              <mat-icon>question_answer</mat-icon>
              Ask &amp; QA
            </a>
          </div>
        </header>

        <!-- Linked .kgraph Artifact Bar -->
        <div class="fsw-kgraph-strip" [class.external]="graphLink?.backingKind === 'EXTERNAL_KGRAPH'">
          <div class="fsw-kgraph-strip-left">
            <mat-icon>{{ graphLink?.backingKind === 'EXTERNAL_KGRAPH' ? 'archive' : 'scatter_plot' }}</mat-icon>
            <div class="fsw-kgraph-strip-copy">
              <strong *ngIf="graphLink?.backingKind === 'EXTERNAL_KGRAPH'">
                Mounted from external .kgraph — original file is protected
              </strong>
              <strong *ngIf="graphLink?.backingKind === 'MANAGED'">
                Linked .kgraph artifact ready for Explore, Ask, Reasoning &amp; Export
              </strong>
              <strong *ngIf="!graphLink || graphLink.backingKind === 'EMPTY'">
                Add sources and crawl, or seed this Fact Sheet from an existing .kgraph
              </strong>
              <div class="fsw-kgraph-path" *ngIf="graphLink?.activeKgraphPath">
                <code>{{ graphLink?.activeKgraphPath }}</code>
              </div>
            </div>
          </div>

          <div class="fsw-row-gap">
            <button
              mat-flat-button
              color="primary"
              *ngIf="graphLink?.backingKind === 'EXTERNAL_KGRAPH'"
              [disabled]="kgraphActionBusy"
              (click)="forkCurrentSheetToEditable()">
              <mat-icon>call_split</mat-icon>
              Fork to Editable Fact Sheet
            </button>
            <button
              mat-stroked-button
              [disabled]="kgraphActionBusy"
              (click)="showAttachKgraph = !showAttachKgraph">
              <mat-icon>input</mat-icon>
              Seed from .kgraph
            </button>
            <button
              mat-stroked-button
              *ngIf="graphLink?.activeKgraphPath"
              (click)="inspectInKgraphView(graphLink!.activeKgraphPath!)">
              <mat-icon>scatter_plot</mat-icon>
              Inspect .kgraph
            </button>
            <a
              mat-stroked-button
              *ngIf="graphLink?.canExport"
              [href]="exportKgraphUrl(sheet.id)"
              download>
              <mat-icon>download</mat-icon>
              Export .kgraph
            </a>
          </div>
        </div>

        <!-- Inline Seed/Attach .kgraph Drawer -->
        <div class="fsw-card fsw-attach-card" *ngIf="showAttachKgraph">
          <div class="fsw-card-head">
            <div>
              <h3>Seed "{{ sheet.name }}" from an Existing .kgraph</h3>
              <p class="fsw-muted">
                Copies the archive into this Fact Sheet's managed workspace and imports its entities, relations, and facts without altering the original file.
              </p>
            </div>
            <button mat-icon-button (click)="showAttachKgraph = false"><mat-icon>close</mat-icon></button>
          </div>
          <div class="fsw-grid-2">
            <div class="fsw-field">
              <label>Pick Discovered Archive</label>
              <select class="fsw-select" [(ngModel)]="attachArchivePath">
                <option value="">-- Choose a .kgraph archive --</option>
                <option *ngFor="let a of kgraphArchives" [value]="a.path">
                  {{ a.name }} ({{ a.entityCount }} entities · {{ a.linkCount }} relations)
                </option>
              </select>
            </div>
            <div class="fsw-field">
              <label>Or Enter Archive Path</label>
              <input
                type="text"
                class="fsw-input"
                [(ngModel)]="attachArchivePath"
                placeholder="/path/to/graph.kgraph" />
            </div>
          </div>
          <div class="fsw-row-end">
            <button mat-button (click)="showAttachKgraph = false">Cancel</button>
            <button
              mat-flat-button
              color="primary"
              [disabled]="!attachArchivePath.trim() || kgraphActionBusy"
              (click)="attachArchiveToCurrentSheet(attachArchivePath)">
              <mat-icon>input</mat-icon>
              {{ kgraphActionBusy ? 'Importing…' : 'Seed Fact Sheet' }}
            </button>
          </div>
        </div>

        <!-- Status / Error Banner -->
        <div class="fsw-banner error" *ngIf="errorMessage">
          <mat-icon>error_outline</mat-icon>
          <span>{{ errorMessage }}</span>
          <button mat-icon-button (click)="errorMessage = null"><mat-icon>close</mat-icon></button>
        </div>
        <div class="fsw-banner success" *ngIf="statusMessage">
          <mat-icon>check_circle_outline</mat-icon>
          <span>{{ statusMessage }}</span>
          <button mat-icon-button (click)="statusMessage = null"><mat-icon>close</mat-icon></button>
        </div>

        <!-- Tabs -->
        <nav class="fsw-tabs">
          <button
            class="fsw-tab"
            [class.active]="activeTab === 'sources'"
            (click)="activeTab = 'sources'">
            <mat-icon>library_books</mat-icon>
            Sources
            <span class="fsw-tab-count">{{ sources.length }}</span>
          </button>
          <button
            class="fsw-tab"
            [class.active]="activeTab === 'crawl'"
            (click)="activeTab = 'crawl'">
            <mat-icon>play_circle</mat-icon>
            Crawl &amp; Pipelines
            <span class="fsw-tab-count" *ngIf="crawls.length > 0">{{ crawls.length }}</span>
          </button>
          <button
            class="fsw-tab"
            [class.active]="activeTab === 'facts'"
            (click)="activeTab = 'facts'">
            <mat-icon>fact_check</mat-icon>
            Facts
            <span class="fsw-tab-count">{{ facts.length }}</span>
          </button>
        </nav>

        <!-- ==================== TAB 1: SOURCES ==================== -->
        <section class="fsw-section" *ngIf="activeTab === 'sources'">
          <!-- Guided Add Source Card -->
          <div class="fsw-card">
            <div class="fsw-card-head">
              <div>
                <h3>Add Sources to {{ sheet.name }}</h3>
                <p class="fsw-muted">
                  Upload PDFs/documents, paste plain text or Markdown notes, point to a local file/folder/repo, or add a web URL.
                </p>
              </div>
              <div class="fsw-mode-pills">
                <button
                  class="fsw-mode-pill"
                  [class.active]="addMode === 'upload'"
                  (click)="addMode = 'upload'">
                  <mat-icon>upload_file</mat-icon>
                  Upload Files
                </button>
                <button
                  class="fsw-mode-pill"
                  [class.active]="addMode === 'text'"
                  (click)="addMode = 'text'">
                  <mat-icon>notes</mat-icon>
                  Plain Text / MD
                </button>
                <button
                  class="fsw-mode-pill"
                  [class.active]="addMode === 'path'"
                  (click)="addMode = 'path'">
                  <mat-icon>folder</mat-icon>
                  Local Path
                </button>
                <button
                  class="fsw-mode-pill"
                  [class.active]="addMode === 'url'"
                  (click)="addMode = 'url'">
                  <mat-icon>language</mat-icon>
                  Web URL
                </button>
                <button
                  class="fsw-mode-pill"
                  [class.active]="addMode === 'connector'"
                  (click)="openConnectorMode()">
                  <mat-icon>extension</mat-icon>
                  Connectors
                </button>
              </div>
            </div>

            <!-- Mode 1: Upload Files -->
            <div class="fsw-add-body" *ngIf="addMode === 'upload'">
              <div
                class="fsw-dropzone"
                [class.dragging]="isDragging"
                (dragover)="onDragOver($event)"
                (dragleave)="onDragLeave($event)"
                (drop)="onDrop($event)"
                (click)="fileInput.click()">
                <input
                  #fileInput
                  type="file"
                  multiple
                  hidden
                  accept=".pdf,.doc,.docx,.ppt,.pptx,.xls,.xlsx,.txt,.md,.markdown,.csv,.json,.html,.htm,.png,.jpg,.jpeg"
                  (change)="onFilesSelected($event)" />
                <mat-icon class="fsw-drop-icon">cloud_upload</mat-icon>
                <div class="fsw-drop-title">Drop PDFs, docs, notes, spreadsheets, or images here</div>
                <div class="fsw-drop-sub">or click to browse from your computer</div>
              </div>

              <div class="fsw-queued-files" *ngIf="queuedFiles.length > 0">
                <div class="fsw-queued-chip" *ngFor="let f of queuedFiles; let idx = index">
                  <mat-icon>insert_drive_file</mat-icon>
                  <span>{{ f.name }}</span>
                  <span class="fsw-muted">({{ formatSize(f.size) }})</span>
                  <button mat-icon-button (click)="removeQueuedFile(idx)"><mat-icon>close</mat-icon></button>
                </div>
              </div>

              <div class="fsw-form-footer">
                <div class="fsw-inline-field">
                  <label>Preferred Pipeline</label>
                  <select class="fsw-select" [(ngModel)]="addPipelineId">
                    <option value="">Use crawl default ({{ selectedPipelineId }})</option>
                    <option *ngFor="let p of pipelines" [value]="p.id">{{ p.name }}</option>
                  </select>
                </div>
                <button
                  mat-flat-button
                  color="primary"
                  [disabled]="queuedFiles.length === 0 || addingSource"
                  (click)="uploadQueuedFiles()">
                  <mat-icon>upload</mat-icon>
                  {{ addingSource ? 'Uploading…' : 'Upload ' + (queuedFiles.length || '') + (queuedFiles.length === 1 ? ' File' : ' Files') }}
                </button>
              </div>
            </div>

            <!-- Mode 2: Plain Text / Markdown -->
            <div class="fsw-add-body" *ngIf="addMode === 'text'">
              <div class="fsw-grid-2">
                <div class="fsw-field">
                  <label>Title</label>
                  <input
                    type="text"
                    class="fsw-input"
                    [(ngModel)]="textTitle"
                    placeholder="e.g. Incident Postmortem or Policy Summary" />
                </div>
                <div class="fsw-field">
                  <label>Format</label>
                  <select class="fsw-select" [(ngModel)]="textFormat">
                    <option value="md">Markdown (.md)</option>
                    <option value="txt">Plain Text (.txt)</option>
                  </select>
                </div>
              </div>
              <div class="fsw-field">
                <label>Content</label>
                <textarea
                  class="fsw-textarea"
                  rows="6"
                  [(ngModel)]="textContent"
                  placeholder="Paste plain text, meeting notes, specifications, or Markdown…"></textarea>
              </div>
              <div class="fsw-form-footer">
                <span class="fsw-muted">Saved cleanly inside this Fact Sheet's workspace and ready to crawl.</span>
                <button
                  mat-flat-button
                  color="primary"
                  [disabled]="!textContent.trim() || addingSource"
                  (click)="submitInlineText()">
                  <mat-icon>note_add</mat-icon>
                  {{ addingSource ? 'Saving…' : 'Add Text Source' }}
                </button>
              </div>
            </div>

            <!-- Mode 3: Local Path / Folder -->
            <div class="fsw-add-body" *ngIf="addMode === 'path'">
              <div class="fsw-grid-2">
                <div class="fsw-field">
                  <label>Local File or Folder Path</label>
                  <input
                    type="text"
                    class="fsw-input"
                    [(ngModel)]="localPath"
                    placeholder="/home/user/docs/specs or ~/notes/guide.pdf" />
                </div>
                <div class="fsw-field">
                  <label>Source Type</label>
                  <select class="fsw-select" [(ngModel)]="localSourceType">
                    <option value="">Auto-detect (File / Folder / Code Repo)</option>
                    <option value="FILE">Single File</option>
                    <option value="DIRECTORY">Document Folder</option>
                    <option value="CODE_PROJECT">Code Repository</option>
                  </select>
                </div>
              </div>
              <div class="fsw-field">
                <label>Display Label (optional)</label>
                <input
                  type="text"
                  class="fsw-input"
                  [(ngModel)]="localLabel"
                  placeholder="Optional friendly name" />
              </div>
              <div class="fsw-form-footer">
                <span class="fsw-muted">External local paths are read-only references and are never deleted when removed.</span>
                <button
                  mat-flat-button
                  color="primary"
                  [disabled]="!localPath.trim() || addingSource"
                  (click)="submitLocalPath()">
                  <mat-icon>create_new_folder</mat-icon>
                  {{ addingSource ? 'Adding…' : 'Add Path Source' }}
                </button>
              </div>
            </div>

            <!-- Mode 4: Web URL -->
            <div class="fsw-add-body" *ngIf="addMode === 'url'">
              <div class="fsw-grid-2">
                <div class="fsw-field">
                  <label>URL (http:// or https://)</label>
                  <input
                    type="url"
                    class="fsw-input"
                    [(ngModel)]="urlInput"
                    placeholder="https://docs.example.com/architecture" />
                </div>
                <div class="fsw-field">
                  <label>Mode</label>
                  <select class="fsw-select" [(ngModel)]="urlSourceType">
                    <option value="URL">Single Web Page</option>
                    <option value="WEB_CRAWL">Multi-Page Web Crawl</option>
                  </select>
                </div>
              </div>
              <div class="fsw-grid-3" *ngIf="urlSourceType === 'WEB_CRAWL'">
                <div class="fsw-field">
                  <label>Max Link Depth</label>
                  <input type="number" min="0" max="5" class="fsw-input" [(ngModel)]="urlMaxDepth" />
                </div>
                <div class="fsw-field">
                  <label>Max Pages</label>
                  <input type="number" min="1" max="500" class="fsw-input" [(ngModel)]="urlMaxDocuments" />
                </div>
                <div class="fsw-field">
                  <label>Display Label (optional)</label>
                  <input type="text" class="fsw-input" [(ngModel)]="urlLabel" placeholder="Optional label" />
                </div>
              </div>
              <div class="fsw-field" *ngIf="urlSourceType === 'URL'">
                <label>Display Label (optional)</label>
                <input type="text" class="fsw-input" [(ngModel)]="urlLabel" placeholder="Optional friendly name" />
              </div>
              <div class="fsw-form-footer">
                <span class="fsw-muted">Crawled via the Kompile MCP harness when you run a crawl.</span>
                <button
                  mat-flat-button
                  color="primary"
                  [disabled]="!urlInput.trim() || addingSource"
                  (click)="submitUrl()">
                  <mat-icon>add_link</mat-icon>
                  {{ addingSource ? 'Adding…' : 'Add Web Source' }}
                </button>
              </div>
            </div>

            <!-- Mode 5: External Connectors (Reddit, Notion, Obsidian, Confluence, Jira, Slack, Discord, Google, OneDrive, Email, ERP) -->
            <div class="fsw-add-body" *ngIf="addMode === 'connector'">
              <div class="fsw-conn-bar">
                <div class="fsw-conn-bar-copy">
                  <strong>Harness Connectors</strong>
                  <span class="fsw-muted">
                    Account sign-in and tokens live in the Web Harness — Contextual Intelligence stays focused on your graphs &amp; data.
                  </span>
                </div>
                <div class="fsw-row-gap">
                  <a
                    mat-stroked-button
                    color="primary"
                    *ngIf="integrations?.webHarnessConnectionsUrl; else startHarnessConnBtnTpl"
                    [href]="integrations!.webHarnessConnectionsUrl!"
                    target="_blank"
                    rel="noopener">
                    <mat-icon>open_in_new</mat-icon>
                    Connect Accounts in Web Harness
                  </a>
                  <ng-template #startHarnessConnBtnTpl>
                    <button
                      mat-flat-button
                      color="primary"
                      *ngIf="chatHarnessInstalled"
                      [disabled]="launchingWebHarness"
                      (click)="launchWebHarnessForConnections()">
                      <mat-icon>{{ launchingWebHarness ? 'hourglass_top' : 'play_arrow' }}</mat-icon>
                      {{ launchingWebHarness ? 'Starting Web Harness…' : 'Start Web Harness & Connect' }}
                    </button>
                  </ng-template>
                  <button
                    mat-stroked-button
                    (click)="loadIntegrations()"
                    [disabled]="loadingIntegrations">
                    <mat-icon>refresh</mat-icon>
                    {{ loadingIntegrations ? 'Checking…' : 'Refresh Status' }}
                  </button>
                </div>
              </div>

              <div class="fsw-conn-grid">
                <button
                  type="button"
                  class="fsw-conn-card"
                  *ngFor="let c of primaryConnectors"
                  [class.selected]="selectedConnector?.sourceType === c.sourceType"
                  (click)="selectConnector(c)">
                  <div class="fsw-conn-top">
                    <span class="fsw-conn-name">{{ c.name }}</span>
                    <span
                      class="fsw-conn-pill"
                      [class.ok]="c.connected || c.publicAccess"
                      [class.need]="!c.connected && !c.publicAccess">
                      {{ c.connected ? 'Connected' : (c.publicAccess ? 'Public / Local' : 'Sign In') }}
                    </span>
                  </div>
                  <p class="fsw-preset-desc">{{ c.description }}</p>
                </button>
              </div>

              <!-- Selected Connector Form -->
              <div class="fsw-conn-form" *ngIf="selectedConnector as conn">
                <div class="fsw-conn-form-head">
                  <div>
                    <strong>{{ conn.name }}</strong>
                    <span class="fsw-muted" *ngIf="conn.activeAccount"> · Account: {{ conn.activeAccount }}</span>
                  </div>
                  <a
                    mat-stroked-button
                    color="primary"
                    *ngIf="!conn.connected && conn.requiresAuth && integrations?.webHarnessConnectionsUrl"
                    [href]="integrations!.webHarnessConnectionsUrl!"
                    target="_blank"
                    rel="noopener">
                    <mat-icon>open_in_new</mat-icon>
                    Connect {{ conn.name }} in Web Harness
                  </a>
                  <button
                    mat-flat-button
                    color="primary"
                    *ngIf="!conn.connected && conn.requiresAuth && !integrations?.webHarnessConnectionsUrl && chatHarnessInstalled"
                    [disabled]="launchingWebHarness"
                    (click)="launchWebHarnessForConnections()">
                    <mat-icon>{{ launchingWebHarness ? 'hourglass_top' : 'play_arrow' }}</mat-icon>
                    {{ launchingWebHarness ? 'Starting Web Harness…' : 'Start Web Harness & Connect' }}
                  </button>
                </div>

                <div class="fsw-conn-auth-note" *ngIf="!conn.connected && conn.requiresAuth">
                  <mat-icon>info_outline</mat-icon>
                  <span>
                    {{ conn.name }} needs credentials in the harness before crawling.
                    <ng-container *ngIf="integrations?.webHarnessConnectionsUrl; else cliAuthFallbackTpl">
                      Click <strong>Connect {{ conn.name }} in Web Harness</strong> to sign in, then click <strong>Refresh Status</strong>.
                    </ng-container>
                    <ng-template #cliAuthFallbackTpl>
                      Run <code>{{ conn.cliCommand }}</code> in your terminal or start the Web Harness chat app, then click <strong>Refresh Status</strong>.
                    </ng-template>
                  </span>
                </div>

                <!-- Obsidian vault dropdown when configured -->
                <div class="fsw-field" *ngIf="conn.sourceType === 'OBSIDIAN' && (integrations?.obsidianVaults?.length || 0) > 0">
                  <label>Configured Obsidian Vault</label>
                  <select class="fsw-select" [(ngModel)]="connectorLocator">
                    <option value="">-- Enter custom path below --</option>
                    <option *ngFor="let v of integrations!.obsidianVaults" [value]="v.vaultPath || v.name">
                      {{ v.name }} ({{ v.vaultPath }})
                    </option>
                  </select>
                </div>

                <!-- ERP dialect + connection picker -->
                <div class="fsw-grid-2" *ngIf="conn.category === 'erp'">
                  <div class="fsw-field">
                    <label>ERP / CRM Dialect</label>
                    <select class="fsw-select" [(ngModel)]="connectorErpDialect">
                      <option value="ODOO">Odoo</option>
                      <option value="SALESFORCE">Salesforce</option>
                      <option value="SAP_NETWEAVER">SAP NetWeaver</option>
                      <option value="DYNAMICS365">Dynamics 365</option>
                      <option value="NETSUITE">NetSuite</option>
                      <option value="ODATA">Generic OData</option>
                      <option value="ORACLE_FUSION">Oracle Fusion</option>
                      <option value="ORACLE_EBS">Oracle EBS</option>
                      <option value="JD_EDWARDS">JD Edwards</option>
                      <option value="INFOR_MONGOOSE">Infor Mongoose</option>
                      <option value="ACUMATICA">Acumatica</option>
                    </select>
                  </div>
                  <div class="fsw-field">
                    <label>Entity Set (required for ERP/OData)</label>
                    <input
                      type="text"
                      class="fsw-input"
                      [(ngModel)]="connectorEntitySet"
                      placeholder="e.g. Contacts, Accounts, Products" />
                  </div>
                </div>

                <div class="fsw-grid-2">
                  <div class="fsw-field">
                    <label>{{ conn.locatorLabel }}</label>
                    <input
                      type="text"
                      class="fsw-input"
                      [(ngModel)]="connectorLocator"
                      [placeholder]="conn.locatorPlaceholder" />
                    <span class="fsw-field-help">{{ conn.locatorHelp }}</span>
                  </div>
                  <div class="fsw-field">
                    <label>Display Label (optional)</label>
                    <input
                      type="text"
                      class="fsw-input"
                      [(ngModel)]="connectorLabel"
                      [placeholder]="conn.name + ' source'" />
                  </div>
                </div>

                <!-- Connector-Specific Guided Options -->
                <div class="fsw-grid-3" *ngIf="conn.sourceType === 'REDDIT'">
                  <div class="fsw-field">
                    <label>Sort</label>
                    <select class="fsw-select" [(ngModel)]="redditSortType">
                      <option value="hot">Hot</option>
                      <option value="top">Top</option>
                      <option value="new">New</option>
                      <option value="rising">Rising</option>
                    </select>
                  </div>
                  <div class="fsw-field">
                    <label>Time Period</label>
                    <select class="fsw-select" [(ngModel)]="redditTimePeriod">
                      <option value="day">Past Day</option>
                      <option value="week">Past Week</option>
                      <option value="month">Past Month</option>
                      <option value="year">Past Year</option>
                      <option value="all">All Time</option>
                    </select>
                  </div>
                  <div class="fsw-field">
                    <label>Max Posts</label>
                    <input type="number" min="1" max="200" class="fsw-input" [(ngModel)]="connectorMaxDocs" />
                  </div>
                </div>
                <div *ngIf="conn.sourceType === 'REDDIT'">
                  <mat-checkbox [(ngModel)]="redditIncludeComments">Include comment threads</mat-checkbox>
                </div>

                <div class="fsw-grid-2" *ngIf="conn.sourceType === 'NOTION'">
                  <div class="fsw-field">
                    <label>Max Pages</label>
                    <input type="number" min="1" max="500" class="fsw-input" [(ngModel)]="connectorMaxDocs" />
                  </div>
                  <div class="fsw-field" style="justify-content: flex-end;">
                    <mat-checkbox [(ngModel)]="notionIncludeSubpages">Include nested subpages</mat-checkbox>
                  </div>
                </div>

                <div class="fsw-grid-2" *ngIf="conn.sourceType === 'CONFLUENCE'">
                  <div class="fsw-field">
                    <label>Space Key (optional)</label>
                    <input type="text" class="fsw-input" [(ngModel)]="confluenceSpaceKey" placeholder="e.g. ENG, DOCS" />
                  </div>
                  <div class="fsw-field">
                    <label>Max Pages</label>
                    <input type="number" min="1" max="500" class="fsw-input" [(ngModel)]="connectorMaxDocs" />
                  </div>
                </div>

                <div class="fsw-grid-2" *ngIf="conn.sourceType === 'JIRA'">
                  <div class="fsw-field">
                    <label>JQL Filter (optional)</label>
                    <input type="text" class="fsw-input" [(ngModel)]="jiraJql" placeholder="project = CORE ORDER BY updated DESC" />
                  </div>
                  <div class="fsw-field">
                    <label>Max Issues</label>
                    <input type="number" min="1" max="500" class="fsw-input" [(ngModel)]="connectorMaxDocs" />
                  </div>
                </div>

                <div class="fsw-grid-2" *ngIf="conn.sourceType === 'SLACK' || conn.sourceType === 'DISCORD' || conn.sourceType === 'EMAIL'">
                  <div class="fsw-field">
                    <label>Named Channel Connection (optional)</label>
                    <input
                      type="text"
                      class="fsw-input"
                      [(ngModel)]="connectorChannelConnection"
                      placeholder="Leave blank to use default harness account" />
                  </div>
                  <div class="fsw-field">
                    <label>Max Messages</label>
                    <input type="number" min="1" max="1000" class="fsw-input" [(ngModel)]="connectorMaxDocs" />
                  </div>
                </div>

                <div class="fsw-field" *ngIf="conn.sourceType === 'GDRIVE' || conn.sourceType === 'GDOCS' || conn.sourceType === 'GMAIL' || conn.sourceType === 'ONEDRIVE'">
                  <label>Max Items</label>
                  <input type="number" min="1" max="500" class="fsw-input" style="max-width: 180px;" [(ngModel)]="connectorMaxDocs" />
                </div>

                <div class="fsw-form-footer">
                  <span class="fsw-muted">
                    Non-secret config only — credentials are resolved locally by the harness at crawl time.
                  </span>
                  <div class="fsw-row-gap">
                    <button
                      mat-stroked-button
                      [disabled]="testingConnector || addingSource"
                      (click)="testSelectedConnector()">
                      <mat-icon>preview</mat-icon>
                      {{ testingConnector ? 'Testing…' : 'Test / Dry-Run' }}
                    </button>
                    <button
                      mat-flat-button
                      color="primary"
                      [disabled]="addingSource || testingConnector"
                      (click)="submitConnectorSource()">
                      <mat-icon>add</mat-icon>
                      {{ addingSource ? 'Adding…' : 'Add ' + conn.name + ' Source' }}
                    </button>
                  </div>
                </div>

                <pre class="fsw-json-pre" *ngIf="connectorTestOutput">{{ connectorTestOutput }}</pre>
              </div>
            </div>
          </div>

          <!-- Managed Sources Table -->
          <div class="fsw-card">
            <div class="fsw-card-head">
              <div class="fsw-row-gap">
                <mat-checkbox
                  [checked]="allSourcesSelected"
                  [indeterminate]="someSourcesSelected && !allSourcesSelected"
                  (change)="toggleSelectAllSources($event.checked)">
                </mat-checkbox>
                <div>
                  <h3>Managed Sources ({{ sources.length }})</h3>
                  <p class="fsw-muted" *ngIf="selectedSourceIds.size > 0">
                    {{ selectedSourceIds.size }} selected for crawl
                  </p>
                </div>
              </div>

              <div class="fsw-row-gap">
                <button
                  mat-stroked-button
                  [disabled]="sources.length === 0 || launchingCrawl"
                  (click)="runCrawl(true)">
                  <mat-icon>preview</mat-icon>
                  Dry-Run Preview
                </button>
                <button
                  mat-flat-button
                  color="primary"
                  [disabled]="sources.length === 0 || launchingCrawl"
                  (click)="runCrawl(false)">
                  <mat-icon>play_arrow</mat-icon>
                  {{ selectedSourceIds.size > 0 ? 'Crawl Selected (' + selectedSourceIds.size + ')' : 'Crawl All Sources' }}
                </button>
              </div>
            </div>

            <div class="fsw-loading-inline" *ngIf="loadingSources">
              <mat-spinner diameter="20"></mat-spinner>
              <span>Loading sources…</span>
            </div>

            <div class="fsw-empty-box" *ngIf="!loadingSources && sources.length === 0">
              <mat-icon>inbox</mat-icon>
              <div>
                <strong>No sources in "{{ sheet.name }}" yet.</strong>
                <p>Upload a PDF, paste plain text, link a folder, or add a URL above to get started.</p>
              </div>
            </div>

            <div class="fsw-source-list" *ngIf="!loadingSources && sources.length > 0">
              <div class="fsw-source-row" *ngFor="let src of sources; trackBy: trackSource">
                <mat-checkbox
                  [checked]="selectedSourceIds.has(src.id)"
                  (change)="toggleSourceSelection(src.id, $event.checked)">
                </mat-checkbox>

                <div class="fsw-source-icon" [attr.data-kind]="src.kind">
                  <mat-icon>{{ iconForSource(src) }}</mat-icon>
                </div>

                <div class="fsw-source-info">
                  <div class="fsw-source-title-row">
                    <span class="fsw-source-label">{{ src.label }}</span>
                    <span class="fsw-type-chip">{{ labelForSourceType(src) }}</span>
                    <span class="fsw-pipeline-chip" *ngIf="src.preferredPipelineId">
                      {{ src.preferredPipelineId }}
                    </span>
                  </div>
                  <div class="fsw-source-sub" [matTooltip]="src.location">
                    <span>{{ src.location }}</span>
                    <span *ngIf="src.sizeBytes > 0"> · {{ formatSize(src.sizeBytes) }}</span>
                    <span *ngIf="src.lastError" class="fsw-err-inline"> · {{ src.lastError }}</span>
                  </div>
                </div>

                <span class="fsw-status-pill" [attr.data-status]="src.status">
                  {{ labelForStatus(src.status) }}
                </span>

                <div class="fsw-row-actions">
                  <button
                    mat-icon-button
                    matTooltip="Dry-run preview this source"
                    [disabled]="launchingCrawl"
                    (click)="runCrawl(true, [src.id])">
                    <mat-icon>visibility</mat-icon>
                  </button>
                  <button
                    mat-icon-button
                    color="primary"
                    matTooltip="Crawl this source now"
                    [disabled]="launchingCrawl"
                    (click)="runCrawl(false, [src.id])">
                    <mat-icon>play_arrow</mat-icon>
                  </button>
                  <button
                    mat-icon-button
                    color="warn"
                    matTooltip="Remove source"
                    (click)="deleteSource(src)">
                    <mat-icon>delete_outline</mat-icon>
                  </button>
                </div>
              </div>
            </div>
          </div>
        </section>

        <!-- ==================== TAB 2: CRAWL & PIPELINES ==================== -->
        <section class="fsw-section" *ngIf="activeTab === 'crawl'">
          <!-- Pipeline & Stage Configuration -->
          <div class="fsw-card">
            <div class="fsw-card-head">
              <div>
                <h3>Crawl Pipeline Configuration</h3>
                <p class="fsw-muted">
                  Powered by the same MCP harness tools agents use (<code>crawl_discover</code>, <code>crawl_documents</code>, <code>crawl_control</code>, <code>crawl_result</code>).
                </p>
              </div>
              <button mat-stroked-button (click)="loadCapabilities()" [disabled]="loadingCapabilities">
                <mat-icon>refresh</mat-icon>
                {{ loadingCapabilities ? 'Discovering…' : 'Refresh Capabilities' }}
              </button>
            </div>

            <!-- Target Graph Behavior Strip -->
            <div class="fsw-block-label">1. Target Graph Behavior</div>
            <div class="fsw-target-grid">
              <button
                type="button"
                class="fsw-preset-card"
                [class.selected]="crawlTargetMode === 'MERGE'"
                [disabled]="graphLink?.backingKind === 'EXTERNAL_KGRAPH'"
                (click)="selectTargetMode('MERGE')">
                <div class="fsw-preset-top">
                  <span class="fsw-preset-name">Merge into This Fact Sheet</span>
                  <span class="fsw-preset-cat" *ngIf="graphLink?.backingKind !== 'EXTERNAL_KGRAPH'">DEFAULT</span>
                </div>
                <p class="fsw-preset-desc">
                  Adds newly crawled facts into "{{ sheet.name }}" and updates its managed <code>.kgraph</code>.
                </p>
              </button>

              <button
                type="button"
                class="fsw-preset-card"
                [class.selected]="crawlTargetMode === 'REBUILD'"
                [disabled]="graphLink?.backingKind === 'EXTERNAL_KGRAPH'"
                (click)="selectTargetMode('REBUILD')">
                <div class="fsw-preset-top">
                  <span class="fsw-preset-name">Rebuild from Sources</span>
                  <span class="fsw-preset-cat">CLEAN</span>
                </div>
                <p class="fsw-preset-desc">
                  Clears prior local crawl data in "{{ sheet.name }}" and rebuilds its graph cleanly from your sources.
                </p>
              </button>

              <button
                type="button"
                class="fsw-preset-card"
                [class.selected]="crawlTargetMode === 'FORK_NEW_SHEET'"
                (click)="selectTargetMode('FORK_NEW_SHEET')">
                <div class="fsw-preset-top">
                  <span class="fsw-preset-name">Crawl into Fresh Fact Sheet &amp; Graph</span>
                  <span class="fsw-preset-cat" *ngIf="graphLink?.backingKind === 'EXTERNAL_KGRAPH'">RECOMMENDED</span>
                </div>
                <p class="fsw-preset-desc">
                  Creates a new managed Fact Sheet &amp; <code>.kgraph</code> for a new topic or safe branch without touching the current archive.
                </p>
              </button>
            </div>

            <div class="fsw-fork-options" *ngIf="crawlTargetMode === 'FORK_NEW_SHEET'">
              <div class="fsw-field">
                <label>New Fact Sheet Name</label>
                <input
                  type="text"
                  class="fsw-input"
                  [(ngModel)]="forkTargetName"
                  [placeholder]="sheet.name + (seedFromCurrentGraph ? ' (Editable)' : ' — Fresh Graph')" />
              </div>
              <div class="fsw-fork-check">
                <mat-checkbox [(ngModel)]="seedFromCurrentGraph">
                  Seed new graph from "{{ sheet.name }}"'s existing graph (uncheck for a completely fresh topic graph)
                </mat-checkbox>
              </div>
            </div>

            <!-- Pipeline Preset Cards -->
            <div class="fsw-block-label">2. Choose Pipeline Preset</div>
            <div class="fsw-preset-grid">
              <button
                type="button"
                class="fsw-preset-card"
                *ngFor="let p of pipelines"
                [class.selected]="selectedPipelineId === p.id"
                (click)="selectedPipelineId = p.id">
                <div class="fsw-preset-top">
                  <span class="fsw-preset-name">{{ p.name }}</span>
                  <span class="fsw-preset-cat">{{ p.category }}</span>
                </div>
                <p class="fsw-preset-desc">{{ p.description }}</p>
              </button>
            </div>

            <!-- Selectable Stages -->
            <div class="fsw-block-label">3. Pipeline Stages</div>
            <div class="fsw-steps-grid">
              <label
                class="fsw-step-chip"
                *ngFor="let st of steps"
                [class.enabled]="selectedSteps.has(st.id)"
                [matTooltip]="st.description">
                <input
                  type="checkbox"
                  [checked]="selectedSteps.has(st.id)"
                  (change)="toggleStep(st.id, $any($event.target).checked)" />
                <span>{{ st.label }}</span>
              </label>
            </div>

            <!-- Ontology & Optional Advanced Model Overrides -->
            <div class="fsw-options-bar">
              <mat-checkbox [(ngModel)]="deriveOntology">
                Derive Ontology Automatically
              </mat-checkbox>

              <button mat-button (click)="showAdvancedModel = !showAdvancedModel">
                <mat-icon>{{ showAdvancedModel ? 'expand_less' : 'tune' }}</mat-icon>
                {{ showAdvancedModel ? 'Hide Model Override' : 'Model Override (Optional)' }}
              </button>
            </div>

            <div class="fsw-grid-2 fsw-advanced-row" *ngIf="showAdvancedModel">
              <div class="fsw-field">
                <label>Extraction Provider (optional)</label>
                <input
                  type="text"
                  class="fsw-input"
                  [(ngModel)]="extractionProvider"
                  placeholder="e.g. chat, openai, anthropic, gemini" />
              </div>
              <div class="fsw-field">
                <label>Extraction Model Name (optional)</label>
                <input
                  type="text"
                  class="fsw-input"
                  [(ngModel)]="extractionModel"
                  placeholder="Leave blank to use configured default" />
              </div>
            </div>

            <!-- Launch Actions -->
            <div class="fsw-form-footer">
              <span class="fsw-muted">
                Target:
                <strong>
                  {{ selectedSourceIds.size > 0 ? selectedSourceIds.size + ' selected sources' : 'All ' + sources.length + ' sources' }}
                </strong>
                ->
                <strong>
                  {{ crawlTargetMode === 'FORK_NEW_SHEET'
                    ? (forkTargetName.trim() || (sheet.name + (seedFromCurrentGraph ? ' (Editable)' : ' — Fresh Graph')))
                    : sheet.name }}
                </strong>
                ({{ labelForTargetMode(crawlTargetMode) }})
              </span>
              <div class="fsw-row-gap">
                <button
                  mat-stroked-button
                  [disabled]="sources.length === 0 || launchingCrawl"
                  (click)="runCrawl(true)">
                  <mat-icon>preview</mat-icon>
                  {{ launchingCrawl ? 'Working…' : 'Dry-Run Preview' }}
                </button>
                <button
                  mat-flat-button
                  color="primary"
                  [disabled]="sources.length === 0 || launchingCrawl"
                  (click)="runCrawl(false)">
                  <mat-icon>rocket_launch</mat-icon>
                  {{ launchingCrawl ? 'Launching…' : 'Run Crawl' }}
                </button>
              </div>
            </div>
          </div>

          <!-- Dry-Run Preview Output -->
          <div class="fsw-card" *ngIf="lastPreview">
            <div class="fsw-card-head">
              <div>
                <h3>Dry-Run Preview (Zero Persistence)</h3>
                <p class="fsw-muted">Exact resolved pipeline and extraction plan returned by MCP <code>crawl_documents</code>.</p>
              </div>
              <button mat-icon-button (click)="lastPreview = null"><mat-icon>close</mat-icon></button>
            </div>
            <pre class="fsw-json-pre">{{ formatJson(lastPreview.preview || lastPreview.rawText) }}</pre>
          </div>

          <!-- Crawl Runs History & Live Progress -->
          <div class="fsw-card">
            <div class="fsw-card-head">
              <div>
                <h3>Crawl Runs ({{ crawls.length }})</h3>
                <p class="fsw-muted">
                  Completed crawls automatically import their produced <code>.kgraph</code> into this Fact Sheet.
                </p>
              </div>
              <button mat-stroked-button (click)="refreshAllCrawls()">
                <mat-icon>refresh</mat-icon>
                Refresh
              </button>
            </div>

            <div class="fsw-empty-box" *ngIf="crawls.length === 0">
              <mat-icon>history</mat-icon>
              <div>
                <strong>No crawl runs yet.</strong>
                <p>Click <strong>Dry-Run Preview</strong> to validate your pipeline or <strong>Run Crawl</strong> to ingest your sources.</p>
              </div>
            </div>

            <div class="fsw-run-list" *ngIf="crawls.length > 0">
              <div class="fsw-run-card" *ngFor="let run of crawls; trackBy: trackRun">
                <div class="fsw-run-top">
                  <div class="fsw-row-gap">
                    <span class="fsw-status-pill" [attr.data-status]="runStatusBucket(run)">
                      {{ run.state }}
                    </span>
                    <code class="fsw-job-id">{{ run.jobId }}</code>
                    <span class="fsw-pipeline-chip" *ngIf="run.pipelineId">{{ run.pipelineId }}</span>
                    <span class="fsw-muted">{{ run.sourceLabels.join(', ') || (run.sourceIds.length + ' sources') }}</span>
                  </div>

                  <div class="fsw-row-gap">
                    <button
                      mat-stroked-button
                      color="warn"
                      *ngIf="!run.terminal"
                      (click)="cancelRun(run)">
                      <mat-icon>stop</mat-icon>
                      Cancel
                    </button>
                    <button
                      mat-stroked-button
                      *ngIf="run.terminal"
                      (click)="inspectRunResult(run)">
                      <mat-icon>article</mat-icon>
                      {{ expandedResults[run.jobId] ? 'Hide Result' : 'Inspect Result' }}
                    </button>
                  </div>
                </div>

                <div class="fsw-run-progress" *ngIf="!run.terminal">
                  <mat-progress-bar
                    [mode]="run.progress != null ? 'determinate' : 'indeterminate'"
                    [value]="(run.progress || 0) * 100">
                  </mat-progress-bar>
                  <span class="fsw-muted">
                    {{ run.currentStep || 'Running via MCP harness…' }}
                    <span *ngIf="run.progress != null"> ({{ (run.progress * 100) | number:'1.0-0' }}%)</span>
                  </span>
                </div>

                <div class="fsw-sync-banner" *ngIf="run.kgraphSynced">
                  <mat-icon>hub</mat-icon>
                  <span>
                    Synced into Fact Sheet:
                    <strong>{{ run.syncedNodes || 0 }}</strong> entities,
                    <strong>{{ run.syncedEdges || 0 }}</strong> relations,
                    <strong>{{ run.syncedAtoms || 0 }}</strong> facts
                  </span>
                  <div class="fsw-sync-links">
                    <button
                      mat-button
                      color="primary"
                      *ngIf="run.syncedKgraphPath"
                      (click)="inspectInKgraphView(run.syncedKgraphPath!)">
                      Inspect .kgraph
                    </button>
                    <a mat-button color="primary" routerLink="/explore">Explore Graph</a>
                    <a mat-button color="primary" routerLink="/reasoning">Reasoning</a>
                    <a mat-button color="primary" routerLink="/ask">Ask &amp; QA</a>
                  </div>
                </div>

                <div class="fsw-err-inline" *ngIf="run.error">{{ run.error }}</div>

                <pre class="fsw-json-pre" *ngIf="expandedResults[run.jobId] as res">{{ formatJson(res.result || res.rawText || res.error) }}</pre>
              </div>
            </div>
          </div>
        </section>

        <!-- ==================== TAB 3: FACTS ==================== -->
        <section class="fsw-section" *ngIf="activeTab === 'facts'">
          <div class="fsw-card">
            <div class="fsw-card-head">
              <div>
                <h3>Indexed Facts in {{ sheet.name }} ({{ filteredFacts.length }})</h3>
                <p class="fsw-muted">Facts registered in this Fact Sheet across uploads, crawls, and graph imports.</p>
              </div>
              <div class="fsw-row-gap">
                <input
                  type="text"
                  class="fsw-input fsw-search-input"
                  [(ngModel)]="factFilter"
                  placeholder="Filter facts…" />
                <a mat-stroked-button routerLink="/grounding">
                  <mat-icon>verified</mat-icon>
                  Grounding Console
                </a>
                <a mat-stroked-button routerLink="/audit">
                  <mat-icon>shield</mat-icon>
                  Confidence Tiers
                </a>
              </div>
            </div>

            <div class="fsw-empty-box" *ngIf="filteredFacts.length === 0">
              <mat-icon>fact_check</mat-icon>
              <div>
                <strong>No facts match yet.</strong>
                <p>Add sources in the <strong>Sources</strong> tab and run a crawl to populate this Fact Sheet.</p>
              </div>
            </div>

            <div class="fsw-source-list" *ngIf="filteredFacts.length > 0">
              <div class="fsw-source-row" *ngFor="let fact of filteredFacts">
                <div class="fsw-source-icon">
                  <mat-icon>description</mat-icon>
                </div>
                <div class="fsw-source-info">
                  <div class="fsw-source-title-row">
                    <span class="fsw-source-label">{{ fact.fileName }}</span>
                    <span class="fsw-type-chip">{{ fact.sourceType }}</span>
                    <span class="fsw-type-chip" *ngIf="fact.extension">.{{ fact.extension }}</span>
                  </div>
                  <div class="fsw-source-sub">
                    <span>{{ fact.filePath }}</span>
                    <span *ngIf="fact.sizeBytes"> · {{ formatSize(fact.sizeBytes) }}</span>
                  </div>
                </div>
                <button
                  mat-icon-button
                  color="warn"
                  matTooltip="Delete fact"
                  (click)="deleteFact(fact)">
                  <mat-icon>delete_outline</mat-icon>
                </button>
              </div>
            </div>
          </div>
        </section>
      </main>

      <ng-template #noSheetTpl>
        <main class="fsw-main fsw-empty-center">
          <mat-icon class="fsw-drop-icon">library_books</mat-icon>
          <h2>Select or Create a Fact Sheet</h2>
          <p class="fsw-muted">Choose a Fact Sheet or .kgraph archive on the left to manage its sources and run crawls.</p>
        </main>
      </ng-template>
    </div>
  `,
  styles: [`
    :host {
      display: block;
      height: 100%;
    }
    .fsw-shell {
      display: grid;
      grid-template-columns: 290px minmax(0, 1fr);
      min-height: calc(100vh - 64px);
      background: var(--bg-canvas, #f8fafc);
      color: var(--text-primary, #0f172a);
    }
    .fsw-sidebar {
      border-right: 1px solid var(--border-subtle, #e2e8f0);
      background: var(--bg-surface, #ffffff);
      padding: 16px;
      display: flex;
      flex-direction: column;
      gap: 10px;
      overflow-y: auto;
    }
    .fsw-sidebar-head {
      display: flex;
      align-items: center;
      justify-content: space-between;
      gap: 8px;
    }
    .fsw-sidebar-title {
      margin: 0;
      font-size: 16px;
      font-weight: 700;
    }
    .fsw-sidebar-section-title {
      margin: 0;
      font-size: 13px;
      font-weight: 700;
      text-transform: uppercase;
      letter-spacing: 0.04em;
      color: #475569;
    }
    .fsw-sidebar-sub {
      margin: 2px 0 0;
      font-size: 12px;
      color: #64748b;
    }
    .fsw-side-divider {
      height: 1px;
      background: #e2e8f0;
      margin: 6px 0;
    }
    .fsw-mini-btn {
      min-width: 0 !important;
      padding: 0 10px !important;
      height: 32px !important;
    }
    .fsw-icon-sm {
      width: 28px !important;
      height: 28px !important;
      padding: 2px !important;
      line-height: 24px !important;
    }
    .fsw-icon-sm mat-icon {
      font-size: 17px;
      width: 17px;
      height: 17px;
    }
    .fsw-create-box {
      display: flex;
      flex-direction: column;
      gap: 8px;
      padding: 10px;
      border-radius: 10px;
      background: #f8fafc;
      border: 1px solid #cbd5e1;
    }
    .fsw-sheet-list,
    .fsw-archive-list {
      display: flex;
      flex-direction: column;
      gap: 5px;
    }
    .fsw-sheet-item {
      display: flex;
      align-items: flex-start;
      gap: 10px;
      padding: 9px 10px;
      border-radius: 10px;
      cursor: pointer;
      border: 1px solid transparent;
      transition: background 0.15s ease, border-color 0.15s ease;
    }
    .fsw-sheet-item:hover {
      background: #f1f5f9;
    }
    .fsw-sheet-item.active {
      background: #eff6ff;
      border-color: #93c5fd;
    }
    .fsw-archive-item {
      display: flex;
      align-items: center;
      gap: 4px;
      padding: 6px 6px 6px 9px;
      border-radius: 9px;
      border: 1px solid #e2e8f0;
      background: #f8fafc;
    }
    .fsw-archive-item.active {
      background: #eff6ff;
      border-color: #93c5fd;
    }
    .fsw-archive-main {
      flex: 1;
      min-width: 0;
      text-align: left;
      background: transparent;
      border: none;
      padding: 0;
      cursor: pointer;
      color: inherit;
    }
    .fsw-archive-name-row {
      display: flex;
      align-items: center;
      gap: 5px;
    }
    .fsw-archive-icon {
      font-size: 15px;
      width: 15px;
      height: 15px;
      color: #2563eb;
      flex-shrink: 0;
    }
    .fsw-archive-name {
      font-size: 13px;
      font-weight: 600;
      white-space: nowrap;
      overflow: hidden;
      text-overflow: ellipsis;
    }
    .fsw-archive-actions {
      display: flex;
      align-items: center;
      flex-shrink: 0;
    }
    .fsw-color-dot {
      width: 10px;
      height: 10px;
      border-radius: 50%;
      flex-shrink: 0;
      margin-top: 5px;
    }
    .fsw-color-dot.lg {
      width: 14px;
      height: 14px;
      margin-top: 0;
    }
    .fsw-sheet-meta {
      min-width: 0;
      flex: 1;
    }
    .fsw-sheet-name-row {
      display: flex;
      align-items: center;
      gap: 5px;
    }
    .fsw-sheet-name {
      font-weight: 600;
      font-size: 13.5px;
      white-space: nowrap;
      overflow: hidden;
      text-overflow: ellipsis;
    }
    .fsw-sheet-counts {
      font-size: 11.5px;
      color: #64748b;
      margin-top: 2px;
      white-space: nowrap;
      overflow: hidden;
      text-overflow: ellipsis;
    }
    .fsw-active-pill {
      font-size: 10px;
      font-weight: 700;
      padding: 1px 6px;
      border-radius: 999px;
      background: #dbeafe;
      color: #1d4ed8;
      flex-shrink: 0;
    }
    .fsw-kgraph-tag {
      font-size: 10px;
      font-weight: 700;
      padding: 1px 5px;
      border-radius: 5px;
      background: #fef3c7;
      color: #92400e;
      flex-shrink: 0;
    }
    .fsw-main {
      padding: 20px 28px 40px;
      display: flex;
      flex-direction: column;
      gap: 14px;
      min-width: 0;
    }
    .fsw-header {
      display: flex;
      justify-content: space-between;
      align-items: flex-start;
      flex-wrap: wrap;
      gap: 16px;
    }
    .fsw-title-row {
      display: flex;
      align-items: center;
      gap: 10px;
      flex-wrap: wrap;
    }
    .fsw-title {
      margin: 0;
      font-size: 22px;
      font-weight: 700;
    }
    .fsw-desc {
      margin: 4px 0 0;
      color: #475569;
      font-size: 13px;
    }
    .fsw-badges {
      display: flex;
      flex-wrap: wrap;
      gap: 8px;
      margin-top: 10px;
    }
    .fsw-badge {
      display: inline-flex;
      align-items: center;
      gap: 5px;
      font-size: 12px;
      font-weight: 500;
      padding: 4px 10px;
      border-radius: 999px;
      background: #f1f5f9;
      color: #334155;
    }
    .fsw-badge mat-icon {
      font-size: 15px;
      width: 15px;
      height: 15px;
    }
    .fsw-badge.ok {
      background: #dcfce7;
      color: #166534;
    }
    .fsw-badge.warn,
    .fsw-badge.ext {
      background: #fef3c7;
      color: #92400e;
    }
    .fsw-kgraph-strip {
      display: flex;
      align-items: center;
      justify-content: space-between;
      gap: 12px;
      flex-wrap: wrap;
      padding: 12px 16px;
      border-radius: 12px;
      background: #ffffff;
      border: 1px solid #cbd5e1;
    }
    .fsw-kgraph-strip.external {
      background: #fffbeb;
      border-color: #fcd34d;
    }
    .fsw-kgraph-strip-left {
      display: flex;
      align-items: center;
      gap: 10px;
      min-width: 0;
      flex: 1;
    }
    .fsw-kgraph-strip-copy {
      min-width: 0;
      font-size: 13px;
    }
    .fsw-kgraph-path {
      font-size: 11.5px;
      color: #64748b;
      margin-top: 2px;
      overflow: hidden;
      text-overflow: ellipsis;
      white-space: nowrap;
    }
    .fsw-attach-card {
      border-color: #93c5fd !important;
      background: #f8fbff !important;
    }
    .fsw-header-actions {
      display: flex;
      align-items: center;
      gap: 6px;
      flex-wrap: wrap;
    }
    .fsw-divider {
      width: 1px;
      height: 24px;
      background: #cbd5e1;
      margin: 0 4px;
    }
    .fsw-banner {
      display: flex;
      align-items: center;
      gap: 10px;
      padding: 10px 14px;
      border-radius: 10px;
      font-size: 13px;
    }
    .fsw-banner span {
      flex: 1;
    }
    .fsw-banner.error {
      background: #fef2f2;
      border: 1px solid #fecaca;
      color: #991b1b;
    }
    .fsw-banner.success {
      background: #f0fdf4;
      border: 1px solid #bbf7d0;
      color: #166534;
    }
    .fsw-tabs {
      display: flex;
      gap: 6px;
      border-bottom: 1px solid #e2e8f0;
    }
    .fsw-tab {
      display: inline-flex;
      align-items: center;
      gap: 7px;
      padding: 10px 16px;
      border: none;
      background: transparent;
      cursor: pointer;
      font-size: 14px;
      font-weight: 600;
      color: #64748b;
      border-bottom: 2px solid transparent;
      margin-bottom: -1px;
    }
    .fsw-tab:hover {
      color: #0f172a;
    }
    .fsw-tab.active {
      color: #2563eb;
      border-bottom-color: #2563eb;
    }
    .fsw-tab mat-icon {
      font-size: 18px;
      width: 18px;
      height: 18px;
    }
    .fsw-tab-count {
      font-size: 11px;
      padding: 1px 7px;
      border-radius: 999px;
      background: #e2e8f0;
      color: #334155;
    }
    .fsw-tab.active .fsw-tab-count {
      background: #dbeafe;
      color: #1d4ed8;
    }
    .fsw-section {
      display: flex;
      flex-direction: column;
      gap: 16px;
    }
    .fsw-card {
      background: #ffffff;
      border: 1px solid #e2e8f0;
      border-radius: 12px;
      padding: 18px 20px;
      display: flex;
      flex-direction: column;
      gap: 14px;
    }
    .fsw-card-head {
      display: flex;
      justify-content: space-between;
      align-items: flex-start;
      gap: 12px;
      flex-wrap: wrap;
    }
    .fsw-card-head h3 {
      margin: 0;
      font-size: 16px;
      font-weight: 700;
    }
    .fsw-muted {
      margin: 2px 0 0;
      font-size: 13px;
      color: #64748b;
    }
    .fsw-mode-pills {
      display: flex;
      flex-wrap: wrap;
      gap: 6px;
    }
    .fsw-mode-pill {
      display: inline-flex;
      align-items: center;
      gap: 6px;
      padding: 6px 12px;
      border-radius: 999px;
      border: 1px solid #cbd5e1;
      background: #ffffff;
      color: #334155;
      font-size: 13px;
      font-weight: 500;
      cursor: pointer;
    }
    .fsw-mode-pill mat-icon {
      font-size: 16px;
      width: 16px;
      height: 16px;
    }
    .fsw-mode-pill.active {
      background: #eff6ff;
      border-color: #2563eb;
      color: #1d4ed8;
    }
    .fsw-add-body {
      display: flex;
      flex-direction: column;
      gap: 12px;
    }
    .fsw-dropzone {
      border: 2px dashed #cbd5e1;
      border-radius: 12px;
      padding: 26px 20px;
      text-align: center;
      cursor: pointer;
      background: #f8fafc;
      transition: border-color 0.15s ease, background 0.15s ease;
    }
    .fsw-dropzone:hover,
    .fsw-dropzone.dragging {
      border-color: #2563eb;
      background: #eff6ff;
    }
    .fsw-drop-icon {
      font-size: 36px;
      width: 36px;
      height: 36px;
      color: #2563eb;
    }
    .fsw-drop-title {
      font-weight: 600;
      font-size: 14px;
      margin-top: 6px;
    }
    .fsw-drop-sub {
      font-size: 12px;
      color: #64748b;
      margin-top: 2px;
    }
    .fsw-queued-files {
      display: flex;
      flex-wrap: wrap;
      gap: 8px;
    }
    .fsw-queued-chip {
      display: inline-flex;
      align-items: center;
      gap: 6px;
      padding: 4px 6px 4px 10px;
      border-radius: 8px;
      background: #f1f5f9;
      font-size: 13px;
    }
    .fsw-grid-2 {
      display: grid;
      grid-template-columns: repeat(2, minmax(0, 1fr));
      gap: 12px;
    }
    .fsw-grid-3 {
      display: grid;
      grid-template-columns: repeat(3, minmax(0, 1fr));
      gap: 12px;
    }
    .fsw-field {
      display: flex;
      flex-direction: column;
      gap: 4px;
    }
    .fsw-field label,
    .fsw-inline-field label {
      font-size: 12px;
      font-weight: 600;
      color: #475569;
    }
    .fsw-inline-field {
      display: flex;
      align-items: center;
      gap: 8px;
    }
    .fsw-input,
    .fsw-select,
    .fsw-textarea {
      width: 100%;
      box-sizing: border-box;
      padding: 8px 11px;
      border-radius: 8px;
      border: 1px solid #cbd5e1;
      font-size: 13px;
      font-family: inherit;
      background: #ffffff;
      color: #0f172a;
    }
    .fsw-input:focus,
    .fsw-select:focus,
    .fsw-textarea:focus {
      outline: none;
      border-color: #2563eb;
      box-shadow: 0 0 0 2px rgba(37, 99, 235, 0.14);
    }
    .fsw-rename-input {
      width: 260px;
    }
    .fsw-search-input {
      width: 220px;
    }
    .fsw-form-footer {
      display: flex;
      justify-content: space-between;
      align-items: center;
      gap: 12px;
      flex-wrap: wrap;
      padding-top: 4px;
    }
    .fsw-row-gap {
      display: flex;
      align-items: center;
      gap: 8px;
      flex-wrap: wrap;
    }
    .fsw-row-end {
      display: flex;
      justify-content: flex-end;
      gap: 6px;
    }
    .fsw-source-list {
      display: flex;
      flex-direction: column;
    }
    .fsw-source-row {
      display: flex;
      align-items: center;
      gap: 12px;
      padding: 10px 6px;
      border-top: 1px solid #f1f5f9;
    }
    .fsw-source-row:first-child {
      border-top: none;
    }
    .fsw-source-icon {
      width: 36px;
      height: 36px;
      border-radius: 9px;
      background: #eff6ff;
      color: #2563eb;
      display: flex;
      align-items: center;
      justify-content: center;
      flex-shrink: 0;
    }
    .fsw-source-icon[data-kind="INLINE_TEXT"] {
      background: #f5f3ff;
      color: #7c3aed;
    }
    .fsw-source-icon[data-kind="URL"] {
      background: #ecfeff;
      color: #0891b2;
    }
    .fsw-source-icon[data-kind="LOCAL_PATH"] {
      background: #fef3c7;
      color: #b45309;
    }
    .fsw-source-icon[data-kind="CONNECTOR"] {
      background: #fce7f3;
      color: #be185d;
    }
    .fsw-conn-bar {
      display: flex;
      justify-content: space-between;
      align-items: center;
      gap: 12px;
      flex-wrap: wrap;
      padding: 10px 12px;
      border-radius: 10px;
      background: #f8fafc;
      border: 1px solid #e2e8f0;
    }
    .fsw-conn-bar-copy {
      display: flex;
      flex-direction: column;
      gap: 2px;
      font-size: 13px;
    }
    .fsw-conn-grid {
      display: grid;
      grid-template-columns: repeat(auto-fill, minmax(195px, 1fr));
      gap: 8px;
    }
    .fsw-conn-card {
      text-align: left;
      padding: 10px 12px;
      border-radius: 10px;
      border: 1px solid #e2e8f0;
      background: #ffffff;
      cursor: pointer;
      display: flex;
      flex-direction: column;
      gap: 4px;
      transition: border-color 0.15s ease, background 0.15s ease;
    }
    .fsw-conn-card:hover {
      border-color: #93c5fd;
      background: #f8fafc;
    }
    .fsw-conn-card.selected {
      border-color: #2563eb;
      background: #eff6ff;
      box-shadow: 0 0 0 1px #2563eb;
    }
    .fsw-conn-top {
      display: flex;
      justify-content: space-between;
      align-items: center;
      gap: 6px;
    }
    .fsw-conn-name {
      font-weight: 700;
      font-size: 13px;
      color: #0f172a;
    }
    .fsw-conn-pill {
      font-size: 10px;
      font-weight: 700;
      padding: 1px 6px;
      border-radius: 999px;
      flex-shrink: 0;
    }
    .fsw-conn-pill.ok {
      background: #dcfce7;
      color: #166534;
    }
    .fsw-conn-pill.need {
      background: #fef3c7;
      color: #92400e;
    }
    .fsw-conn-form {
      display: flex;
      flex-direction: column;
      gap: 12px;
      padding: 14px;
      border-radius: 10px;
      border: 1px solid #bfdbfe;
      background: #f8fbff;
    }
    .fsw-conn-form-head {
      display: flex;
      justify-content: space-between;
      align-items: center;
      gap: 10px;
      flex-wrap: wrap;
    }
    .fsw-conn-auth-note {
      display: flex;
      align-items: center;
      gap: 8px;
      padding: 8px 12px;
      border-radius: 8px;
      background: #fffbeb;
      border: 1px solid #fcd34d;
      color: #92400e;
      font-size: 12.5px;
    }
    .fsw-field-help {
      font-size: 11.5px;
      color: #64748b;
    }
    .fsw-source-info {
      min-width: 0;
      flex: 1;
    }
    .fsw-source-title-row {
      display: flex;
      align-items: center;
      gap: 6px;
      flex-wrap: wrap;
    }
    .fsw-source-label {
      font-weight: 600;
      font-size: 14px;
    }
    .fsw-type-chip {
      font-size: 11px;
      font-weight: 600;
      padding: 1px 7px;
      border-radius: 6px;
      background: #f1f5f9;
      color: #475569;
    }
    .fsw-pipeline-chip {
      font-size: 11px;
      font-weight: 600;
      padding: 1px 7px;
      border-radius: 6px;
      background: #ede9fe;
      color: #5b21b6;
    }
    .fsw-source-sub {
      font-size: 12px;
      color: #64748b;
      white-space: nowrap;
      overflow: hidden;
      text-overflow: ellipsis;
      margin-top: 2px;
    }
    .fsw-status-pill {
      font-size: 11px;
      font-weight: 700;
      padding: 3px 9px;
      border-radius: 999px;
      background: #f1f5f9;
      color: #475569;
      flex-shrink: 0;
      text-transform: uppercase;
      letter-spacing: 0.03em;
    }
    .fsw-status-pill[data-status="CRAWLING"],
    .fsw-status-pill[data-status="RUNNING"] {
      background: #dbeafe;
      color: #1d4ed8;
    }
    .fsw-status-pill[data-status="INDEXED"],
    .fsw-status-pill[data-status="COMPLETED"] {
      background: #dcfce7;
      color: #166534;
    }
    .fsw-status-pill[data-status="FAILED"] {
      background: #fee2e2;
      color: #991b1b;
    }
    .fsw-row-actions {
      display: flex;
      align-items: center;
      gap: 2px;
      flex-shrink: 0;
    }
    .fsw-block-label {
      font-size: 13px;
      font-weight: 700;
      color: #334155;
      margin-top: 4px;
    }
    .fsw-target-grid {
      display: grid;
      grid-template-columns: repeat(3, minmax(0, 1fr));
      gap: 10px;
    }
    .fsw-fork-options {
      display: flex;
      flex-direction: column;
      gap: 8px;
      padding: 12px;
      border-radius: 10px;
      background: #f8fafc;
      border: 1px solid #cbd5e1;
    }
    .fsw-fork-check {
      font-size: 13px;
    }
    .fsw-preset-grid {
      display: grid;
      grid-template-columns: repeat(auto-fill, minmax(220px, 1fr));
      gap: 10px;
    }
    .fsw-preset-card {
      text-align: left;
      padding: 12px;
      border-radius: 10px;
      border: 1px solid #e2e8f0;
      background: #ffffff;
      cursor: pointer;
      display: flex;
      flex-direction: column;
      gap: 4px;
      transition: border-color 0.15s ease, background 0.15s ease;
    }
    .fsw-preset-card:hover:not(:disabled) {
      border-color: #93c5fd;
      background: #f8fafc;
    }
    .fsw-preset-card.selected {
      border-color: #2563eb;
      background: #eff6ff;
      box-shadow: 0 0 0 1px #2563eb;
    }
    .fsw-preset-card:disabled {
      opacity: 0.5;
      cursor: not-allowed;
    }
    .fsw-preset-top {
      display: flex;
      justify-content: space-between;
      align-items: center;
      gap: 6px;
    }
    .fsw-preset-name {
      font-weight: 700;
      font-size: 13px;
      color: #0f172a;
    }
    .fsw-preset-cat {
      font-size: 10px;
      font-weight: 600;
      padding: 1px 6px;
      border-radius: 4px;
      background: #f1f5f9;
      color: #475569;
    }
    .fsw-preset-desc {
      margin: 0;
      font-size: 12px;
      color: #64748b;
      line-height: 1.35;
    }
    .fsw-steps-grid {
      display: flex;
      flex-wrap: wrap;
      gap: 8px;
    }
    .fsw-step-chip {
      display: inline-flex;
      align-items: center;
      gap: 6px;
      padding: 6px 11px;
      border-radius: 8px;
      border: 1px solid #cbd5e1;
      background: #ffffff;
      font-size: 13px;
      cursor: pointer;
      user-select: none;
    }
    .fsw-step-chip.enabled {
      border-color: #2563eb;
      background: #eff6ff;
      color: #1e40af;
      font-weight: 500;
    }
    .fsw-options-bar {
      display: flex;
      align-items: center;
      justify-content: space-between;
      flex-wrap: wrap;
      gap: 10px;
    }
    .fsw-advanced-row {
      padding: 12px;
      border-radius: 10px;
      background: #f8fafc;
      border: 1px solid #e2e8f0;
    }
    .fsw-run-list {
      display: flex;
      flex-direction: column;
      gap: 10px;
    }
    .fsw-run-card {
      padding: 12px 14px;
      border-radius: 10px;
      border: 1px solid #e2e8f0;
      background: #f8fafc;
      display: flex;
      flex-direction: column;
      gap: 8px;
    }
    .fsw-run-top {
      display: flex;
      justify-content: space-between;
      align-items: center;
      gap: 10px;
      flex-wrap: wrap;
    }
    .fsw-job-id {
      font-size: 12px;
      background: #e2e8f0;
      padding: 2px 6px;
      border-radius: 5px;
    }
    .fsw-run-progress {
      display: flex;
      flex-direction: column;
      gap: 4px;
    }
    .fsw-sync-banner {
      display: flex;
      align-items: center;
      gap: 8px;
      flex-wrap: wrap;
      padding: 8px 12px;
      border-radius: 8px;
      background: #ecfdf5;
      border: 1px solid #a7f3d0;
      color: #065f46;
      font-size: 13px;
    }
    .fsw-sync-links {
      margin-left: auto;
      display: flex;
      gap: 4px;
      flex-wrap: wrap;
    }
    .fsw-json-pre {
      margin: 0;
      padding: 12px;
      border-radius: 8px;
      background: #0f172a;
      color: #e2e8f0;
      font-size: 12px;
      line-height: 1.45;
      overflow-x: auto;
      max-height: 360px;
    }
    .fsw-empty-box {
      display: flex;
      align-items: center;
      gap: 12px;
      padding: 20px;
      border-radius: 10px;
      background: #f8fafc;
      color: #475569;
    }
    .fsw-empty-box p {
      margin: 2px 0 0;
      font-size: 13px;
    }
    .fsw-empty-center {
      align-items: center;
      justify-content: center;
      text-align: center;
    }
    .fsw-empty-side {
      font-size: 12.5px;
      color: #64748b;
      padding: 6px 4px;
    }
    .fsw-loading-inline {
      display: flex;
      align-items: center;
      gap: 8px;
      padding: 12px 4px;
      font-size: 13px;
      color: #64748b;
    }
    .fsw-err-inline {
      color: #b91c1c;
      font-size: 12px;
    }
    @media (max-width: 960px) {
      .fsw-shell {
        grid-template-columns: 1fr;
      }
      .fsw-sidebar {
        border-right: none;
        border-bottom: 1px solid #e2e8f0;
      }
      .fsw-grid-2,
      .fsw-grid-3,
      .fsw-target-grid {
        grid-template-columns: 1fr;
      }
    }
  `]
})
export class FactSheetWorkspaceComponent implements OnInit, OnDestroy {
  sheets: FactSheet[] = [];
  selectedSheet: FactSheet | null = null;
  sources: ManagedSource[] = [];
  facts: Fact[] = [];
  crawls: CrawlRunRecord[] = [];
  capabilities: CrawlCapabilitiesResponse | null = null;
  graphLink: GraphLinkInfo | null = null;

  kgraphArchives: KgraphArchiveItem[] = [];
  activeKgraph: ActiveKgraphState | null = null;
  showAttachKgraph = false;
  attachArchivePath = '';
  kgraphActionBusy = false;

  activeTab: WorkspaceTab = 'sources';
  addMode: AddSourceMode = 'upload';

  loadingSheets = false;
  loadingSources = false;
  loadingCapabilities = false;
  addingSource = false;
  launchingCrawl = false;
  creatingSheet = false;

  errorMessage: string | null = null;
  statusMessage: string | null = null;

  // Create / rename sheet
  showCreateSheet = false;
  newSheetName = '';
  newSheetDesc = '';
  renamingSheet = false;
  renameValue = '';

  // Add source form state
  isDragging = false;
  queuedFiles: File[] = [];
  addPipelineId = '';
  textTitle = '';
  textFormat: 'md' | 'txt' = 'md';
  textContent = '';
  localPath = '';
  localSourceType = '';
  localLabel = '';
  urlInput = '';
  urlSourceType: 'URL' | 'WEB_CRAWL' = 'URL';
  urlMaxDepth = 1;
  urlMaxDocuments = 25;
  urlLabel = '';

  // Harness connectors state (auth redirects to Web Harness — zero secrets in :8083)
  integrations: IntegrationsOverviewResponse | null = null;
  loadingIntegrations = false;
  selectedConnector: ConnectorDescriptor | null = null;
  connectorLocator = '';
  connectorLabel = '';
  connectorMaxDocs = 25;
  redditSortType = 'hot';
  redditTimePeriod = 'week';
  redditIncludeComments = true;
  notionIncludeSubpages = true;
  confluenceSpaceKey = '';
  jiraJql = '';
  connectorChannelConnection = '';
  connectorErpDialect = 'ODOO';
  connectorEntitySet = '';
  testingConnector = false;
  connectorTestOutput: string | null = null;
  chatHarnessInstalled = false;
  launchingWebHarness = false;

  // Selection & crawl config
  selectedSourceIds = new Set<string>();
  crawlTargetMode: CrawlTargetMode = 'MERGE';
  forkTargetName = '';
  seedFromCurrentGraph = false;
  selectedPipelineId = 'standard-text';
  selectedSteps = new Set<string>([
    'LOADING',
    'MARKDOWN_EXTRACTION',
    'CHUNKING',
    'LEXICAL_INDEX',
    'GRAPH_EXTRACTION',
    'VECTOR_INDEXING',
    'ENTITY_RESOLUTION'
  ]);
  deriveOntology = true;
  showAdvancedModel = false;
  extractionProvider = '';
  extractionModel = '';

  lastPreview: CrawlLaunchResponse | null = null;
  expandedResults: Record<string, CrawlResultResponse> = {};
  factFilter = '';

  private requestedQuerySheetId: number | null = null;
  private pollTimer: ReturnType<typeof setTimeout> | null = null;
  private subs = new Subscription();

  constructor(
    private factSheetService: FactSheetService,
    private sourcesService: FactSheetSourcesService,
    @Optional() private configService?: ConfigService,
    @Optional() private kgraphActivation?: KgraphActivationService,
    @Optional() private router?: Router,
    @Optional() private route?: ActivatedRoute,
    @Optional() private appInterop?: AppInteropService
  ) {}

  ngOnInit(): void {
    if (this.appInterop) {
      this.subs.add(
        this.appInterop.topology$.subscribe(topo => {
          const chat = topo?.peers?.find(p => p.appId === 'chat-harness');
          if (!chat) return;
          this.chatHarnessInstalled = chat.installed;
          const settingsUrl = chat.running ? (chat.deepLinks?.['settings'] || (chat.url ? `${chat.url}/#/settings` : '')) : '';
          if (settingsUrl && this.integrations && !this.integrations.webHarnessConnectionsUrl) {
            this.integrations = {
              ...this.integrations,
              webHarnessUrl: chat.url || null,
              webHarnessConnectionsUrl: settingsUrl,
              webHarnessSourcesUrl: chat.deepLinks?.['sources'] || null
            };
          }
        })
      );
    }
    if (this.configService) {
      this.subs.add(
        this.configService.config$.subscribe(cfg => {
          this.chatHarnessInstalled = !!cfg.chatHarnessInstalled;
          if (cfg.chatRunning && cfg.chatSettingsUrl && this.integrations && !this.integrations.webHarnessConnectionsUrl) {
            this.integrations = {
              ...this.integrations,
              webHarnessUrl: cfg.chatUrl || null,
              webHarnessConnectionsUrl: cfg.chatSettingsUrl,
              webHarnessSourcesUrl: cfg.chatSourcesUrl || null
            };
          }
        })
      );
    }
    const rawId = this.route?.snapshot?.queryParamMap?.get('sheetId');
    if (rawId && !Number.isNaN(Number(rawId))) {
      this.requestedQuerySheetId = Number(rawId);
    }

    if (this.kgraphActivation) {
      this.subs.add(
        this.kgraphActivation.archives$.subscribe(list => {
          this.kgraphArchives = list || [];
        })
      );
      this.subs.add(
        this.kgraphActivation.activeKgraph$.subscribe(state => {
          this.activeKgraph = state;
          // If no explicit query param was passed and we haven't selected a sheet yet, prefer active graph's sheet
          if (state?.active && state.factSheetId != null && !this.selectedSheet && this.sheets.length > 0) {
            const match = this.sheets.find(s => s.id === state.factSheetId);
            if (match) {
              this.selectSheet(match, false);
            }
          }
        })
      );
      this.kgraphActivation.ensureLoaded();
    }

    this.loadSheets(this.requestedQuerySheetId ?? undefined);
  }

  ngOnDestroy(): void {
    this.clearPollTimer();
    this.subs.unsubscribe();
  }

  get pipelines(): PipelineOption[] {
    return this.capabilities?.pipelines ?? [
      {
        id: 'standard-text',
        name: 'Standard Text',
        category: 'STANDARD_TEXT',
        description: 'Fast local text extraction for PDFs, Markdown, Word, plain text, and web pages.',
        recommended: true
      }
    ];
  }

  get steps(): StepOption[] {
    return this.capabilities?.steps ?? [];
  }

  get allSourcesSelected(): boolean {
    return this.sources.length > 0 && this.selectedSourceIds.size === this.sources.length;
  }

  get someSourcesSelected(): boolean {
    return this.selectedSourceIds.size > 0;
  }

  get filteredFacts(): Fact[] {
    const q = this.factFilter.trim().toLowerCase();
    if (!q) {
      return this.facts;
    }
    return this.facts.filter(
      f =>
        (f.fileName || '').toLowerCase().includes(q) ||
        (f.filePath || '').toLowerCase().includes(q) ||
        (f.sourceType || '').toLowerCase().includes(q)
    );
  }

  // ------------------------------------------------------------------
  // Fact Sheet & Unified .kgraph Sidebar Operations
  // ------------------------------------------------------------------

  loadSheets(selectId?: number): void {
    this.loadingSheets = true;
    this.subs.add(
      this.factSheetService.loadSheets().subscribe({
        next: sheets => {
          this.sheets = sheets || [];
          this.loadingSheets = false;
          const activeGraphSheetId = this.activeKgraph?.active ? this.activeKgraph.factSheetId : null;
          const target =
            (selectId != null ? this.sheets.find(s => s.id === selectId) : null) ||
            (this.selectedSheet ? this.sheets.find(s => s.id === this.selectedSheet!.id) : null) ||
            (activeGraphSheetId != null ? this.sheets.find(s => s.id === activeGraphSheetId) : null) ||
            this.sheets.find(s => s.isActive) ||
            this.sheets[0] ||
            null;
          if (target) {
            this.selectSheet(target, false);
          } else {
            this.selectedSheet = null;
          }
        },
        error: err => {
          this.loadingSheets = false;
          this.errorMessage = this.extractError(err, 'Failed to load Fact Sheets');
        }
      })
    );
  }

  selectSheet(sheet: FactSheet, clearMessages = true): void {
    this.selectedSheet = sheet;
    this.renamingSheet = false;
    this.showAttachKgraph = false;
    this.selectedSourceIds.clear();
    this.lastPreview = null;
    this.expandedResults = {};
    this.forkTargetName = '';
    this.clearPollTimer();
    if (clearMessages) {
      this.errorMessage = null;
      this.statusMessage = null;
    }
    this.loadGraphLink();
    this.loadSources();
    this.loadFacts();
    this.loadCrawls();
    this.loadCapabilities();
    if (this.addMode === 'connector' || !this.integrations) {
      this.loadIntegrations();
    }
  }

  loadGraphLink(): void {
    if (!this.selectedSheet) return;
    const sheetId = this.selectedSheet.id;
    this.sourcesService.getGraphLink(sheetId).subscribe({
      next: link => {
        if (this.selectedSheet?.id !== sheetId) return;
        this.graphLink = link;
        this.crawlTargetMode = link.defaultTargetMode || 'MERGE';
        this.seedFromCurrentGraph = link.backingKind === 'EXTERNAL_KGRAPH';
      },
      error: () => {
        this.graphLink = null;
        this.crawlTargetMode = 'MERGE';
      }
    });
  }

  refreshKgraphArchives(): void {
    this.kgraphActivation?.loadArchives();
    this.kgraphActivation?.loadActive();
  }

  openArchiveSheet(arch: KgraphArchiveItem): void {
    if (!this.kgraphActivation) return;
    this.kgraphActionBusy = true;
    this.errorMessage = null;
    this.kgraphActivation.activate(arch.path, { reload: false }).subscribe({
      next: res => {
        this.kgraphActionBusy = false;
        this.statusMessage = `Opened "${arch.name}" (${res.nodes} entities, ${res.edges} relations).`;
        this.loadSheets(res.factSheetId);
      },
      error: err => {
        this.kgraphActionBusy = false;
        this.errorMessage = this.extractError(err, 'Could not open .kgraph archive');
      }
    });
  }

  attachArchiveToCurrentSheet(archivePath: string): void {
    if (!this.selectedSheet || !archivePath?.trim()) return;
    const sheetId = this.selectedSheet.id;
    this.kgraphActionBusy = true;
    this.errorMessage = null;
    this.sourcesService.attachKgraph(sheetId, archivePath.trim()).subscribe({
      next: res => {
        this.kgraphActionBusy = false;
        this.showAttachKgraph = false;
        this.attachArchivePath = '';
        this.statusMessage = `Seeded "${this.selectedSheet?.name}" with ${res.nodes} entities and ${res.edges} relations.`;
        this.loadGraphLink();
        this.loadFacts();
        this.refreshKgraphArchives();
      },
      error: err => {
        this.kgraphActionBusy = false;
        this.errorMessage = this.extractError(err, 'Could not seed Fact Sheet from .kgraph');
      }
    });
  }

  forkCurrentSheetToEditable(): void {
    if (!this.selectedSheet) return;
    this.kgraphActionBusy = true;
    this.errorMessage = null;
    this.sourcesService
      .forkKgraph(this.selectedSheet.id, {
        archivePath: this.graphLink?.activeKgraphPath || null,
        copySources: true
      })
      .subscribe({
        next: forked => {
          this.kgraphActionBusy = false;
          this.statusMessage = `Created editable Fact Sheet "${forked.factSheetName}" from ${this.selectedSheet?.name}.`;
          this.refreshKgraphArchives();
          this.loadSheets(forked.factSheetId);
        },
        error: err => {
          this.kgraphActionBusy = false;
          this.errorMessage = this.extractError(err, 'Could not fork Fact Sheet');
        }
      });
  }

  forkArchiveToEditableSheet(arch: KgraphArchiveItem): void {
    const baseSheetId = this.selectedSheet?.id ?? 0;
    this.kgraphActionBusy = true;
    this.errorMessage = null;
    this.sourcesService
      .forkKgraph(baseSheetId, {
        archivePath: arch.path,
        copySources: false
      })
      .subscribe({
        next: forked => {
          this.kgraphActionBusy = false;
          this.statusMessage = `Forked "${arch.name}" into editable Fact Sheet "${forked.factSheetName}".`;
          this.refreshKgraphArchives();
          this.loadSheets(forked.factSheetId);
        },
        error: err => {
          this.kgraphActionBusy = false;
          this.errorMessage = this.extractError(err, 'Could not fork .kgraph archive');
        }
      });
  }

  inspectInKgraphView(archivePath: string): void {
    this.router?.navigate(['/kgraph'], { queryParams: { path: archivePath } });
  }

  exportKgraphUrl(factSheetId: number): string {
    return this.sourcesService.exportKgraphUrl(factSheetId);
  }

  selectTargetMode(mode: CrawlTargetMode): void {
    this.crawlTargetMode = mode;
    if (mode === 'FORK_NEW_SHEET') {
      this.seedFromCurrentGraph = this.graphLink?.backingKind === 'EXTERNAL_KGRAPH';
    }
  }

  toggleCreateSheet(): void {
    this.showCreateSheet = !this.showCreateSheet;
    this.newSheetName = '';
    this.newSheetDesc = '';
  }

  createSheet(): void {
    const name = this.newSheetName.trim();
    if (!name) return;
    this.creatingSheet = true;
    this.errorMessage = null;
    this.factSheetService
      .createSheet({ name, description: this.newSheetDesc.trim() || undefined, color: '#2563eb', icon: 'library_books' })
      .subscribe({
        next: created => {
          this.creatingSheet = false;
          this.showCreateSheet = false;
          this.statusMessage = `Created Fact Sheet "${created.name}".`;
          this.loadSheets(created.id);
        },
        error: err => {
          this.creatingSheet = false;
          this.errorMessage = this.extractError(err, 'Could not create Fact Sheet');
        }
      });
  }

  activateSelectedSheet(): void {
    if (!this.selectedSheet) return;
    this.factSheetService.activateSheet(this.selectedSheet.id).subscribe({
      next: active => {
        this.statusMessage = `"${active.name}" is now the active workspace Fact Sheet.`;
        this.kgraphActivation?.loadActive();
        this.loadSheets(active.id);
      },
      error: err => (this.errorMessage = this.extractError(err, 'Could not activate Fact Sheet'))
    });
  }

  startRename(): void {
    if (!this.selectedSheet) return;
    this.renameValue = this.selectedSheet.name;
    this.renamingSheet = true;
  }

  saveRename(): void {
    if (!this.selectedSheet || !this.renameValue.trim()) return;
    this.factSheetService
      .updateSheet(this.selectedSheet.id, {
        name: this.renameValue.trim(),
        description: this.selectedSheet.description || undefined
      })
      .subscribe({
        next: updated => {
          this.renamingSheet = false;
          this.statusMessage = `Renamed Fact Sheet to "${updated.name}".`;
          this.loadSheets(updated.id);
        },
        error: err => (this.errorMessage = this.extractError(err, 'Could not rename Fact Sheet'))
      });
  }

  deriveSelectedSheet(): void {
    if (!this.selectedSheet) return;
    const copyName = `${this.selectedSheet.name} (Copy)`;
    this.factSheetService
      .deriveSheet(this.selectedSheet.id, {
        name: copyName,
        description: this.selectedSheet.description || undefined
      })
      .subscribe({
        next: derived => {
          this.statusMessage = `Cloned Fact Sheet as "${derived.name}".`;
          this.loadSheets(derived.id);
        },
        error: err => (this.errorMessage = this.extractError(err, 'Could not clone Fact Sheet'))
      });
  }

  deleteSelectedSheet(): void {
    if (!this.selectedSheet || this.sheets.length <= 1) return;
    const target = this.selectedSheet;
    if (!window.confirm(`Delete Fact Sheet "${target.name}"?`)) return;
    this.factSheetService.deleteSheet(target.id).subscribe({
      next: () => {
        this.statusMessage = `Deleted Fact Sheet "${target.name}".`;
        this.selectedSheet = null;
        this.loadSheets();
      },
      error: err => (this.errorMessage = this.extractError(err, 'Could not delete Fact Sheet'))
    });
  }

  // ------------------------------------------------------------------
  // Managed Sources CRUD
  // ------------------------------------------------------------------

  loadSources(): void {
    if (!this.selectedSheet) return;
    const sheetId = this.selectedSheet.id;
    this.loadingSources = true;
    this.sourcesService.listSources(sheetId).subscribe({
      next: list => {
        if (this.selectedSheet?.id !== sheetId) return;
        this.sources = list || [];
        this.loadingSources = false;
      },
      error: err => {
        this.loadingSources = false;
        this.errorMessage = this.extractError(err, 'Failed to load sources');
      }
    });
  }

  onDragOver(event: DragEvent): void {
    event.preventDefault();
    this.isDragging = true;
  }

  onDragLeave(event: DragEvent): void {
    event.preventDefault();
    this.isDragging = false;
  }

  onDrop(event: DragEvent): void {
    event.preventDefault();
    this.isDragging = false;
    const files = event.dataTransfer?.files;
    if (files && files.length > 0) {
      this.queuedFiles = [...this.queuedFiles, ...Array.from(files)];
    }
  }

  onFilesSelected(event: Event): void {
    const input = event.target as HTMLInputElement;
    if (input.files && input.files.length > 0) {
      this.queuedFiles = [...this.queuedFiles, ...Array.from(input.files)];
      input.value = '';
    }
  }

  removeQueuedFile(index: number): void {
    this.queuedFiles = this.queuedFiles.filter((_, i) => i !== index);
  }

  uploadQueuedFiles(): void {
    if (!this.selectedSheet || this.queuedFiles.length === 0) return;
    this.addingSource = true;
    this.errorMessage = null;
    this.sourcesService
      .uploadFiles(this.selectedSheet.id, this.queuedFiles, this.addPipelineId || null)
      .subscribe({
        next: added => {
          this.addingSource = false;
          this.queuedFiles = [];
          this.statusMessage = `Uploaded ${added.length} ${added.length === 1 ? 'source' : 'sources'}.`;
          this.loadSources();
        },
        error: err => {
          this.addingSource = false;
          this.errorMessage = this.extractError(err, 'Upload failed');
        }
      });
  }

  submitInlineText(): void {
    if (!this.selectedSheet || !this.textContent.trim()) return;
    this.addingSource = true;
    this.errorMessage = null;
    this.sourcesService
      .addInlineText(this.selectedSheet.id, {
        title: this.textTitle.trim() || 'Untitled Note',
        content: this.textContent,
        format: this.textFormat,
        preferredPipelineId: this.addPipelineId || null
      })
      .subscribe({
        next: created => {
          this.addingSource = false;
          this.textTitle = '';
          this.textContent = '';
          this.statusMessage = `Added text source "${created.label}".`;
          this.loadSources();
        },
        error: err => {
          this.addingSource = false;
          this.errorMessage = this.extractError(err, 'Could not save text source');
        }
      });
  }

  submitLocalPath(): void {
    if (!this.selectedSheet || !this.localPath.trim()) return;
    this.addingSource = true;
    this.errorMessage = null;
    this.sourcesService
      .addLocalPath(this.selectedSheet.id, {
        path: this.localPath.trim(),
        label: this.localLabel.trim() || undefined,
        sourceType: this.localSourceType || null,
        preferredPipelineId: this.addPipelineId || null
      })
      .subscribe({
        next: created => {
          this.addingSource = false;
          this.localPath = '';
          this.localLabel = '';
          this.statusMessage = `Added local source "${created.label}" (${created.sourceType}).`;
          this.loadSources();
        },
        error: err => {
          this.addingSource = false;
          this.errorMessage = this.extractError(err, 'Could not add local path');
        }
      });
  }

  submitUrl(): void {
    if (!this.selectedSheet || !this.urlInput.trim()) return;
    this.addingSource = true;
    this.errorMessage = null;
    this.sourcesService
      .addUrl(this.selectedSheet.id, {
        url: this.urlInput.trim(),
        label: this.urlLabel.trim() || undefined,
        sourceType: this.urlSourceType,
        maxDepth: this.urlSourceType === 'WEB_CRAWL' ? this.urlMaxDepth : undefined,
        maxDocuments: this.urlSourceType === 'WEB_CRAWL' ? this.urlMaxDocuments : undefined,
        preferredPipelineId: this.addPipelineId || null
      })
      .subscribe({
        next: created => {
          this.addingSource = false;
          this.urlInput = '';
          this.urlLabel = '';
          this.statusMessage = `Added web source "${created.label}".`;
          this.loadSources();
        },
        error: err => {
          this.addingSource = false;
          this.errorMessage = this.extractError(err, 'Could not add web URL');
        }
      });
  }

  get primaryConnectors(): ConnectorDescriptor[] {
    return this.integrations?.connectors ?? [];
  }

  openConnectorMode(): void {
    this.addMode = 'connector';
    if (!this.integrations) {
      this.loadIntegrations();
    }
  }

  launchWebHarnessForConnections(): void {
    if (this.launchingWebHarness) return;
    if (this.appInterop) {
      this.launchingWebHarness = true;
      this.errorMessage = null;
      this.appInterop.openApp('chat-harness', { deepLink: 'settings', autoLaunch: true }).subscribe({
        next: res => {
          this.launchingWebHarness = false;
          if (res?.ok && res.url) {
            this.statusMessage = res.started
              ? `Web Harness started. Opening Connections…`
              : `Web Harness is live. Opening Connections…`;
            this.loadIntegrations();
          } else {
            this.errorMessage = res?.error || 'Could not start Web Harness';
          }
        },
        error: err => {
          this.launchingWebHarness = false;
          this.errorMessage = this.extractError(err, 'Could not start Web Harness');
        }
      });
      return;
    }
    if (!this.configService) return;
    this.launchingWebHarness = true;
    this.errorMessage = null;
    this.configService.launchWebHarness().subscribe({
      next: res => {
        this.launchingWebHarness = false;
        if (res?.ok && res.chatSettingsUrl) {
          this.statusMessage = res.started
            ? `Web Harness started at ${res.chatUrl}. Opening Connections…`
            : `Web Harness is live at ${res.chatUrl}. Opening Connections…`;
          window.open(res.chatSettingsUrl, '_blank', 'noopener');
          this.loadIntegrations();
        } else {
          this.errorMessage = res?.error || 'Could not start Web Harness';
        }
      },
      error: err => {
        this.launchingWebHarness = false;
        this.errorMessage = this.extractError(err, 'Could not start Web Harness');
      }
    });
  }

  loadIntegrations(): void {
    if (!this.selectedSheet) return;
    const sheetId = this.selectedSheet.id;
    this.loadingIntegrations = true;
    this.sourcesService.getIntegrationsOverview(sheetId).subscribe({
      next: overview => {
        if (this.selectedSheet?.id !== sheetId) return;
        this.integrations = overview;
        this.loadingIntegrations = false;
        if (!this.selectedConnector && overview.connectors.length > 0) {
          this.selectConnector(overview.connectors[0]);
        } else if (this.selectedConnector) {
          const updated = overview.connectors.find(c => c.sourceType === this.selectedConnector!.sourceType);
          if (updated) this.selectedConnector = updated;
        }
      },
      error: () => {
        this.loadingIntegrations = false;
      }
    });
  }

  selectConnector(conn: ConnectorDescriptor): void {
    this.selectedConnector = conn;
    this.connectorLocator = conn.sourceType === 'NOTION' ? 'workspace'
      : conn.sourceType === 'GMAIL' ? 'label:inbox'
      : conn.sourceType === 'EMAIL' ? 'INBOX'
      : conn.sourceType === 'GDRIVE' ? 'root'
      : conn.sourceType === 'ONEDRIVE' ? '/'
      : '';
    this.connectorLabel = '';
    this.connectorMaxDocs = conn.sourceType === 'REDDIT' ? 25 : 50;
    this.connectorTestOutput = null;
  }

  private buildConnectorPayload() {
    const conn = this.selectedConnector!;
    const effectiveType = conn.category === 'erp' ? this.connectorErpDialect : conn.sourceType;
    const props: Record<string, unknown> = {};
    if (conn.sourceType === 'REDDIT') {
      props['sortType'] = this.redditSortType;
      props['timePeriod'] = this.redditTimePeriod;
      props['includeComments'] = this.redditIncludeComments;
    } else if (conn.sourceType === 'NOTION') {
      props['includeSubpages'] = this.notionIncludeSubpages;
    } else if (conn.sourceType === 'CONFLUENCE' && this.confluenceSpaceKey.trim()) {
      props['spaceKey'] = this.confluenceSpaceKey.trim();
    } else if (conn.sourceType === 'JIRA' && this.jiraJql.trim()) {
      props['jql'] = this.jiraJql.trim();
    } else if (conn.category === 'erp' && this.connectorEntitySet.trim()) {
      props['entitySet'] = this.connectorEntitySet.trim();
    }
    if (this.connectorChannelConnection.trim()) {
      props['fromChannelConnection'] = this.connectorChannelConnection.trim();
    }
    return {
      sourceType: effectiveType,
      locator: this.connectorLocator.trim(),
      label: this.connectorLabel.trim() || undefined,
      maxDocuments: this.connectorMaxDocs || 25,
      properties: Object.keys(props).length > 0 ? props : undefined,
      preferredPipelineId: this.addPipelineId || null
    };
  }

  testSelectedConnector(): void {
    if (!this.selectedSheet || !this.selectedConnector) return;
    this.testingConnector = true;
    this.connectorTestOutput = null;
    this.errorMessage = null;
    this.sourcesService.testConnector(this.selectedSheet.id, this.buildConnectorPayload()).subscribe({
      next: resp => {
        this.testingConnector = false;
        if (!resp.ok) {
          this.errorMessage = resp.error || 'Connector dry-run failed';
        } else {
          this.statusMessage = `${this.selectedConnector?.name} dry-run preview succeeded (zero persistence).`;
        }
        this.connectorTestOutput = this.formatJson(resp.preview || resp.rawText || resp.error);
      },
      error: err => {
        this.testingConnector = false;
        this.errorMessage = this.extractError(err, 'Connector dry-run failed');
      }
    });
  }

  submitConnectorSource(): void {
    if (!this.selectedSheet || !this.selectedConnector) return;
    this.addingSource = true;
    this.errorMessage = null;
    this.sourcesService.addConnector(this.selectedSheet.id, this.buildConnectorPayload()).subscribe({
      next: created => {
        this.addingSource = false;
        this.connectorLabel = '';
        this.connectorTestOutput = null;
        this.statusMessage = `Added ${this.selectedConnector?.name} source "${created.label}". Click Crawl to extract into your Fact Sheet graph.`;
        this.loadSources();
      },
      error: err => {
        this.addingSource = false;
        this.errorMessage = this.extractError(err, 'Could not add connector source');
      }
    });
  }

  deleteSource(source: ManagedSource): void {
    if (!this.selectedSheet) return;
    this.sourcesService.deleteSource(this.selectedSheet.id, source.id).subscribe({
      next: () => {
        this.selectedSourceIds.delete(source.id);
        this.sources = this.sources.filter(s => s.id !== source.id);
        this.statusMessage = `Removed "${source.label}".`;
      },
      error: err => (this.errorMessage = this.extractError(err, 'Could not remove source'))
    });
  }

  toggleSourceSelection(id: string, checked: boolean): void {
    if (checked) {
      this.selectedSourceIds.add(id);
    } else {
      this.selectedSourceIds.delete(id);
    }
  }

  toggleSelectAllSources(checked: boolean): void {
    this.selectedSourceIds.clear();
    if (checked) {
      for (const s of this.sources) {
        this.selectedSourceIds.add(s.id);
      }
    }
  }

  // ------------------------------------------------------------------
  // Capabilities, Crawls & Polling
  // ------------------------------------------------------------------

  loadCapabilities(): void {
    if (!this.selectedSheet) return;
    const sheetId = this.selectedSheet.id;
    this.loadingCapabilities = true;
    this.sourcesService.discoverCapabilities(sheetId).subscribe({
      next: caps => {
        if (this.selectedSheet?.id !== sheetId) return;
        this.capabilities = caps;
        this.loadingCapabilities = false;
        if (caps.steps.length > 0 && this.selectedSteps.size === 0) {
          for (const st of caps.steps) {
            if (st.defaultEnabled) this.selectedSteps.add(st.id);
          }
        }
      },
      error: () => {
        this.loadingCapabilities = false;
      }
    });
  }

  toggleStep(stepId: string, enabled: boolean): void {
    if (enabled) {
      this.selectedSteps.add(stepId);
    } else {
      this.selectedSteps.delete(stepId);
    }
  }

  runCrawl(dryRun: boolean, explicitSourceIds?: string[]): void {
    if (!this.selectedSheet) return;
    const sheetId = this.selectedSheet.id;
    const ids = explicitSourceIds ?? (this.selectedSourceIds.size > 0 ? Array.from(this.selectedSourceIds) : undefined);

    this.launchingCrawl = true;
    this.errorMessage = null;
    this.statusMessage = null;

    this.sourcesService
      .startCrawl(sheetId, {
        sourceIds: ids,
        dryRun,
        pipelineId: this.selectedPipelineId || null,
        steps: Array.from(this.selectedSteps),
        deriveOntology: this.deriveOntology,
        provider: this.extractionProvider.trim() || null,
        model: this.extractionModel.trim() || null,
        targetMode: this.crawlTargetMode,
        targetSheetName: this.crawlTargetMode === 'FORK_NEW_SHEET' ? (this.forkTargetName.trim() || null) : null,
        seedFromCurrentGraph: this.crawlTargetMode === 'FORK_NEW_SHEET' ? this.seedFromCurrentGraph : undefined
      })
      .subscribe({
        next: resp => {
          this.launchingCrawl = false;
          if (!resp.ok) {
            this.errorMessage = resp.error || 'Crawl request failed';
            return;
          }
          this.activeTab = 'crawl';
          if (dryRun) {
            this.lastPreview = resp;
            this.statusMessage = 'Dry-run preview completed (zero persistence).';
          } else if (resp.targetFactSheetId && resp.targetFactSheetId !== sheetId) {
            this.statusMessage = `Forked to "${resp.targetFactSheetName || 'New Fact Sheet'}" and started crawl (${resp.jobId}).`;
            this.forkTargetName = '';
            this.refreshKgraphArchives();
            this.loadSheets(resp.targetFactSheetId);
          } else {
            this.statusMessage = `Crawl started (${resp.jobId}). Polling progress…`;
            this.loadSources();
            this.loadCrawls();
          }
        },
        error: err => {
          this.launchingCrawl = false;
          this.errorMessage = this.extractError(err, dryRun ? 'Dry-run preview failed' : 'Failed to start crawl');
        }
      });
  }

  loadCrawls(): void {
    if (!this.selectedSheet) return;
    const sheetId = this.selectedSheet.id;
    this.sourcesService.listCrawls(sheetId).subscribe({
      next: runs => {
        if (this.selectedSheet?.id !== sheetId) return;
        this.crawls = runs || [];
        this.schedulePollIfActive();
      },
      error: () => {
        // Non-fatal
      }
    });
  }

  refreshAllCrawls(): void {
    if (!this.selectedSheet) return;
    const active = this.crawls.filter(c => !c.terminal);
    if (active.length === 0) {
      this.loadCrawls();
      return;
    }
    for (const run of active) {
      this.pollSingleRun(run.jobId);
    }
  }

  cancelRun(run: CrawlRunRecord): void {
    if (!this.selectedSheet) return;
    this.sourcesService.cancelCrawl(this.selectedSheet.id, run.jobId).subscribe({
      next: resp => {
        if (resp.run) {
          this.replaceRun(resp.run);
        }
        this.statusMessage = `Cancelled crawl ${run.jobId}.`;
        this.loadSources();
      },
      error: err => (this.errorMessage = this.extractError(err, 'Could not cancel crawl'))
    });
  }

  inspectRunResult(run: CrawlRunRecord): void {
    if (!this.selectedSheet) return;
    if (this.expandedResults[run.jobId]) {
      delete this.expandedResults[run.jobId];
      return;
    }
    this.sourcesService.getCrawlResult(this.selectedSheet.id, run.jobId).subscribe({
      next: res => {
        this.expandedResults[run.jobId] = res;
        if (res.run) {
          this.replaceRun(res.run);
        }
        if (res.kgraphActivation) {
          this.statusMessage = `Imported ${res.kgraphActivation.nodes} entities and ${res.kgraphActivation.edges} relations into ${this.selectedSheet?.name}.`;
          this.loadGraphLink();
          this.loadFacts();
          this.refreshKgraphArchives();
        }
      },
      error: err => (this.errorMessage = this.extractError(err, 'Could not fetch crawl result'))
    });
  }

  private schedulePollIfActive(): void {
    this.clearPollTimer();
    const active = this.crawls.filter(c => !c.terminal);
    if (active.length === 0 || !this.selectedSheet) {
      return;
    }
    const delay = Math.max(1500, active[0].pollAfterMs || 2500);
    this.pollTimer = setTimeout(() => {
      for (const run of active) {
        this.pollSingleRun(run.jobId);
      }
    }, delay);
  }

  private pollSingleRun(jobId: string): void {
    if (!this.selectedSheet) return;
    const sheetId = this.selectedSheet.id;
    this.sourcesService.getCrawlStatus(sheetId, jobId).subscribe({
      next: resp => {
        if (this.selectedSheet?.id !== sheetId) return;
        if (resp.run) {
          this.replaceRun(resp.run);
          if (resp.run.terminal) {
            this.loadSources();
            this.loadFacts();
            this.loadGraphLink();
            this.refreshKgraphArchives();
            if (resp.kgraphActivation) {
              this.statusMessage = `Crawl finished and synced ${resp.kgraphActivation.nodes} entities / ${resp.kgraphActivation.edges} relations into "${this.selectedSheet.name}".`;
            }
          }
        }
        this.schedulePollIfActive();
      },
      error: () => {
        this.schedulePollIfActive();
      }
    });
  }

  private replaceRun(updated: CrawlRunRecord): void {
    const idx = this.crawls.findIndex(r => r.jobId === updated.jobId);
    if (idx >= 0) {
      this.crawls = [...this.crawls.slice(0, idx), updated, ...this.crawls.slice(idx + 1)];
    } else {
      this.crawls = [updated, ...this.crawls];
    }
  }

  private clearPollTimer(): void {
    if (this.pollTimer) {
      clearTimeout(this.pollTimer);
      this.pollTimer = null;
    }
  }

  // ------------------------------------------------------------------
  // Facts Tab
  // ------------------------------------------------------------------

  loadFacts(): void {
    if (!this.selectedSheet) return;
    const sheetId = this.selectedSheet.id;
    this.factSheetService.loadSheetFacts(sheetId).subscribe({
      next: list => {
        if (this.selectedSheet?.id !== sheetId) return;
        this.facts = list || [];
      },
      error: () => {
        this.facts = [];
      }
    });
  }

  deleteFact(fact: Fact): void {
    this.factSheetService.deleteFact(fact.id).subscribe({
      next: () => {
        this.facts = this.facts.filter(f => f.id !== fact.id);
        this.statusMessage = `Deleted fact "${fact.fileName}".`;
      },
      error: err => (this.errorMessage = this.extractError(err, 'Could not delete fact'))
    });
  }

  // ------------------------------------------------------------------
  // Display Helpers
  // ------------------------------------------------------------------

  trackSheet(_: number, s: FactSheet): number {
    return s.id;
  }

  trackArchive(_: number, a: KgraphArchiveItem): string {
    return a.path;
  }

  trackSource(_: number, s: ManagedSource): string {
    return s.id;
  }

  trackRun(_: number, r: CrawlRunRecord): string {
    return r.jobId;
  }

  isSheetBackedByExternalKgraph(sheet: FactSheet): boolean {
    return !!(sheet.description && sheet.description.includes('[kgraph:'));
  }

  cleanSheetDescription(sheet: FactSheet): string {
    if (!sheet.description) return '';
    return sheet.description.replace(/\[kgraph:[^\]]+\]\s*/g, '').trim();
  }

  formatSize(bytes: number): string {
    return formatFileSize(bytes || 0);
  }

  formatJson(val: unknown): string {
    if (typeof val === 'string') return val;
    try {
      return JSON.stringify(val, null, 2);
    } catch {
      return String(val);
    }
  }

  iconForSource(src: ManagedSource): string {
    if (src.kind === 'CONNECTOR') {
      switch ((src.sourceType || '').toUpperCase()) {
        case 'REDDIT': return 'forum';
        case 'NOTION': return 'article';
        case 'OBSIDIAN': return 'auto_stories';
        case 'SLACK':
        case 'SLACK_HISTORY':
        case 'DISCORD':
        case 'DISCORD_HISTORY': return 'chat';
        case 'GMAIL':
        case 'EMAIL':
        case 'IMAP':
        case 'POP3': return 'mail';
        case 'GDRIVE':
        case 'ONEDRIVE': return 'cloud';
        default: return 'extension';
      }
    }
    if (src.kind === 'INLINE_TEXT') return 'notes';
    if (src.kind === 'URL') return 'language';
    if (src.sourceType === 'CODE_PROJECT') return 'code';
    if (src.sourceType === 'DIRECTORY') return 'folder';
    if ((src.mimeType || '').includes('pdf') || src.label.toLowerCase().endsWith('.pdf')) return 'picture_as_pdf';
    if ((src.mimeType || '').startsWith('image/')) return 'image';
    return 'description';
  }

  labelForSourceType(src: ManagedSource): string {
    if (src.kind === 'CONNECTOR') return src.sourceType;
    if (src.kind === 'INLINE_TEXT') return 'Text Note';
    if (src.sourceType === 'CODE_PROJECT') return 'Code Repo';
    if (src.sourceType === 'DIRECTORY') return 'Folder';
    if (src.sourceType === 'WEB_CRAWL') return 'Web Crawl';
    if (src.sourceType === 'URL') return 'Web Page';
    if ((src.mimeType || '').includes('pdf')) return 'PDF';
    return 'File';
  }

  labelForStatus(status: string): string {
    switch (status) {
      case 'CRAWLING': return 'Crawling…';
      case 'INDEXED': return 'Indexed';
      case 'FAILED': return 'Failed';
      default: return 'Pending';
    }
  }

  labelForTargetMode(mode: CrawlTargetMode): string {
    switch (mode) {
      case 'REBUILD': return 'Rebuild graph';
      case 'FORK_NEW_SHEET': return this.seedFromCurrentGraph ? 'Fork + seed' : 'Fresh topic graph';
      default: return 'Merge into graph';
    }
  }

  runStatusBucket(run: CrawlRunRecord): string {
    const s = (run.state || '').toUpperCase();
    if (['COMPLETED', 'SUCCEEDED', 'SUCCESS', 'FINISHED', 'DONE'].includes(s)) return 'COMPLETED';
    if (['FAILED', 'ERROR'].includes(s)) return 'FAILED';
    if (!run.terminal) return 'RUNNING';
    return 'PENDING';
  }

  private extractError(err: any, fallback: string): string {
    return err?.error?.error || err?.error?.message || err?.message || fallback;
  }
}

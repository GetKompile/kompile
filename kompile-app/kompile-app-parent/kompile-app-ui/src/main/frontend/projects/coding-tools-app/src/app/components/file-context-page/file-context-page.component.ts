/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

import { Component, OnDestroy, OnInit } from '@angular/core';
import { CommonModule } from '@angular/common';
import { FormsModule } from '@angular/forms';
import { ActivatedRoute, Router } from '@angular/router';
import { MatIconModule } from '@angular/material/icon';
import { MatButtonModule } from '@angular/material/button';
import { Subscription } from 'rxjs';
import { DiffFileSummary, DiffIndexService } from '@shared/services/diff-index.service';
import { CodingToolsService, CodeIndexStatus } from '../../services/coding-tools.service';
import { CodingLiveRefreshService } from '../../services/coding-live-refresh.service';
import { FileContextPanelComponent } from '../file-context-panel/file-context-panel.component';

@Component({
  standalone: true,
  selector: 'app-file-context-page',
  imports: [
    CommonModule,
    FormsModule,
    MatIconModule,
    MatButtonModule,
    FileContextPanelComponent
  ],
  templateUrl: './file-context-page.component.html',
  styleUrls: ['./file-context-page.component.css']
})
export class FileContextPageComponent implements OnInit, OnDestroy {
  selectedFile: string | null = null;
  projectDirectory = '';
  projectId = '';

  pathInput = '';
  fileFilter = '';
  symbolQuery = '';

  status: CodeIndexStatus | null = null;
  recentFiles: DiffFileSummary[] = [];
  symbolMatches: { filePath: string; name: string; entityType: string }[] = [];
  loadingFiles = false;
  searchingSymbols = false;
  private readonly liveSubs = new Subscription();

  constructor(
    private readonly route: ActivatedRoute,
    private readonly router: Router,
    private readonly diffIndex: DiffIndexService,
    private readonly codingTools: CodingToolsService,
    private readonly liveRefresh: CodingLiveRefreshService
  ) {}

  ngOnInit(): void {
    this.liveSubs.add(this.route.queryParamMap.subscribe(q => {
      const f = q.get('file');
      const p = q.get('project');
      const pid = q.get('projectId');
      if (p !== null) this.projectDirectory = p;
      if (pid !== null) this.projectId = pid;
      if (f) {
        this.selectedFile = f;
        this.pathInput = f;
      }
    }));
    this.loadStatus();
    this.loadRecentFiles();

    this.liveSubs.add(this.liveRefresh.updates$.subscribe(() => {
      if (this.liveRefresh.autoRefresh) {
        this.loadRecentFiles(true);
      }
    }));
    this.liveSubs.add(this.liveRefresh.manualRefresh$.subscribe(() => {
      this.loadRecentFiles(true);
    }));
  }

  ngOnDestroy(): void {
    this.liveSubs.unsubscribe();
  }

  loadStatus(): void {
    this.codingTools.getCodeIndexStatus(
      this.projectDirectory || undefined,
      this.projectId || undefined
    ).subscribe({
      next: s => {
        this.status = s;
        if (!this.projectId && s.projectId) {
          this.projectId = s.projectId;
        }
      },
      error: () => {}
    });
  }

  loadRecentFiles(silent = false): void {
    if (!silent) {
      this.loadingFiles = true;
    }
    this.diffIndex.listFiles(this.projectDirectory || undefined).subscribe({
      next: files => {
        this.recentFiles = files || [];
        this.loadingFiles = false;
        if (!this.selectedFile && this.recentFiles.length > 0) {
          this.openFile(this.recentFiles[0].filePath);
        }
      },
      error: () => {
        this.loadingFiles = false;
      }
    });
  }

  get filteredRecentFiles(): DiffFileSummary[] {
    const q = this.fileFilter.trim().toLowerCase();
    if (!q) return this.recentFiles.slice(0, 80);
    return this.recentFiles.filter(f => f.filePath.toLowerCase().includes(q)).slice(0, 80);
  }

  openFromInput(): void {
    const fp = this.pathInput.trim();
    if (!fp) return;
    this.openFile(fp);
  }

  openFile(filePath: string): void {
    if (!filePath) return;
    this.selectedFile = filePath;
    this.pathInput = filePath;
    this.router.navigate([], {
      relativeTo: this.route,
      queryParams: {
        file: filePath,
        project: this.projectDirectory || null,
        projectId: this.projectId || null
      },
      queryParamsHandling: 'merge',
      replaceUrl: true
    });
  }

  searchBySymbol(): void {
    const q = this.symbolQuery.trim();
    if (!q) {
      this.symbolMatches = [];
      return;
    }
    this.searchingSymbols = true;
    this.codingTools.searchCodeIndex(
      q,
      undefined,
      this.projectDirectory || undefined,
      this.projectId || undefined,
      30
    ).subscribe({
      next: res => {
        const seen = new Set<string>();
        this.symbolMatches = [];
        for (const r of res.results || []) {
          const fp = String(r['filePath'] || r['file_path'] || '').trim();
          if (!fp || seen.has(fp)) continue;
          seen.add(fp);
          this.symbolMatches.push({
            filePath: fp,
            name: String(r['name'] || r['fullyQualifiedName'] || ''),
            entityType: String(r['entityType'] || r['entity_type'] || '')
          });
        }
        this.searchingSymbols = false;
      },
      error: () => {
        this.searchingSymbols = false;
      }
    });
  }

  shortPath(fp: string): string {
    if (!fp) return '';
    const parts = fp.replace(/\\/g, '/').split('/');
    return parts.length > 3 ? '…/' + parts.slice(-3).join('/') : fp;
  }
}

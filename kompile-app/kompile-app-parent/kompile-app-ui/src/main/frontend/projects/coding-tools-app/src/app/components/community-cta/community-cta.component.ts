/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

import { Component, HostListener, OnInit } from '@angular/core';
import { CommonModule } from '@angular/common';
import { MatIconModule } from '@angular/material/icon';
import { MatTooltipModule } from '@angular/material/tooltip';

const REPO_URL = 'https://github.com/GetKompile/kompile';
const RELEASES_URL = 'https://github.com/GetKompile/kompile/releases';
const DOCS_URL = 'https://getkompile.github.io/kompile/getting-started/';
const STAR_CACHE_KEY = 'kompile.github.stars.v1';
const STAR_CACHE_TTL_MS = 60 * 60 * 1000;

@Component({
  standalone: true,
  selector: 'app-community-cta',
  imports: [CommonModule, MatIconModule, MatTooltipModule],
  template: `
    <div class="cta-group">
      <a class="cta-btn github-btn"
         [href]="repoUrl"
         target="_blank"
         rel="noopener noreferrer"
         matTooltip="Star GetKompile/kompile on GitHub">
        <svg class="gh-mark" viewBox="0 0 16 16" aria-hidden="true">
          <path fill="currentColor" d="M8 0C3.58 0 0 3.58 0 8c0 3.54 2.29 6.53 5.47 7.59.4.07.55-.17.55-.38 0-.19-.01-.82-.01-1.49-2.01.37-2.53-.49-2.69-.94-.09-.23-.48-.94-.82-1.13-.28-.15-.68-.52-.01-.53.63-.01 1.08.58 1.23.82.72 1.21 1.87.87 2.33.66.07-.52.28-.87.51-1.07-1.78-.2-3.64-.89-3.64-3.95 0-.87.31-1.59.82-2.15-.08-.2-.36-1.02.08-2.12 0 0 .67-.21 2.2.82.64-.18 1.32-.27 2-.27.68 0 1.36.09 2 .27 1.53-1.04 2.2-.82 2.2-.82.44 1.1.16 1.92.08 2.12.51.56.82 1.27.82 2.15 0 3.07-1.87 3.75-3.65 3.95.29.25.54.73.54 1.48 0 1.07-.01 1.93-.01 2.2 0 .21.15.46.55.38A8.013 8.013 0 0016 8c0-4.42-3.58-8-8-8z"/>
        </svg>
        <mat-icon class="star-icon">star</mat-icon>
        <span class="cta-label">Star on GitHub</span>
        <span class="star-count" *ngIf="starCount !== null">{{ formatStars(starCount) }}</span>
      </a>

      <button type="button"
              class="cta-btn download-btn"
              (click)="openModal()"
              matTooltip="Install Kompile CLI, Web Harness & Coding Tools">
        <mat-icon>download</mat-icon>
        <span class="cta-label">Download</span>
      </button>
    </div>

    <!-- Download & Install Modal -->
    <div class="dl-backdrop" *ngIf="modalOpen" (click)="closeModal()">
      <div class="dl-modal" role="dialog" aria-modal="true" aria-label="Download Kompile" (click)="$event.stopPropagation()">
        <div class="dl-header">
          <div class="dl-title">
            <mat-icon>download</mat-icon>
            <div>
              <h2>Get Kompile</h2>
              <p>Install the CLI, browser workspace, and Coding Tools reviewer in one command.</p>
            </div>
          </div>
          <button type="button" class="dl-close" (click)="closeModal()" aria-label="Close">
            <mat-icon>close</mat-icon>
          </button>
        </div>

        <div class="dl-section">
          <div class="dl-os-tabs">
            <button type="button" [class.active]="installOs === 'unix'" (click)="installOs = 'unix'">macOS &amp; Linux</button>
            <button type="button" [class.active]="installOs === 'windows'" (click)="installOs = 'windows'">Windows (PowerShell)</button>
          </div>
          <div class="dl-cmd-box">
            <code>{{ installCommand }}</code>
            <button type="button" class="dl-copy" (click)="copy(installCommand, 'install')">
              <mat-icon>{{ copiedKey === 'install' ? 'check' : 'content_copy' }}</mat-icon>
              {{ copiedKey === 'install' ? 'Copied' : 'Copy' }}
            </button>
          </div>
        </div>

        <div class="dl-section">
          <div class="dl-sublabel">Add &amp; launch Coding Tools (:8084)</div>
          <div class="dl-cmd-box">
            <code>{{ codingToolsCommand }}</code>
            <button type="button" class="dl-copy" (click)="copy(codingToolsCommand, 'ct')">
              <mat-icon>{{ copiedKey === 'ct' ? 'check' : 'content_copy' }}</mat-icon>
              {{ copiedKey === 'ct' ? 'Copied' : 'Copy' }}
            </button>
          </div>
        </div>

        <div class="dl-footer">
          <a class="dl-link-btn primary" [href]="releasesUrl" target="_blank" rel="noopener noreferrer">
            <mat-icon>archive</mat-icon> GitHub Releases
          </a>
          <a class="dl-link-btn" [href]="repoUrl" target="_blank" rel="noopener noreferrer">
            <mat-icon class="star-icon">star</mat-icon> Star on GitHub
          </a>
          <a class="dl-link-btn" [href]="docsUrl" target="_blank" rel="noopener noreferrer">
            <mat-icon>menu_book</mat-icon> Docs
          </a>
        </div>
      </div>
    </div>
  `,
  styles: [`
    .cta-group {
      display: inline-flex;
      align-items: center;
      gap: 8px;
    }
    .cta-btn {
      display: inline-flex;
      align-items: center;
      gap: 6px;
      height: 32px;
      padding: 0 11px;
      border-radius: 999px;
      font-size: 12.5px;
      font-weight: 600;
      text-decoration: none;
      cursor: pointer;
      white-space: nowrap;
      transition: background 0.15s ease, border-color 0.15s ease, transform 0.12s ease;
    }
    .cta-btn mat-icon {
      font-size: 16px;
      width: 16px;
      height: 16px;
    }
    .github-btn {
      border: 1px solid var(--border-color, #30363d);
      background: var(--bg-surface, #161b22);
      color: var(--text-primary, #e6edf3);
    }
    .github-btn:hover {
      border-color: #e3b341;
      background: rgba(227, 179, 65, 0.1);
    }
    .gh-mark {
      width: 15px;
      height: 15px;
      flex-shrink: 0;
    }
    .star-icon {
      color: #e3b341;
    }
    .star-count {
      padding: 1px 6px;
      border-radius: 999px;
      background: rgba(139, 148, 158, 0.2);
      font-family: var(--font-family-monospace, monospace);
      font-size: 11px;
    }
    .download-btn {
      border: 1px solid #2ea043;
      background: #238636;
      color: #fff;
    }
    .download-btn:hover {
      background: #2ea043;
    }
    @media (max-width: 640px) {
      .cta-label {
        display: none;
      }
      .cta-btn {
        padding: 0 8px;
      }
    }

    .dl-backdrop {
      position: fixed;
      inset: 0;
      z-index: 1200;
      background: rgba(0, 0, 0, 0.58);
      display: flex;
      align-items: center;
      justify-content: center;
      padding: 16px;
    }
    .dl-modal {
      width: 100%;
      max-width: 560px;
      border-radius: 12px;
      border: 1px solid var(--border-color, #30363d);
      background: var(--bg-surface, #161b22);
      color: var(--text-primary, #e6edf3);
      box-shadow: 0 18px 48px rgba(0, 0, 0, 0.45);
      padding: 18px 20px;
      display: flex;
      flex-direction: column;
      gap: 14px;
    }
    .dl-header {
      display: flex;
      align-items: flex-start;
      justify-content: space-between;
      gap: 12px;
    }
    .dl-title {
      display: flex;
      align-items: flex-start;
      gap: 10px;
    }
    .dl-title > mat-icon {
      color: #3fb950;
      margin-top: 2px;
    }
    .dl-title h2 {
      margin: 0;
      font-size: 17px;
      font-weight: 700;
    }
    .dl-title p {
      margin: 3px 0 0;
      font-size: 12.5px;
      color: var(--text-secondary, #8b949e);
    }
    .dl-close {
      border: none;
      background: transparent;
      color: var(--text-secondary, #8b949e);
      cursor: pointer;
      padding: 2px;
      display: inline-flex;
    }
    .dl-close:hover {
      color: var(--text-primary, #e6edf3);
    }
    .dl-section {
      display: flex;
      flex-direction: column;
      gap: 6px;
    }
    .dl-os-tabs {
      display: inline-flex;
      gap: 4px;
    }
    .dl-os-tabs button {
      padding: 4px 10px;
      border-radius: 6px;
      border: 1px solid var(--border-color, #30363d);
      background: transparent;
      color: var(--text-secondary, #8b949e);
      font-size: 12px;
      font-weight: 600;
      cursor: pointer;
    }
    .dl-os-tabs button.active {
      border-color: var(--color-primary, #58a6ff);
      background: rgba(88, 166, 255, 0.14);
      color: var(--text-primary, #e6edf3);
    }
    .dl-sublabel {
      font-size: 12px;
      font-weight: 600;
      color: var(--text-secondary, #8b949e);
    }
    .dl-cmd-box {
      display: flex;
      align-items: center;
      gap: 8px;
      padding: 9px 10px;
      border-radius: 8px;
      border: 1px solid var(--border-color, #30363d);
      background: var(--bg-body, #0d1117);
    }
    .dl-cmd-box code {
      flex: 1;
      min-width: 0;
      overflow-x: auto;
      font-family: var(--font-family-monospace, monospace);
      font-size: 12px;
      white-space: nowrap;
      color: var(--text-primary, #e6edf3);
    }
    .dl-copy {
      display: inline-flex;
      align-items: center;
      gap: 4px;
      padding: 4px 9px;
      border-radius: 6px;
      border: 1px solid var(--border-color, #30363d);
      background: var(--bg-surface, #161b22);
      color: var(--text-primary, #e6edf3);
      font-size: 11.5px;
      font-weight: 600;
      cursor: pointer;
      flex-shrink: 0;
    }
    .dl-copy mat-icon {
      font-size: 14px;
      width: 14px;
      height: 14px;
    }
    .dl-footer {
      display: flex;
      flex-wrap: wrap;
      gap: 8px;
      padding-top: 4px;
    }
    .dl-link-btn {
      display: inline-flex;
      align-items: center;
      gap: 5px;
      padding: 7px 12px;
      border-radius: 7px;
      border: 1px solid var(--border-color, #30363d);
      background: var(--bg-body, #0d1117);
      color: var(--text-primary, #e6edf3);
      text-decoration: none;
      font-size: 12.5px;
      font-weight: 600;
    }
    .dl-link-btn.primary {
      background: #238636;
      border-color: #2ea043;
      color: #fff;
    }
    .dl-link-btn mat-icon {
      font-size: 16px;
      width: 16px;
      height: 16px;
    }
  `]
})
export class CommunityCtaComponent implements OnInit {
  readonly repoUrl = REPO_URL;
  readonly releasesUrl = RELEASES_URL;
  readonly docsUrl = DOCS_URL;
  readonly codingToolsCommand = 'kompile install coding-tools && kompile web --app coding-tools';

  starCount: number | null = null;
  modalOpen = false;
  installOs: 'unix' | 'windows' = 'unix';
  copiedKey: string | null = null;

  get installCommand(): string {
    return this.installOs === 'windows'
      ? 'irm https://raw.githubusercontent.com/GetKompile/kompile/main/install.ps1 | iex'
      : 'curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash';
  }

  ngOnInit(): void {
    if (typeof navigator !== 'undefined' && /win/i.test(navigator.platform || '')) {
      this.installOs = 'windows';
    }
    this.loadStarCount();
  }

  @HostListener('document:keydown.escape')
  onEscape(): void {
    if (this.modalOpen) {
      this.closeModal();
    }
  }

  openModal(): void {
    this.modalOpen = true;
  }

  closeModal(): void {
    this.modalOpen = false;
  }

  copy(text: string, key: string): void {
    if (typeof navigator !== 'undefined' && navigator.clipboard) {
      navigator.clipboard.writeText(text).then(() => {
        this.copiedKey = key;
        setTimeout(() => {
          if (this.copiedKey === key) this.copiedKey = null;
        }, 2000);
      }).catch(() => {});
    }
  }

  formatStars(count: number): string {
    if (count >= 1000) {
      return `${(count / 1000).toFixed(1)}k`;
    }
    return String(count);
  }

  private loadStarCount(): void {
    try {
      const cachedRaw = sessionStorage.getItem(STAR_CACHE_KEY);
      if (cachedRaw) {
        const cached = JSON.parse(cachedRaw) as { count: number; ts: number };
        if (typeof cached.count === 'number' && Date.now() - cached.ts < STAR_CACHE_TTL_MS) {
          this.starCount = cached.count;
          return;
        }
      }
    } catch {
      // Ignore storage errors
    }

    if (typeof fetch === 'undefined') return;
    fetch('https://api.github.com/repos/GetKompile/kompile', {
      headers: { Accept: 'application/vnd.github+json' }
    })
      .then(res => (res.ok ? res.json() : null))
      .then((data: { stargazers_count?: number } | null) => {
        if (data && typeof data.stargazers_count === 'number') {
          this.starCount = data.stargazers_count;
          try {
            sessionStorage.setItem(STAR_CACHE_KEY, JSON.stringify({ count: this.starCount, ts: Date.now() }));
          } catch {
            // Ignore
          }
        }
      })
      .catch(() => {
        // Offline or rate-limited — omit count gracefully
      });
  }
}

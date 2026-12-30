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
import { Component, EventEmitter, Input, OnInit, Optional, Output } from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { MatIconModule } from '@angular/material/icon';
import { DesktopBridgeService } from '@shared/services/desktop-bridge.service';

export type WebGpuBypassMethod = 'browser-flag' | 'localhost-tunnel' | 'https-gateway';
export type DetectedBrowserFamily =
  | 'chrome'
  | 'edge'
  | 'brave'
  | 'opera'
  | 'vivaldi'
  | 'firefox'
  | 'safari'
  | 'other';
export type DetectedOsFamily = 'windows' | 'macos' | 'linux' | 'android' | 'ios' | 'other';

export interface DetectedBrowserProfile {
  family: DetectedBrowserFamily;
  displayName: string;
  os: DetectedOsFamily;
  osLabel: string;
  isMobile: boolean;
  supportsInsecureOriginFlag: boolean;
  flagsUrl: string | null;
  recommendedMethod: WebGpuBypassMethod;
  summary: string;
}

@Component({
  selector: 'app-webgpu-setup-guide',
  standalone: true,
  imports: [CommonModule, MatButtonModule, MatIconModule],
  template: `
    <div class="wgpu-guide"
         [class.wgpu-guide-compact]="compact"
         [class.wgpu-guide-collapsed]="!isExpanded"
         data-testid="webgpu-setup-guide">
      <div class="wgpu-guide-header">
        <button *ngIf="collapsible"
                type="button"
                class="wgpu-toggle-header"
                [attr.aria-expanded]="isExpanded"
                (click)="toggleExpanded()"
                data-testid="webgpu-guide-toggle-btn">
          <mat-icon class="wgpu-chevron">{{ isExpanded ? 'expand_more' : 'chevron_right' }}</mat-icon>
          <mat-icon class="wgpu-guide-icon">memory</mat-icon>
          <span class="wgpu-title-wrap">
            <span class="wgpu-title-row">
              <strong>Enable Browser WebGPU</strong>
              <span class="wgpu-browser-badge" data-testid="webgpu-detected-browser">
                {{ profile.displayName }}<ng-container *ngIf="profile.osLabel"> · {{ profile.osLabel }}</ng-container>
              </span>
              <span *ngIf="!isExpanded" class="wgpu-collapsed-hint">Show setup steps</span>
            </span>
            <span *ngIf="isExpanded" class="wgpu-guide-sub" data-testid="webgpu-profile-summary">
              {{ profile.summary }}
            </span>
          </span>
        </button>

        <div *ngIf="!collapsible" class="wgpu-guide-title">
          <mat-icon class="wgpu-guide-icon">memory</mat-icon>
          <div>
            <div class="wgpu-title-row">
              <strong>Enable Browser WebGPU on {{ currentOrigin }}</strong>
              <span class="wgpu-browser-badge" data-testid="webgpu-detected-browser">
                {{ profile.displayName }}<ng-container *ngIf="profile.osLabel"> · {{ profile.osLabel }}</ng-container>
              </span>
            </div>
            <div class="wgpu-guide-sub" data-testid="webgpu-profile-summary">
              {{ profile.summary }}
            </div>
          </div>
        </div>

        <div class="wgpu-guide-header-actions">
          <button *ngIf="showDesktopExternalBrowserButton" mat-stroked-button type="button" class="wgpu-small-btn"
                  (click)="openInSystemBrowser()" data-testid="webgpu-open-system-browser-btn">
            <mat-icon>open_in_new</mat-icon> Open in Browser
          </button>
          <button *ngIf="showRetry" mat-stroked-button type="button" class="wgpu-small-btn"
                  (click)="retry.emit()" data-testid="webgpu-guide-retry-btn">
            <mat-icon>refresh</mat-icon> Re-check
          </button>
          <button *ngIf="dismissible" mat-icon-button type="button" aria-label="Close WebGPU setup guide"
                  (click)="dismissed.emit()" data-testid="webgpu-guide-close-btn">
            <mat-icon>close</mat-icon>
          </button>
        </div>
      </div>

      <div *ngIf="isExpanded" class="wgpu-body" data-testid="webgpu-guide-body">
        <div class="wgpu-tabs" role="tablist" aria-label="WebGPU bypass methods">
          <button *ngFor="let tab of orderedTabs"
                  type="button"
                  role="tab"
                  class="wgpu-tab"
                  [class.active]="activeMethod === tab.id"
                  [attr.aria-selected]="activeMethod === tab.id"
                  (click)="activeMethod = tab.id"
                  [attr.data-testid]="'webgpu-tab-' + tab.id">
            {{ tab.label }}
            <span *ngIf="tab.recommended" class="wgpu-rec-pill" data-testid="webgpu-recommended-pill">Recommended</span>
          </button>
        </div>

        <!-- Option 1: Chromium insecure-origin flag -->
        <div *ngIf="activeMethod === 'browser-flag'" class="wgpu-panel" data-testid="webgpu-panel-browser-flag">
          <div *ngIf="!profile.supportsInsecureOriginFlag" class="wgpu-note" data-testid="webgpu-flag-unsupported-note">
            <strong>{{ profile.displayName }}</strong><ng-container *ngIf="profile.os === 'ios'"> on iOS</ng-container>
            does not offer an insecure-origin HTTP bypass flag.
            Use <strong>{{ profile.recommendedMethod === 'https-gateway' ? 'HTTPS Gateway' : 'Localhost Tunnel' }}</strong> instead.
          </div>
          <ol *ngIf="profile.supportsInsecureOriginFlag" class="wgpu-steps">
            <li>
              Open a new <strong>{{ profile.displayName }}</strong> tab and paste this flags URL:
              <div class="wgpu-copy-row">
                <code data-testid="webgpu-flags-url">{{ chromiumFlagsUrl }}</code>
                <button type="button" class="wgpu-copy-btn" (click)="copy(chromiumFlagsUrl, 'flags')"
                        data-testid="webgpu-copy-flags-btn">
                  {{ copiedKey === 'flags' ? 'Copied' : 'Copy' }}
                </button>
              </div>
            </li>
            <li>
              Change the dropdown from <strong>Default</strong> to <strong>Enabled</strong>.
            </li>
            <li>
              Paste this exact origin into the text box below the flag:
              <div class="wgpu-copy-row">
                <code data-testid="webgpu-origin-value">{{ currentOrigin }}</code>
                <button type="button" class="wgpu-copy-btn" (click)="copy(currentOrigin, 'origin')"
                        data-testid="webgpu-copy-origin-btn">
                  {{ copiedKey === 'origin' ? 'Copied' : 'Copy' }}
                </button>
              </div>
            </li>
            <li>
              Click <strong>Relaunch</strong> at the bottom of {{ profile.displayName }}. When this tab reloads, WebGPU is unlocked directly on <code>{{ currentOrigin }}</code> with zero certificates.
            </li>
          </ol>
          <div *ngIf="profile.supportsInsecureOriginFlag && !profile.isMobile" class="wgpu-alt">
            <span>Prefer CLI? Apply the {{ profile.displayName }} policy automatically once:</span>
            <div class="wgpu-copy-row">
              <code data-testid="webgpu-trust-cmd">{{ trustBrowserCommand }}</code>
              <button type="button" class="wgpu-copy-btn" (click)="copy(trustBrowserCommand, 'trust')"
                      data-testid="webgpu-copy-trust-btn">
                {{ copiedKey === 'trust' ? 'Copied' : 'Copy' }}
              </button>
            </div>
          </div>
          <div *ngIf="profile.supportsInsecureOriginFlag && profile.os === 'linux'" class="wgpu-note" data-testid="webgpu-linux-vulkan-hint">
            Linux note: if <code>navigator.gpu</code> is still disabled after relaunch, also enable
            <code>{{ linuxVulkanFlagsUrl }}</code> and <code>{{ linuxUnsafeWebGpuFlagsUrl }}</code>.
          </div>
        </div>

        <!-- Option 2: Zero-cert localhost proxy / SSH tunnel -->
        <div *ngIf="activeMethod === 'localhost-tunnel'" class="wgpu-panel" data-testid="webgpu-panel-localhost-tunnel">
          <div class="wgpu-note">
            <ng-container *ngIf="profile.isMobile; else desktopLocalhostNote">
              Mobile devices cannot run a local terminal tunnel directly — use <strong>HTTPS Gateway</strong> for {{ profile.displayName }} on {{ profile.osLabel || 'mobile' }}.
            </ng-container>
            <ng-template #desktopLocalhostNote>
              <strong>{{ profile.displayName }}</strong> automatically treats <code>http://localhost</code> as a Secure Context with full WebGPU and OPFS — no certificates or browser flags needed.
            </ng-template>
          </div>
          <ol *ngIf="!profile.isMobile" class="wgpu-steps">
            <li>
              <strong>With Kompile CLI</strong> on this {{ profile.osLabel || 'machine' }} ({{ terminalName }}), run:
              <div class="wgpu-copy-row">
                <code data-testid="webgpu-connect-cmd">{{ connectCommand }}</code>
                <button type="button" class="wgpu-copy-btn" (click)="copy(connectCommand, 'connect')"
                        data-testid="webgpu-copy-connect-btn">
                  {{ copiedKey === 'connect' ? 'Copied' : 'Copy' }}
                </button>
              </div>
            </li>
            <li>
              <strong>Or with plain SSH</strong> (no Kompile install needed on this client), run in {{ terminalName }}:
              <div class="wgpu-copy-row">
                <code data-testid="webgpu-ssh-cmd">{{ sshTunnelCommand }}</code>
                <button type="button" class="wgpu-copy-btn" (click)="copy(sshTunnelCommand, 'ssh')"
                        data-testid="webgpu-copy-ssh-btn">
                  {{ copiedKey === 'ssh' ? 'Copied' : 'Copy' }}
                </button>
              </div>
              Then open <code>http://localhost:18081</code> in {{ profile.displayName }}.
            </li>
          </ol>
        </div>

        <!-- Option 3: HTTPS reverse proxy / gateway -->
        <div *ngIf="activeMethod === 'https-gateway'" class="wgpu-panel" data-testid="webgpu-panel-https-gateway">
          <div class="wgpu-note">
            For zero client setup on <strong>{{ profile.displayName }}</strong><ng-container *ngIf="profile.osLabel"> ({{ profile.osLabel }})</ng-container>, laptops, phones, and VPNs, place Kompile behind any HTTPS gateway (Cloudflare Tunnel, Caddy, Nginx, Traefik, or Tailscale Serve) forwarding to <code>http://127.0.0.1:{{ currentPort }}</code>.
          </div>
          <ol class="wgpu-steps">
            <li>
              Point your HTTPS gateway to <code>http://127.0.0.1:{{ currentPort }}</code>. Kompile honors standard <code>X-Forwarded-Proto</code> and <code>X-Forwarded-Host</code> headers automatically.
            </li>
            <li>
              Optional: save a secret in <code>~/.kompile/certs/web-gateway.token</code> (or set <code>KOMPILE_WEB_GATEWAY_TOKEN</code>) to require sign-in for tunneled requests while keeping direct LAN access prompt-free.
            </li>
            <li>
              Open your <code>https://&lt;your-domain&gt;</code> URL in {{ profile.displayName }} — WebGPU unlocks automatically with zero flags or certificates.
            </li>
          </ol>
        </div>
      </div>
    </div>
  `,
  styles: [`
    .wgpu-guide {
      border: 1px solid rgba(128, 128, 128, 0.28);
      border-radius: 10px;
      padding: 12px 14px;
      background: rgba(128, 128, 128, 0.06);
      display: flex;
      flex-direction: column;
      gap: 10px;
      font-size: 13px;
      line-height: 1.45;
      width: 100%;
      box-sizing: border-box;
    }
    .wgpu-guide-compact {
      margin-top: 6px;
      padding: 8px 10px;
      font-size: 12.5px;
    }
    .wgpu-guide-collapsed {
      padding-top: 6px;
      padding-bottom: 6px;
      gap: 0;
    }
    .wgpu-guide-header {
      display: flex;
      align-items: center;
      justify-content: space-between;
      gap: 8px;
      flex-wrap: wrap;
    }
    .wgpu-toggle-header {
      display: flex;
      align-items: flex-start;
      gap: 6px;
      flex: 1 1 200px;
      min-width: 0;
      border: 0;
      background: transparent;
      color: inherit;
      padding: 2px 0;
      text-align: left;
      cursor: pointer;
      font: inherit;
    }
    .wgpu-toggle-header:hover .wgpu-collapsed-hint {
      text-decoration: underline;
    }
    .wgpu-chevron {
      font-size: 18px;
      width: 18px;
      height: 18px;
      flex: 0 0 auto;
      margin-top: 1px;
      opacity: 0.8;
    }
    .wgpu-title-wrap {
      display: flex;
      flex-direction: column;
      min-width: 0;
      flex: 1 1 auto;
    }
    .wgpu-collapsed-hint {
      font-size: 11.5px;
      opacity: 0.75;
    }
    .wgpu-body {
      display: flex;
      flex-direction: column;
      gap: 10px;
      min-width: 0;
    }
    .wgpu-guide-compact .wgpu-body {
      max-height: 45vh;
      overflow-y: auto;
      padding-right: 2px;
    }
    .wgpu-guide-title {
      display: flex;
      align-items: flex-start;
      gap: 8px;
      flex: 1 1 260px;
    }
    .wgpu-title-row {
      display: flex;
      align-items: center;
      gap: 8px;
      flex-wrap: wrap;
    }
    .wgpu-browser-badge {
      font-size: 11px;
      padding: 1px 7px;
      border-radius: 999px;
      border: 1px solid rgba(128, 128, 128, 0.35);
      opacity: 0.85;
      font-weight: 500;
    }
    .wgpu-guide-icon {
      font-size: 18px;
      width: 18px;
      height: 18px;
      margin-top: 2px;
      opacity: 0.85;
    }
    .wgpu-guide-sub {
      opacity: 0.8;
      margin-top: 2px;
    }
    .wgpu-guide-header-actions {
      display: flex;
      align-items: center;
      gap: 4px;
    }
    .wgpu-small-btn {
      line-height: 28px;
      height: 30px;
      padding: 0 10px;
      font-size: 12px;
    }
    .wgpu-tabs {
      display: flex;
      flex-wrap: wrap;
      gap: 6px;
    }
    .wgpu-tab {
      border: 1px solid rgba(128, 128, 128, 0.3);
      background: transparent;
      color: inherit;
      border-radius: 6px;
      padding: 5px 10px;
      font-size: 12px;
      cursor: pointer;
      opacity: 0.8;
      display: inline-flex;
      align-items: center;
      gap: 6px;
    }
    .wgpu-tab.active {
      opacity: 1;
      font-weight: 600;
      border-color: currentColor;
      background: rgba(128, 128, 128, 0.14);
    }
    .wgpu-rec-pill {
      font-size: 10px;
      padding: 1px 6px;
      border-radius: 999px;
      background: rgba(47, 129, 247, 0.22);
      border: 1px solid rgba(47, 129, 247, 0.5);
      font-weight: 600;
    }
    .wgpu-panel {
      display: flex;
      flex-direction: column;
      gap: 8px;
    }
    .wgpu-note {
      padding: 6px 10px;
      border-radius: 6px;
      background: rgba(128, 128, 128, 0.08);
      font-size: 12px;
    }
    .wgpu-steps {
      margin: 0;
      padding-left: 18px;
      display: flex;
      flex-direction: column;
      gap: 6px;
    }
    .wgpu-copy-row {
      display: flex;
      align-items: center;
      gap: 8px;
      margin-top: 4px;
      flex-wrap: wrap;
    }
    .wgpu-copy-row code {
      padding: 3px 8px;
      border-radius: 5px;
      background: rgba(0, 0, 0, 0.18);
      font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
      font-size: 12px;
      word-break: break-all;
    }
    .wgpu-copy-btn {
      border: 1px solid rgba(128, 128, 128, 0.35);
      background: rgba(128, 128, 128, 0.12);
      color: inherit;
      border-radius: 5px;
      padding: 3px 9px;
      font-size: 11.5px;
      cursor: pointer;
    }
    .wgpu-copy-btn:hover {
      background: rgba(128, 128, 128, 0.22);
    }
    .wgpu-alt {
      padding-top: 6px;
      border-top: 1px dashed rgba(128, 128, 128, 0.25);
      font-size: 12px;
      opacity: 0.9;
    }
    @media (max-width: 640px) {
      .wgpu-guide {
        padding: 8px 10px;
        font-size: 12px;
      }
      .wgpu-tabs {
        flex-wrap: nowrap;
        overflow-x: auto;
        -webkit-overflow-scrolling: touch;
        padding-bottom: 2px;
      }
      .wgpu-tab {
        white-space: nowrap;
        flex: 0 0 auto;
      }
      .wgpu-copy-row code {
        overflow-wrap: anywhere;
        font-size: 11px;
      }
      .wgpu-guide-compact .wgpu-body {
        max-height: 38vh;
      }
    }
  `]
})
export class WebGpuSetupGuideComponent implements OnInit {
  @Input() originOverride?: string;
  @Input() hostOverride?: string;
  @Input() userAgentOverride?: string;
  @Input() isBraveOverride?: boolean;
  @Input() compact = false;
  @Input() collapsible = true;
  @Input() expanded?: boolean;
  @Input() dismissible = false;
  @Input() showRetry = false;

  @Output() retry = new EventEmitter<void>();
  @Output() dismissed = new EventEmitter<void>();

  profile: DetectedBrowserProfile = detectBrowserProfile('');
  activeMethod: WebGpuBypassMethod = 'browser-flag';
  isExpanded = false;
  copiedKey: string | null = null;
  private copiedTimer: ReturnType<typeof setTimeout> | null = null;

  constructor(@Optional() private desktopBridge?: DesktopBridgeService) {}

  get showDesktopExternalBrowserButton(): boolean {
    return this.desktopBridge?.shell === 'tauri';
  }

  openInSystemBrowser(): void {
    const targetUrl = typeof window !== 'undefined' && window.location?.href
      ? window.location.href
      : this.currentOrigin;
    void this.desktopBridge?.openExternal(targetUrl);
  }

  ngOnInit(): void {
    const nav = typeof navigator !== 'undefined' ? (navigator as NavigatorWithBrowserHints) : undefined;
    const ua = this.userAgentOverride !== undefined ? this.userAgentOverride : (nav?.userAgent || '');
    const isBrave = this.isBraveOverride !== undefined
      ? this.isBraveOverride
      : detectBraveBrowser(nav);
    const brands = this.userAgentOverride !== undefined ? [] : extractBrandNames(nav);
    this.profile = detectBrowserProfile(ua, { isBrave, brands });
    this.activeMethod = this.profile.recommendedMethod;
    if (!this.collapsible) {
      this.isExpanded = true;
    } else if (this.expanded !== undefined) {
      this.isExpanded = this.expanded;
    } else {
      // Collapse by default inside compact chat docks and narrow/mobile viewports so
      // instructions never crowd the composer or small windows.
      const narrowViewport = typeof window !== 'undefined' && typeof window.innerWidth === 'number' && window.innerWidth < 768;
      this.isExpanded = !this.compact && !narrowViewport;
    }
  }

  toggleExpanded(): void {
    if (!this.collapsible) {
      return;
    }
    this.isExpanded = !this.isExpanded;
  }

  get orderedTabs(): Array<{ id: WebGpuBypassMethod; label: string; recommended: boolean }> {
    const all: Array<{ id: WebGpuBypassMethod; label: string; recommended: boolean }> = [];
    if (this.profile.supportsInsecureOriginFlag) {
      all.push({
        id: 'browser-flag',
        label: `${this.profile.displayName} Flag (15s)`,
        recommended: this.profile.recommendedMethod === 'browser-flag'
      });
    }
    if (!this.profile.isMobile) {
      all.push({
        id: 'localhost-tunnel',
        label: 'Localhost Tunnel (Zero Flags)',
        recommended: this.profile.recommendedMethod === 'localhost-tunnel'
      });
    }
    all.push({
      id: 'https-gateway',
      label: 'HTTPS Gateway',
      recommended: this.profile.recommendedMethod === 'https-gateway'
    });
    if (!this.profile.supportsInsecureOriginFlag && !this.profile.isMobile) {
      all.push({
        id: 'browser-flag',
        label: 'Chromium Flag',
        recommended: false
      });
    }
    return all.sort((a, b) => Number(b.recommended) - Number(a.recommended));
  }

  get currentOrigin(): string {
    if (this.originOverride) {
      return this.originOverride;
    }
    return typeof window !== 'undefined' && window.location && window.location.origin
      ? window.location.origin
      : '';
  }

  get currentHost(): string {
    if (this.hostOverride) {
      return this.hostOverride;
    }
    if (typeof window !== 'undefined' && window.location && window.location.host) {
      return window.location.host;
    }
    try {
      return this.currentOrigin ? new URL(this.currentOrigin).host : '';
    } catch {
      return '';
    }
  }

  get currentHostname(): string {
    const host = this.currentHost;
    if (!host) {
      return '<server-host>';
    }
    if (host.startsWith('[')) {
      const end = host.indexOf(']');
      return end > 0 ? host.slice(1, end) : host;
    }
    const colon = host.lastIndexOf(':');
    return colon > 0 ? host.slice(0, colon) : host;
  }

  get currentPort(): string {
    if (typeof window !== 'undefined' && window.location && window.location.port) {
      return window.location.port;
    }
    const host = this.currentHost;
    const colon = host.lastIndexOf(':');
    if (colon > 0 && !host.endsWith(']')) {
      return host.slice(colon + 1);
    }
    return '8081';
  }

  get terminalName(): string {
    if (this.profile.os === 'windows') {
      return 'PowerShell or Terminal';
    }
    return 'Terminal';
  }

  get chromiumFlagsUrl(): string {
    return this.profile.flagsUrl || 'chrome://flags/#unsafely-treat-insecure-origin-as-secure';
  }

  get linuxVulkanFlagsUrl(): string {
    const base = this.chromiumFlagsUrl.split('#')[0];
    return `${base}#enable-vulkan`;
  }

  get linuxUnsafeWebGpuFlagsUrl(): string {
    const base = this.chromiumFlagsUrl.split('#')[0];
    return `${base}#enable-unsafe-webgpu`;
  }

  get trustBrowserCommand(): string {
    return `kompile web trust-browser ${this.currentOrigin || '<origin>'}`;
  }

  get connectCommand(): string {
    return `kompile web connect ${this.currentHost || '<host:port>'}`;
  }

  get sshTunnelCommand(): string {
    return `ssh -L 18081:127.0.0.1:${this.currentPort} <user>@${this.currentHostname}`;
  }

  copy(text: string, key: string): void {
    if (!text) {
      return;
    }
    const markCopied = () => {
      this.copiedKey = key;
      if (this.copiedTimer) {
        clearTimeout(this.copiedTimer);
      }
      this.copiedTimer = setTimeout(() => {
        if (this.copiedKey === key) {
          this.copiedKey = null;
        }
      }, 2000);
    };

    if (typeof navigator !== 'undefined' && navigator.clipboard && typeof navigator.clipboard.writeText === 'function') {
      navigator.clipboard.writeText(text).then(markCopied).catch(() => {
        if (fallbackExecCommandCopy(text)) {
          markCopied();
        }
      });
      return;
    }
    if (fallbackExecCommandCopy(text)) {
      markCopied();
    }
  }
}

interface NavigatorWithBrowserHints extends Navigator {
  brave?: { isBrave?: () => Promise<boolean> };
  userAgentData?: { brands?: Array<{ brand: string; version?: string }> };
}

function detectBraveBrowser(nav?: NavigatorWithBrowserHints): boolean {
  if (!nav) {
    return false;
  }
  if (typeof nav.brave !== 'undefined' && nav.brave !== null) {
    return true;
  }
  const brands = extractBrandNames(nav);
  return brands.some((b) => b.includes('brave'));
}

function extractBrandNames(nav?: NavigatorWithBrowserHints): string[] {
  const list = nav?.userAgentData?.brands;
  if (!Array.isArray(list)) {
    return [];
  }
  return list.map((entry) => String(entry?.brand || '').toLowerCase()).filter(Boolean);
}

export function detectOsFamily(ua: string): DetectedOsFamily {
  const lower = (ua || '').toLowerCase();
  if (/iphone|ipad|ipod/.test(lower)) {
    return 'ios';
  }
  if (lower.includes('android')) {
    return 'android';
  }
  if (lower.includes('windows')) {
    return 'windows';
  }
  if (lower.includes('mac os x') || lower.includes('macintosh')) {
    return 'macos';
  }
  if (lower.includes('linux') || lower.includes('x11') || lower.includes('cros')) {
    return 'linux';
  }
  return 'other';
}

export function detectBrowserFamily(
  ua: string,
  hints?: { isBrave?: boolean; brands?: string[] }
): DetectedBrowserFamily {
  const lower = (ua || '').toLowerCase();
  const brands = (hints?.brands || []).map((b) => b.toLowerCase());
  if (hints?.isBrave || lower.includes('brave') || brands.some((b) => b.includes('brave'))) {
    return 'brave';
  }
  if (lower.includes('edg/') || lower.includes('edga/') || lower.includes('edgios/') || brands.some((b) => b.includes('edge'))) {
    return 'edge';
  }
  if (lower.includes('opr/') || lower.includes('opera') || brands.some((b) => b.includes('opera'))) {
    return 'opera';
  }
  if (lower.includes('vivaldi/') || brands.some((b) => b.includes('vivaldi'))) {
    return 'vivaldi';
  }
  if (lower.includes('firefox/') || lower.includes('fxios/')) {
    return 'firefox';
  }
  if (lower.includes('chrome/') || lower.includes('chromium/') || lower.includes('crios/') || brands.some((b) => b.includes('chrom'))) {
    return 'chrome';
  }
  if (lower.includes('safari/')) {
    return 'safari';
  }
  return 'other';
}

export function detectBrowserProfile(
  ua: string,
  hints?: { isBrave?: boolean; brands?: string[] }
): DetectedBrowserProfile {
  const os = detectOsFamily(ua);
  const family = detectBrowserFamily(ua, hints);
  const isMobile = os === 'ios' || os === 'android';

  const osLabelMap: Record<DetectedOsFamily, string> = {
    windows: 'Windows',
    macos: 'macOS',
    linux: 'Linux',
    android: 'Android',
    ios: 'iOS',
    other: ''
  };
  const displayNameMap: Record<DetectedBrowserFamily, string> = {
    chrome: 'Chrome',
    edge: 'Edge',
    brave: 'Brave',
    opera: 'Opera',
    vivaldi: 'Vivaldi',
    firefox: 'Firefox',
    safari: 'Safari',
    other: 'your browser'
  };
  const flagsSchemeMap: Partial<Record<DetectedBrowserFamily, string>> = {
    chrome: 'chrome',
    edge: 'edge',
    brave: 'brave',
    opera: 'opera',
    vivaldi: 'vivaldi'
  };

  const displayName = displayNameMap[family];
  const osLabel = osLabelMap[os];
  const flagsScheme = os === 'ios' ? undefined : flagsSchemeMap[family];
  const supportsInsecureOriginFlag = Boolean(flagsScheme);
  const flagsUrl = flagsScheme ? `${flagsScheme}://flags/#unsafely-treat-insecure-origin-as-secure` : null;

  let recommendedMethod: WebGpuBypassMethod;
  let summary: string;
  if (os === 'ios') {
    recommendedMethod = 'https-gateway';
    summary = `iOS browsers (${displayName}) require a real HTTPS URL to expose WebGPU. Open Kompile through your HTTPS gateway.`;
  } else if (supportsInsecureOriginFlag) {
    recommendedMethod = 'browser-flag';
    summary = `${displayName} can unlock WebGPU directly on this plain-HTTP LAN URL in 15 seconds using its built-in origin flag — no certificates or HTTPS needed.`;
  } else if (family === 'firefox' || family === 'safari') {
    recommendedMethod = isMobile ? 'https-gateway' : 'localhost-tunnel';
    summary = isMobile
      ? `${displayName} on ${osLabel} requires HTTPS for WebGPU. Open Kompile through your HTTPS gateway.`
      : `${displayName} does not have a plain-HTTP LAN flag, but treats http://localhost as secure automatically. Use a 1-command localhost tunnel or an HTTPS gateway.`;
  } else {
    recommendedMethod = isMobile ? 'https-gateway' : 'localhost-tunnel';
    summary = 'Browsers unlock navigator.gpu on http://localhost, HTTPS, or an explicitly allowed origin. Pick the option that fits your setup:';
  }

  return {
    family,
    displayName,
    os,
    osLabel,
    isMobile,
    supportsInsecureOriginFlag,
    flagsUrl,
    recommendedMethod,
    summary
  };
}

function fallbackExecCommandCopy(text: string): boolean {
  if (typeof document === 'undefined' || !document.body) {
    return false;
  }
  const textarea = document.createElement('textarea');
  textarea.value = text;
  textarea.setAttribute('readonly', '');
  textarea.style.position = 'fixed';
  textarea.style.left = '-9999px';
  document.body.appendChild(textarea);
  textarea.select();
  let ok = false;
  try {
    ok = typeof document.execCommand === 'function' && document.execCommand('copy');
  } catch {
    ok = false;
  } finally {
    document.body.removeChild(textarea);
  }
  return ok;
}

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
import { Component, EventEmitter, Input, OnInit, Output } from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { MatIconModule } from '@angular/material/icon';

export type WebGpuBypassMethod = 'browser-flag' | 'localhost-tunnel' | 'https-gateway';
export type DetectedBrowserFamily = 'chrome' | 'edge' | 'brave' | 'firefox' | 'safari' | 'other';

@Component({
  selector: 'app-webgpu-setup-guide',
  standalone: true,
  imports: [CommonModule, MatButtonModule, MatIconModule],
  template: `
    <div class="wgpu-guide" [class.wgpu-guide-compact]="compact" data-testid="webgpu-setup-guide">
      <div class="wgpu-guide-header">
        <div class="wgpu-guide-title">
          <mat-icon class="wgpu-guide-icon">memory</mat-icon>
          <div>
            <strong>Enable Browser WebGPU on {{ currentOrigin }}</strong>
            <div class="wgpu-guide-sub">
              Browsers only unlock <code>navigator.gpu</code> on <code>localhost</code>, HTTPS, or an explicitly allowed origin. Pick the fastest option for your browser:
            </div>
          </div>
        </div>
        <div class="wgpu-guide-header-actions">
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

      <div class="wgpu-tabs" role="tablist" aria-label="WebGPU bypass methods">
        <button type="button" role="tab" class="wgpu-tab"
                [class.active]="activeMethod === 'browser-flag'"
                [attr.aria-selected]="activeMethod === 'browser-flag'"
                (click)="activeMethod = 'browser-flag'"
                data-testid="webgpu-tab-browser-flag">
          1. {{ chromiumLabel }} Flag (Fastest · 15s)
        </button>
        <button type="button" role="tab" class="wgpu-tab"
                [class.active]="activeMethod === 'localhost-tunnel'"
                [attr.aria-selected]="activeMethod === 'localhost-tunnel'"
                (click)="activeMethod = 'localhost-tunnel'"
                data-testid="webgpu-tab-localhost-tunnel">
          2. Localhost Tunnel (Firefox / Safari / Any)
        </button>
        <button type="button" role="tab" class="wgpu-tab"
                [class.active]="activeMethod === 'https-gateway'"
                [attr.aria-selected]="activeMethod === 'https-gateway'"
                (click)="activeMethod = 'https-gateway'"
                data-testid="webgpu-tab-https-gateway">
          3. HTTPS Gateway (Reverse Proxy)
        </button>
      </div>

      <!-- Option 1: Chromium insecure-origin flag -->
      <div *ngIf="activeMethod === 'browser-flag'" class="wgpu-panel" data-testid="webgpu-panel-browser-flag">
        <div *ngIf="browserFamily === 'firefox' || browserFamily === 'safari'" class="wgpu-note">
          You appear to be using <strong>{{ browserDisplayName }}</strong>, which does not have a per-origin HTTP bypass flag.
          Use tab <strong>2. Localhost Tunnel</strong> or <strong>3. HTTPS Gateway</strong> instead.
        </div>
        <ol class="wgpu-steps">
          <li>
            Open a new browser tab and paste this flags URL:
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
            Click <strong>Relaunch</strong> at the bottom of the browser window. When this page reloads, WebGPU is unlocked on <code>{{ currentOrigin }}</code> with zero certificates.
          </li>
        </ol>
        <div class="wgpu-alt">
          <span>Prefer CLI? Apply the browser policy automatically once:</span>
          <div class="wgpu-copy-row">
            <code data-testid="webgpu-trust-cmd">{{ trustBrowserCommand }}</code>
            <button type="button" class="wgpu-copy-btn" (click)="copy(trustBrowserCommand, 'trust')"
                    data-testid="webgpu-copy-trust-btn">
              {{ copiedKey === 'trust' ? 'Copied' : 'Copy' }}
            </button>
          </div>
        </div>
      </div>

      <!-- Option 2: Zero-cert localhost proxy / SSH tunnel -->
      <div *ngIf="activeMethod === 'localhost-tunnel'" class="wgpu-panel" data-testid="webgpu-panel-localhost-tunnel">
        <div class="wgpu-note">
          Every browser (Firefox, Chrome, Safari, Edge) automatically treats <code>http://localhost</code> as a Secure Context with full WebGPU and OPFS — no certificates or browser flags needed.
        </div>
        <ol class="wgpu-steps">
          <li>
            <strong>With Kompile CLI</strong> on this machine, run:
            <div class="wgpu-copy-row">
              <code data-testid="webgpu-connect-cmd">{{ connectCommand }}</code>
              <button type="button" class="wgpu-copy-btn" (click)="copy(connectCommand, 'connect')"
                      data-testid="webgpu-copy-connect-btn">
                {{ copiedKey === 'connect' ? 'Copied' : 'Copy' }}
              </button>
            </div>
          </li>
          <li>
            <strong>Or with plain SSH</strong> (no Kompile install needed on this machine), forward port <code>{{ currentPort }}</code>:
            <div class="wgpu-copy-row">
              <code data-testid="webgpu-ssh-cmd">{{ sshTunnelCommand }}</code>
              <button type="button" class="wgpu-copy-btn" (click)="copy(sshTunnelCommand, 'ssh')"
                      data-testid="webgpu-copy-ssh-btn">
                {{ copiedKey === 'ssh' ? 'Copied' : 'Copy' }}
              </button>
            </div>
            Then open <code>http://localhost:18081</code> in this browser.
          </li>
        </ol>
      </div>

      <!-- Option 3: HTTPS reverse proxy / gateway -->
      <div *ngIf="activeMethod === 'https-gateway'" class="wgpu-panel" data-testid="webgpu-panel-https-gateway">
        <div class="wgpu-note">
          For zero client setup across laptops, phones, and VPNs, place Kompile behind any HTTPS gateway (Cloudflare Tunnel, Caddy, Nginx, Traefik, or Tailscale Serve) forwarding to <code>http://127.0.0.1:{{ currentPort }}</code>.
        </div>
        <ol class="wgpu-steps">
          <li>
            Point your HTTPS gateway to <code>http://127.0.0.1:{{ currentPort }}</code>. Kompile honors standard <code>X-Forwarded-Proto</code> and <code>X-Forwarded-Host</code> headers automatically.
          </li>
          <li>
            Optional: save a secret in <code>~/.kompile/certs/web-gateway.token</code> (or set <code>KOMPILE_WEB_GATEWAY_TOKEN</code>) to require sign-in for tunneled requests while keeping direct LAN access prompt-free.
          </li>
          <li>
            Open your <code>https://&lt;your-domain&gt;</code> URL — WebGPU works immediately in every browser.
          </li>
        </ol>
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
      padding: 10px 12px;
      font-size: 12.5px;
    }
    .wgpu-guide-header {
      display: flex;
      align-items: flex-start;
      justify-content: space-between;
      gap: 10px;
      flex-wrap: wrap;
    }
    .wgpu-guide-title {
      display: flex;
      align-items: flex-start;
      gap: 8px;
      flex: 1 1 260px;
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
    }
    .wgpu-tab.active {
      opacity: 1;
      font-weight: 600;
      border-color: currentColor;
      background: rgba(128, 128, 128, 0.14);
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
  `]
})
export class WebGpuSetupGuideComponent implements OnInit {
  @Input() originOverride?: string;
  @Input() hostOverride?: string;
  @Input() userAgentOverride?: string;
  @Input() compact = false;
  @Input() dismissible = false;
  @Input() showRetry = false;

  @Output() retry = new EventEmitter<void>();
  @Output() dismissed = new EventEmitter<void>();

  activeMethod: WebGpuBypassMethod = 'browser-flag';
  browserFamily: DetectedBrowserFamily = 'chrome';
  copiedKey: string | null = null;
  private copiedTimer: ReturnType<typeof setTimeout> | null = null;

  ngOnInit(): void {
    this.browserFamily = detectBrowserFamily(this.effectiveUserAgent);
    this.activeMethod =
      this.browserFamily === 'firefox' || this.browserFamily === 'safari'
        ? 'localhost-tunnel'
        : 'browser-flag';
  }

  private get effectiveUserAgent(): string {
    if (this.userAgentOverride !== undefined) {
      return this.userAgentOverride;
    }
    return typeof navigator !== 'undefined' && navigator.userAgent ? navigator.userAgent : '';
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

  get chromiumLabel(): string {
    if (this.browserFamily === 'edge') {
      return 'Edge';
    }
    if (this.browserFamily === 'brave') {
      return 'Brave';
    }
    return 'Chrome';
  }

  get browserDisplayName(): string {
    switch (this.browserFamily) {
      case 'firefox':
        return 'Firefox';
      case 'safari':
        return 'Safari';
      case 'edge':
        return 'Edge';
      case 'brave':
        return 'Brave';
      case 'chrome':
        return 'Chrome';
      default:
        return 'this browser';
    }
  }

  get chromiumFlagsUrl(): string {
    const scheme =
      this.browserFamily === 'edge'
        ? 'edge'
        : this.browserFamily === 'brave'
          ? 'brave'
          : 'chrome';
    return `${scheme}://flags/#unsafely-treat-insecure-origin-as-secure`;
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

export function detectBrowserFamily(ua: string): DetectedBrowserFamily {
  const lower = (ua || '').toLowerCase();
  if (!lower) {
    return 'other';
  }
  if (lower.includes('edg/')) {
    return 'edge';
  }
  if (lower.includes('brave')) {
    return 'brave';
  }
  if (lower.includes('firefox/') || lower.includes('fxios/')) {
    return 'firefox';
  }
  if (lower.includes('chrome/') || lower.includes('chromium/') || lower.includes('crios/')) {
    return 'chrome';
  }
  if (lower.includes('safari/')) {
    return 'safari';
  }
  return 'other';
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

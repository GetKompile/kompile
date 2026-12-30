/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
import { Injectable } from '@angular/core';

export type DesktopShellKind = 'tauri' | 'electron';
export type DesktopHarnessMode = 'attached' | 'existing' | 'bundled';

export interface DesktopHarnessInfo {
  shell: DesktopShellKind;
  shellVersion: string;
  platform: string;
  mode: DesktopHarnessMode;
  url: string;
  pid?: number | null;
  kompileHome: string;
  executable?: string | null;
  attachIfRunning: boolean;
  harnessSource: 'auto' | 'existing' | 'bundled';
}

export interface DesktopPickDirectoryOptions {
  title?: string;
  defaultPath?: string;
}

export interface DesktopNotificationOptions {
  title: string;
  body: string;
  route?: string;
}

export interface KompileDesktopBridge {
  readonly shell: DesktopShellKind;
  readonly version: string;
  pickDirectory(options?: DesktopPickDirectoryOptions): Promise<string | null>;
  openExternal(url: string): Promise<void>;
  openCompanionWindow(url: string, title?: string): Promise<void>;
  notify(options: DesktopNotificationOptions): Promise<void>;
  getHarnessInfo(): Promise<DesktopHarnessInfo>;
  restartHarness(): Promise<DesktopHarnessInfo>;
}

interface WindowWithKompileDesktop extends Window {
  __KOMPILE_DESKTOP__?: KompileDesktopBridge;
}

/**
 * Optional runtime bridge to the Kompile Desktop shell (Tauri v2 or thin Electron).
 *
 * In standard browsers (`kompile chat --web`) `window.__KOMPILE_DESKTOP__` is undefined,
 * so every method gracefully falls back to browser behavior with zero overhead.
 */
@Injectable({ providedIn: 'root' })
export class DesktopBridgeService {
  private get bridge(): KompileDesktopBridge | null {
    if (typeof window === 'undefined') {
      return null;
    }
    const candidate = (window as WindowWithKompileDesktop).__KOMPILE_DESKTOP__;
    return candidate && typeof candidate === 'object' ? candidate : null;
  }

  get isDesktop(): boolean {
    return this.bridge !== null;
  }

  get shell(): DesktopShellKind | null {
    return this.bridge?.shell ?? null;
  }

  get shellVersion(): string | null {
    return this.bridge?.version ?? null;
  }

  /**
   * Opens a native OS folder picker when running inside Kompile Desktop.
   * Returns `undefined` when not running in desktop mode (caller should fall back to
   * the web host-folder dialog), or `string | null` when the native dialog was shown.
   */
  async pickDirectory(options?: DesktopPickDirectoryOptions): Promise<string | null | undefined> {
    const b = this.bridge;
    if (!b || typeof b.pickDirectory !== 'function') {
      return undefined;
    }
    return b.pickDirectory(options);
  }

  /**
   * Opens an external URL in the user's default OS browser when inside Kompile Desktop,
   * or falls back to `window.open` in a normal browser.
   */
  async openExternal(url: string): Promise<boolean> {
    const clean = (url || '').trim();
    if (!clean) {
      return false;
    }
    const b = this.bridge;
    if (b && typeof b.openExternal === 'function') {
      await b.openExternal(clean);
      return true;
    }
    if (typeof window !== 'undefined' && typeof window.open === 'function') {
      window.open(clean, '_blank', 'noopener');
      return true;
    }
    return false;
  }

  /**
   * Opens a Kompile companion app (`:8082`, `:8083`, `:8084`, `:8090`) in a dedicated
   * desktop window when running inside Kompile Desktop. Returns `false` in plain browsers
   * so callers can preserve normal anchor / `window.open` navigation.
   */
  async openCompanionWindow(url: string, title?: string): Promise<boolean> {
    const clean = (url || '').trim();
    if (!clean) {
      return false;
    }
    const b = this.bridge;
    if (b && typeof b.openCompanionWindow === 'function') {
      await b.openCompanionWindow(clean, title);
      return true;
    }
    return false;
  }

  /** Sends a native desktop notification when running inside Kompile Desktop. */
  async notify(options: DesktopNotificationOptions): Promise<boolean> {
    const b = this.bridge;
    if (!b || typeof b.notify !== 'function') {
      return false;
    }
    await b.notify(options);
    return true;
  }

  /** Queries active desktop harness attachment/spawn details, or null in plain browsers. */
  async getHarnessInfo(): Promise<DesktopHarnessInfo | null> {
    const b = this.bridge;
    if (!b || typeof b.getHarnessInfo !== 'function') {
      return null;
    }
    return b.getHarnessInfo();
  }

  /** Requests a desktop-owned harness restart, or null in plain browsers. */
  async restartHarness(): Promise<DesktopHarnessInfo | null> {
    const b = this.bridge;
    if (!b || typeof b.restartHarness !== 'function') {
      return null;
    }
    return b.restartHarness();
  }
}

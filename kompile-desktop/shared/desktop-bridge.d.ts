/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

/**
 * Shared desktop shell contract exposed on `window.__KOMPILE_DESKTOP__` by both:
 *   - `kompile-desktop/tauri` (via Tauri v2 initialization_script -> invoke)
 *   - `kompile-desktop/electron` (via contextBridge.exposeInMainWorld)
 *
 * Keep this contract intentionally tiny: the Kompile CLI + Web Harness remain the
 * sole authority for agent turns, tools, permissions, sessions, and PTYs.
 */
export type DesktopShellKind = 'tauri' | 'electron';
export type DesktopHarnessMode = 'attached' | 'existing' | 'bundled';

export interface DesktopHarnessInfo {
  shell: DesktopShellKind;
  shellVersion: string;
  platform: 'macos' | 'windows' | 'linux' | string;
  mode: DesktopHarnessMode;
  url: string;
  pid?: number | null;
  kompileHome: string;
  executable?: string | null;
  attachIfRunning: boolean;
  harnessSource: 'auto' | 'existing' | 'bundled';
}

export interface DesktopBootState {
  phase: 'starting' | 'ready' | 'error';
  status: string;
  subtitle: string;
  error?: string | null;
  kompileHome: string;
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

  /** Opens a native OS folder picker and returns the selected absolute path or null if cancelled. */
  pickDirectory(options?: DesktopPickDirectoryOptions): Promise<string | null>;

  /** Opens a URL in the user's default OS browser (docs, OAuth, or Linux WebGPU fallback). */
  openExternal(url: string): Promise<void>;

  /** Opens a Kompile companion app (:8082/:8083/:8084/:8090) in a dedicated desktop window. */
  openCompanionWindow(url: string, title?: string): Promise<void>;

  /** Sends a native OS notification; clicking focuses the app and optionally navigates to `route`. */
  notify(options: DesktopNotificationOptions): Promise<void>;

  /** Returns active harness connection details (attached vs existing vs bundled). */
  getHarnessInfo(): Promise<DesktopHarnessInfo>;

  /** Restarts a desktop-owned harness process (or reconnects if attached externally). */
  restartHarness(): Promise<DesktopHarnessInfo>;

  /** Returns the current startup/splash state so splash.html never misses fast boot errors. */
  getBootState?(): Promise<DesktopBootState>;

  /** Points the desktop shell at an existing `.kompile` directory, persists it, and reconnects. */
  setKompileHome?(dir: string): Promise<DesktopHarnessInfo>;
}

declare global {
  interface Window {
    __KOMPILE_DESKTOP__?: KompileDesktopBridge;
  }
}

export {};

/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

import {
  app,
  BrowserWindow,
  dialog,
  globalShortcut,
  ipcMain,
  Menu,
  nativeImage,
  nativeTheme,
  Notification,
  shell,
  Tray
} from 'electron';
import * as fs from 'node:fs';
import * as path from 'node:path';
import {
  defaultKompileHome,
  DesktopConfig,
  HarnessStatus,
  loadDesktopConfig,
  ManagedHarness,
  resolveKompileHome,
  saveKompileHomeOverride
} from './harness';

// Enable WebGPU reliably across Linux (Vulkan), macOS (Metal), and Windows (D3D12).
app.commandLine.appendSwitch('enable-unsafe-webgpu');
if (process.platform === 'linux') {
  app.commandLine.appendSwitch('enable-features', 'Vulkan,UseSkiaRenderer');
}

const SHELL_VERSION = app.getVersion() || '0.1.0';
process.env.KOMPILE_DESKTOP_VERSION = SHELL_VERSION;
app.setName('Kompile');
nativeTheme.themeSource = 'dark';

const args = process.argv.slice(app.isPackaged ? 1 : 2);
let kompileHome = resolveKompileHome(args);
let config: DesktopConfig = loadDesktopConfig(kompileHome, args);

interface BootState {
  phase: 'starting' | 'ready' | 'error';
  status: string;
  subtitle: string;
  error: string | null;
  kompileHome: string;
}

let bootState: BootState = {
  phase: 'starting',
  status: 'Checking for a running Kompile Web Harness…',
  subtitle: 'Thin Chromium Shell (WebGPU Enabled)',
  error: null,
  kompileHome
};

let mainWindow: BrowserWindow | null = null;
let tray: Tray | null = null;
let managedHarness: ManagedHarness | null = null;
let isQuitting = false;

function resolveResourcePath(...segments: string[]): string {
  if (app.isPackaged) {
    return path.join(process.resourcesPath, ...segments);
  }
  if (segments[0] === 'shared') {
    return path.join(__dirname, '..', '..', ...segments);
  }
  if (segments[0] === 'harness') {
    return path.join(__dirname, '..', 'resources', ...segments);
  }
  return path.join(__dirname, '..', ...segments);
}

function bundledHarnessDir(): string | null {
  const candidate = resolveResourcePath('harness');
  return fs.existsSync(candidate) ? candidate : null;
}

function focusMainWindow(): void {
  if (!mainWindow || mainWindow.isDestroyed()) return;
  if (mainWindow.isMinimized()) mainWindow.restore();
  mainWindow.show();
  mainWindow.focus();
}

function routeDeepLink(rawUrl: string): void {
  if (!rawUrl.startsWith('kompile://')) return;
  const hashRoute = '/' + rawUrl.slice('kompile://'.length).replace(/^\/+/, '');
  if (mainWindow && !mainWindow.isDestroyed()) {
    void mainWindow.webContents.executeJavaScript(
      `window.location.hash = '#' + ${JSON.stringify(hashRoute)};`
    );
    focusMainWindow();
  }
}

function isLocalUrl(rawUrl: string): boolean {
  try {
    const parsed = new URL(rawUrl);
    return (
      (parsed.protocol === 'http:' || parsed.protocol === 'https:') &&
      (parsed.hostname === '127.0.0.1' ||
        parsed.hostname === 'localhost' ||
        parsed.hostname === '::1')
    );
  } catch {
    return false;
  }
}

function createWindow(url: string, title = 'Kompile', isMain = false): BrowserWindow {
  const win = new BrowserWindow({
    width: isMain ? 1360 : 1240,
    height: isMain ? 880 : 820,
    minWidth: 900,
    minHeight: 620,
    title,
    autoHideMenuBar: true,
    backgroundColor: '#0d1117',
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: true
    }
  });

  // External non-loopback links always open in the user's OS browser.
  win.webContents.setWindowOpenHandler(({ url: targetUrl }) => {
    if (isLocalUrl(targetUrl)) {
      createWindow(targetUrl, 'Kompile Companion', false);
    } else if (targetUrl.startsWith('http://') || targetUrl.startsWith('https://')) {
      void shell.openExternal(targetUrl);
    }
    return { action: 'deny' };
  });

  if (url.startsWith('file://') || url.startsWith('http://') || url.startsWith('https://')) {
    void win.loadURL(url);
  } else {
    void win.loadFile(url);
  }
  return win;
}

function pushSplashState(): void {
  if (!mainWindow || mainWindow.isDestroyed()) return;
  if (bootState.phase === 'error') {
    void mainWindow.webContents
      .executeJavaScript(
        `window.__KOMPILE_SPLASH__?.setError(${JSON.stringify(bootState.error || 'Unknown startup error.')}, ${JSON.stringify(bootState.kompileHome)});`
      )
      .catch(() => undefined);
  } else if (bootState.phase === 'starting') {
    void mainWindow.webContents
      .executeJavaScript(
        `window.__KOMPILE_SPLASH__?.setStatus(${JSON.stringify(bootState.status)}, ${JSON.stringify(bootState.subtitle)}, ${JSON.stringify(bootState.kompileHome)});`
      )
      .catch(() => undefined);
  }
}

async function startOrRestartHarness(): Promise<HarnessStatus> {
  if (managedHarness) {
    await managedHarness.shutdown();
    managedHarness = null;
  }
  managedHarness = await ManagedHarness.start({
    shellVersion: SHELL_VERSION,
    kompileHome,
    bundledHarnessDir: bundledHarnessDir(),
    config,
    startupTimeoutMs: 60_000
  });
  bootState = {
    phase: 'ready',
    status: 'Connected',
    subtitle: 'Thin Chromium Shell (WebGPU Enabled)',
    error: null,
    kompileHome
  };
  return managedHarness.status;
}

async function bootstrapHarness(): Promise<void> {
  bootState = {
    phase: 'starting',
    status: 'Starting Kompile CLI Web Harness…',
    subtitle: 'Thin Chromium Shell (WebGPU Enabled)',
    error: null,
    kompileHome
  };
  pushSplashState();
  try {
    const status = await startOrRestartHarness();
    if (mainWindow && !mainWindow.isDestroyed()) {
      await mainWindow.loadURL(status.url);
    }
  } catch (err) {
    const msg = err instanceof Error ? err.message : String(err);
    bootState = {
      phase: 'error',
      status: 'Could not connect to Kompile Harness',
      subtitle: 'Thin Chromium Shell (WebGPU Enabled)',
      error: msg,
      kompileHome
    };
    pushSplashState();
  }
}

function registerIpcHandlers(): void {
  ipcMain.handle(
    'kompile:pick-directory',
    async (_evt, options: { title?: string; defaultPath?: string } = {}) => {
      const result = await dialog.showOpenDialog(mainWindow ?? undefined!, {
        title: options.title || 'Select Directory',
        defaultPath: options.defaultPath,
        properties: ['openDirectory', 'createDirectory']
      });
      if (result.canceled || result.filePaths.length === 0) return null;
      return result.filePaths[0];
    }
  );

  ipcMain.handle('kompile:open-external', async (_evt, rawUrl: string) => {
    const clean = (rawUrl || '').trim();
    if (!clean.startsWith('http://') && !clean.startsWith('https://')) {
      throw new Error('Only http:// and https:// URLs may be opened externally');
    }
    await shell.openExternal(clean);
  });

  ipcMain.handle(
    'kompile:open-companion-window',
    async (_evt, payload: { url: string; title?: string }) => {
      const clean = (payload?.url || '').trim();
      if (!isLocalUrl(clean)) {
        if (clean.startsWith('http://') || clean.startsWith('https://')) {
          await shell.openExternal(clean);
        }
        return;
      }
      createWindow(clean, payload.title || 'Kompile Companion', false);
    }
  );

  ipcMain.handle(
    'kompile:notify',
    async (_evt, options: { title: string; body: string; route?: string }) => {
      if (!Notification.isSupported()) return;
      const n = new Notification({
        title: options.title || 'Kompile',
        body: options.body || ''
      });
      n.on('click', () => {
        focusMainWindow();
        if (options.route && mainWindow && !mainWindow.isDestroyed()) {
          void mainWindow.webContents.executeJavaScript(
            `window.location.hash = '#' + ${JSON.stringify(options.route)};`
          );
        }
      });
      n.show();
    }
  );

  ipcMain.handle('kompile:get-harness-info', async () => {
    if (!managedHarness) {
      throw new Error('Kompile Web Harness is not currently connected');
    }
    return managedHarness.status;
  });

  ipcMain.handle('kompile:get-boot-state', async () => bootState);

  ipcMain.handle('kompile:set-kompile-home', async (_evt, dir: string) => {
    const chosen = path.resolve((dir || '').trim());
    if (!fs.existsSync(chosen) || !fs.statSync(chosen).isDirectory()) {
      throw new Error(`Selected path is not a directory: ${chosen}`);
    }
    kompileHome = chosen;
    config = loadDesktopConfig(kompileHome, args);
    try {
      saveKompileHomeOverride(defaultKompileHome(), chosen);
    } catch {
      // Non-fatal if default home is not writable.
    }
    bootState = {
      phase: 'starting',
      status: 'Connecting to selected Kompile folder…',
      subtitle: 'Thin Chromium Shell (WebGPU Enabled)',
      error: null,
      kompileHome
    };
    pushSplashState();
    try {
      const status = await startOrRestartHarness();
      if (mainWindow && !mainWindow.isDestroyed()) {
        await mainWindow.loadURL(status.url);
      }
      return status;
    } catch (err) {
      const msg = err instanceof Error ? err.message : String(err);
      bootState = {
        phase: 'error',
        status: 'Could not connect to Kompile Harness',
        subtitle: 'Thin Chromium Shell (WebGPU Enabled)',
        error: msg,
        kompileHome
      };
      pushSplashState();
      throw err;
    }
  });

  ipcMain.handle('kompile:restart-harness', async () => {
    bootState = {
      phase: 'starting',
      status: 'Restarting Kompile CLI Web Harness…',
      subtitle: 'Thin Chromium Shell (WebGPU Enabled)',
      error: null,
      kompileHome
    };
    pushSplashState();
    try {
      const status = await startOrRestartHarness();
      if (mainWindow && !mainWindow.isDestroyed()) {
        await mainWindow.loadURL(status.url);
      }
      return status;
    } catch (err) {
      const msg = err instanceof Error ? err.message : String(err);
      bootState = {
        phase: 'error',
        status: 'Could not connect to Kompile Harness',
        subtitle: 'Thin Chromium Shell (WebGPU Enabled)',
        error: msg,
        kompileHome
      };
      pushSplashState();
      throw err;
    }
  });
}

function setupTray(): void {
  const iconPng = resolveResourcePath('shared', 'icons', 'icon.png');
  const icon = fs.existsSync(iconPng)
    ? nativeImage.createFromPath(iconPng).resize({ width: 18, height: 18 })
    : nativeImage.createEmpty();
  tray = new Tray(icon);
  tray.setToolTip('Kompile');
  tray.setContextMenu(
    Menu.buildFromTemplate([
      { label: 'Open Kompile', click: () => focusMainWindow() },
      { label: 'Restart Harness', click: () => void bootstrapHarness() },
      { type: 'separator' },
      {
        label: 'Quit Kompile',
        click: () => {
          isQuitting = true;
          app.quit();
        }
      }
    ])
  );
  tray.on('click', () => focusMainWindow());
}

const gotSingleInstanceLock = app.requestSingleInstanceLock();
if (!gotSingleInstanceLock) {
  app.quit();
} else {
  app.on('second-instance', (_evt, argv) => {
    focusMainWindow();
    for (const arg of argv) {
      if (arg.startsWith('kompile://')) {
        routeDeepLink(arg);
      }
    }
  });

  app.on('open-url', (evt, url) => {
    evt.preventDefault();
    routeDeepLink(url);
  });

  app.setAsDefaultProtocolClient('kompile');

  app.whenReady().then(() => {
    registerIpcHandlers();
    setupTray();

    const splashPath = resolveResourcePath('shared', 'splash.html');
    mainWindow = createWindow(splashPath, 'Kompile', true);
    mainWindow.webContents.on('did-finish-load', () => {
      if (bootState.phase !== 'ready') {
        pushSplashState();
      }
    });
    mainWindow.on('close', (evt) => {
      if (!isQuitting && config.keepInTray) {
        evt.preventDefault();
        mainWindow?.hide();
      }
    });

    if (config.globalShortcut) {
      try {
        globalShortcut.register(config.globalShortcut, () => focusMainWindow());
      } catch {
        // Best-effort hotkey registration.
      }
    }

    void bootstrapHarness();
  });

  app.on('before-quit', (evt) => {
    isQuitting = true;
    globalShortcut.unregisterAll();
    if (managedHarness && managedHarness.ownership === 'spawned') {
      evt.preventDefault();
      const target = managedHarness;
      managedHarness = null;
      void target.shutdown().finally(() => app.exit(0));
    }
  });

  app.on('window-all-closed', () => {
    if (process.platform !== 'darwin' && !config.keepInTray) {
      app.quit();
    }
  });

  app.on('activate', () => focusMainWindow());
}

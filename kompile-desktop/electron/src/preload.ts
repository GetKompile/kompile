/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

import { contextBridge, ipcRenderer } from 'electron';

const SHELL_VERSION = process.env.KOMPILE_DESKTOP_VERSION || '0.1.0';

contextBridge.exposeInMainWorld(
  '__KOMPILE_DESKTOP__',
  Object.freeze({
    shell: 'electron' as const,
    version: SHELL_VERSION,
    pickDirectory: (options?: { title?: string; defaultPath?: string }) =>
      ipcRenderer.invoke('kompile:pick-directory', options ?? {}),
    openExternal: (url: string) => ipcRenderer.invoke('kompile:open-external', url),
    openCompanionWindow: (url: string, title?: string) =>
      ipcRenderer.invoke('kompile:open-companion-window', { url, title }),
    notify: (options: { title: string; body: string; route?: string }) =>
      ipcRenderer.invoke('kompile:notify', options),
    getHarnessInfo: () => ipcRenderer.invoke('kompile:get-harness-info'),
    restartHarness: () => ipcRenderer.invoke('kompile:restart-harness'),
    getBootState: () => ipcRenderer.invoke('kompile:get-boot-state'),
    setKompileHome: (dir: string) => ipcRenderer.invoke('kompile:set-kompile-home', dir)
  })
);

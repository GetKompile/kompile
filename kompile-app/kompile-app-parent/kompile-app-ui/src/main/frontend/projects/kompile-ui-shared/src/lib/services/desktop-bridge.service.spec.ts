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
  DesktopBridgeService,
  DesktopHarnessInfo,
  KompileDesktopBridge
} from './desktop-bridge.service';

interface TestWindow {
  __KOMPILE_DESKTOP__?: KompileDesktopBridge;
}

describe('DesktopBridgeService', () => {
  let service: DesktopBridgeService;
  const win = window as unknown as TestWindow;
  let originalBridge: KompileDesktopBridge | undefined;

  beforeEach(() => {
    originalBridge = win.__KOMPILE_DESKTOP__;
    delete win.__KOMPILE_DESKTOP__;
    service = new DesktopBridgeService();
  });

  afterEach(() => {
    if (originalBridge !== undefined) {
      win.__KOMPILE_DESKTOP__ = originalBridge;
    } else {
      delete win.__KOMPILE_DESKTOP__;
    }
  });

  it('acts as a safe no-op in standard browsers', async () => {
    expect(service.isDesktop).toBeFalse();
    expect(service.shell).toBeNull();
    expect(service.shellVersion).toBeNull();
    expect(await service.pickDirectory()).toBeUndefined();
    expect(await service.openCompanionWindow('http://127.0.0.1:8084', 'Coding Tools')).toBeFalse();
    expect(await service.notify({ title: 'Done', body: 'Turn complete' })).toBeFalse();
    expect(await service.getHarnessInfo()).toBeNull();
    expect(await service.restartHarness()).toBeNull();
  });

  it('delegates to window.__KOMPILE_DESKTOP__ when running inside Tauri or Electron', async () => {
    const info: DesktopHarnessInfo = {
      shell: 'tauri',
      shellVersion: '0.1.0',
      platform: 'linux',
      mode: 'existing',
      url: 'http://127.0.0.1:41234',
      pid: 4242,
      kompileHome: '/home/user/.kompile',
      executable: '/home/user/.kompile/bin/kompile-chat',
      attachIfRunning: true,
      harnessSource: 'auto'
    };

    const bridge: jasmine.SpyObj<KompileDesktopBridge> = jasmine.createSpyObj(
      'KompileDesktopBridge',
      ['pickDirectory', 'openExternal', 'openCompanionWindow', 'notify', 'getHarnessInfo', 'restartHarness'],
      { shell: 'tauri' as const, version: '0.1.0' }
    );
    bridge.pickDirectory.and.resolveTo('/workspace/my-repo');
    bridge.openExternal.and.resolveTo();
    bridge.openCompanionWindow.and.resolveTo();
    bridge.notify.and.resolveTo();
    bridge.getHarnessInfo.and.resolveTo(info);
    bridge.restartHarness.and.resolveTo(info);
    win.__KOMPILE_DESKTOP__ = bridge;

    expect(service.isDesktop).toBeTrue();
    expect(service.shell).toBe('tauri');
    expect(service.shellVersion).toBe('0.1.0');

    expect(await service.pickDirectory({ title: 'Connect Project' })).toBe('/workspace/my-repo');
    expect(bridge.pickDirectory).toHaveBeenCalledWith({ title: 'Connect Project' });

    expect(await service.openExternal('https://getkompile.github.io/kompile')).toBeTrue();
    expect(bridge.openExternal).toHaveBeenCalledWith('https://getkompile.github.io/kompile');

    expect(await service.openCompanionWindow('http://127.0.0.1:8083', 'Contextual Intelligence')).toBeTrue();
    expect(bridge.openCompanionWindow).toHaveBeenCalledWith('http://127.0.0.1:8083', 'Contextual Intelligence');

    expect(await service.notify({ title: 'Kompile', body: 'Ready', route: '/chat' })).toBeTrue();
    expect(bridge.notify).toHaveBeenCalledWith({ title: 'Kompile', body: 'Ready', route: '/chat' });

    expect(await service.getHarnessInfo()).toEqual(info);
    expect(await service.restartHarness()).toEqual(info);
  });
});

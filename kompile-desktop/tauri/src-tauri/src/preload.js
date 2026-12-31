/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 *
 * Injected into Tauri main & companion webviews via initialization_script so the
 * Angular Web Harness sees the exact same window.__KOMPILE_DESKTOP__ contract
 * in both Tauri v2 and thin Electron.
 */
(function () {
  if (window.__KOMPILE_DESKTOP__) {
    return;
  }
  function invoke(cmd, args) {
    if (window.__TAURI_INTERNALS__ && typeof window.__TAURI_INTERNALS__.invoke === 'function') {
      return window.__TAURI_INTERNALS__.invoke(cmd, args || {});
    }
    if (window.__TAURI__ && window.__TAURI__.core && typeof window.__TAURI__.core.invoke === 'function') {
      return window.__TAURI__.core.invoke(cmd, args || {});
    }
    return Promise.reject(new Error('Tauri IPC bridge is unavailable on this origin'));
  }

  Object.defineProperty(window, '__KOMPILE_DESKTOP__', {
    value: Object.freeze({
      shell: 'tauri',
      version: '0.1.0',
      pickDirectory: function (options) {
        return invoke('kompile_pick_directory', { options: options || {} });
      },
      openExternal: function (url) {
        return invoke('kompile_open_external', { url: String(url || '') });
      },
      openCompanionWindow: function (url, title) {
        return invoke('kompile_open_companion_window', {
          url: String(url || ''),
          title: title || null
        });
      },
      notify: function (options) {
        return invoke('kompile_notify', { options: options || {} });
      },
      getHarnessInfo: function () {
        return invoke('kompile_get_harness_info', {});
      },
      restartHarness: function () {
        return invoke('kompile_restart_harness', {});
      },
      getBootState: function () {
        return invoke('kompile_get_boot_state', {});
      },
      setKompileHome: function (dir) {
        return invoke('kompile_set_kompile_home', { dir: String(dir || '') });
      }
    }),
    configurable: false,
    writable: false
  });
})();

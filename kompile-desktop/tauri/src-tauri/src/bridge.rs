/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

use kompile_harness_supervisor::{
    default_kompile_home, DesktopConfig, HarnessStatus, ManagedHarness,
};
use serde::{Deserialize, Serialize};
use std::path::PathBuf;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::Mutex;
use std::time::Duration;
use tauri::{AppHandle, Manager, State, WebviewUrl, WebviewWindowBuilder};
use tauri_plugin_dialog::DialogExt;
use tauri_plugin_notification::NotificationExt;
use tauri_plugin_opener::OpenerExt;

pub const PRELOAD_SCRIPT: &str = include_str!("preload.js");
pub const SHELL_VERSION: &str = env!("CARGO_PKG_VERSION");
static COMPANION_SEQ: AtomicUsize = AtomicUsize::new(1);

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct BootState {
    pub phase: String,
    pub status: String,
    pub subtitle: String,
    pub error: Option<String>,
    pub kompile_home: String,
}

pub struct DesktopState {
    pub kompile_home: Mutex<PathBuf>,
    pub bundled_harness_dir: Option<PathBuf>,
    pub config: Mutex<DesktopConfig>,
    pub harness: Mutex<Option<ManagedHarness>>,
    pub boot_state: Mutex<BootState>,
}

impl DesktopState {
    pub fn current_kompile_home(&self) -> PathBuf {
        self.kompile_home
            .lock()
            .map(|g| g.clone())
            .unwrap_or_else(|_| default_kompile_home())
    }

    pub fn set_boot_starting(&self, status: &str, subtitle: &str) {
        let home_str = self.current_kompile_home().display().to_string();
        if let Ok(mut b) = self.boot_state.lock() {
            b.phase = "starting".to_string();
            b.status = status.to_string();
            b.subtitle = subtitle.to_string();
            b.error = None;
            b.kompile_home = home_str;
        }
    }

    pub fn set_boot_ready(&self) {
        let home_str = self.current_kompile_home().display().to_string();
        if let Ok(mut b) = self.boot_state.lock() {
            b.phase = "ready".to_string();
            b.error = None;
            b.kompile_home = home_str;
        }
    }

    pub fn set_boot_error(&self, err: &str) {
        let home_str = self.current_kompile_home().display().to_string();
        if let Ok(mut b) = self.boot_state.lock() {
            b.phase = "error".to_string();
            b.error = Some(err.to_string());
            b.kompile_home = home_str;
        }
    }

    pub fn start_or_restart(&self) -> Result<HarnessStatus, String> {
        let kompile_home = self.current_kompile_home();
        let config = self
            .config
            .lock()
            .map_err(|_| "config lock poisoned".to_string())?
            .clone();

        let mut guard = self
            .harness
            .lock()
            .map_err(|_| "harness state lock poisoned".to_string())?;
        if let Some(mut existing) = guard.take() {
            existing.shutdown();
        }
        let managed = ManagedHarness::start(
            "tauri",
            SHELL_VERSION,
            kompile_home,
            self.bundled_harness_dir.clone(),
            config,
            Duration::from_secs(60),
        )?;
        let status = managed.status.clone();
        *guard = Some(managed);
        self.set_boot_ready();
        Ok(status)
    }

    pub fn shutdown_owned(&self) {
        if let Ok(mut guard) = self.harness.lock() {
            if let Some(mut managed) = guard.take() {
                managed.shutdown();
            }
        }
    }
}

#[derive(Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PickDirectoryOptions {
    pub title: Option<String>,
    pub default_path: Option<String>,
}

#[derive(Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct NotifyOptions {
    pub title: String,
    pub body: String,
    #[allow(dead_code)]
    pub route: Option<String>,
}

#[tauri::command]
pub async fn kompile_pick_directory(
    app: AppHandle,
    options: Option<PickDirectoryOptions>,
) -> Result<Option<String>, String> {
    let opts = options.unwrap_or_default();
    let (tx, rx) = std::sync::mpsc::channel();
    let mut builder = app.dialog().file();
    if let Some(title) = opts.title.filter(|t| !t.trim().is_empty()) {
        builder = builder.set_title(&title);
    }
    if let Some(default_path) = opts.default_path.filter(|p| !p.trim().is_empty()) {
        builder = builder.set_directory(PathBuf::from(default_path));
    }
    builder.pick_folder(move |picked| {
        let resolved = picked
            .and_then(|fp| fp.into_path().ok())
            .map(|p| p.display().to_string());
        let _ = tx.send(resolved);
    });
    rx.recv()
        .map_err(|_| "folder picker dialog closed unexpectedly".to_string())
}

#[tauri::command]
pub fn kompile_open_external(app: AppHandle, url: String) -> Result<(), String> {
    let clean = url.trim();
    if !(clean.starts_with("http://") || clean.starts_with("https://")) {
        return Err("Only http:// and https:// URLs may be opened externally".to_string());
    }
    app.opener()
        .open_url(clean, None::<&str>)
        .map_err(|e| format!("failed to open external URL: {e}"))
}

#[tauri::command]
pub fn kompile_open_companion_window(
    app: AppHandle,
    url: String,
    title: Option<String>,
) -> Result<(), String> {
    let parsed = url::Url::parse(url.trim()).map_err(|e| format!("invalid companion URL: {e}"))?;
    let host = parsed.host_str().unwrap_or_default();
    let is_local = host == "127.0.0.1" || host == "localhost" || host == "::1";
    if !is_local {
        return kompile_open_external(app, url);
    }
    let label = format!("companion-{}", COMPANION_SEQ.fetch_add(1, Ordering::Relaxed));
    let win_title = title
        .filter(|t| !t.trim().is_empty())
        .unwrap_or_else(|| "Kompile Companion".to_string());
    WebviewWindowBuilder::new(&app, label, WebviewUrl::External(parsed))
        .title(win_title)
        .inner_size(1240.0, 820.0)
        .initialization_script(PRELOAD_SCRIPT)
        .build()
        .map_err(|e| format!("failed to open companion window: {e}"))?;
    Ok(())
}

#[tauri::command]
pub fn kompile_notify(app: AppHandle, options: NotifyOptions) -> Result<(), String> {
    app.notification()
        .builder()
        .title(&options.title)
        .body(&options.body)
        .show()
        .map_err(|e| format!("failed to show notification: {e}"))
}

#[tauri::command]
pub fn kompile_get_harness_info(state: State<'_, DesktopState>) -> Result<HarnessStatus, String> {
    let guard = state
        .harness
        .lock()
        .map_err(|_| "harness state lock poisoned".to_string())?;
    guard
        .as_ref()
        .map(|h| h.status.clone())
        .ok_or_else(|| "Kompile Web Harness is not currently connected".to_string())
}

#[tauri::command]
pub fn kompile_get_boot_state(state: State<'_, DesktopState>) -> Result<BootState, String> {
    let guard = state
        .boot_state
        .lock()
        .map_err(|_| "boot state lock poisoned".to_string())?;
    Ok(guard.clone())
}

#[tauri::command]
pub async fn kompile_set_kompile_home(
    app: AppHandle,
    state: State<'_, DesktopState>,
    dir: String,
) -> Result<HarnessStatus, String> {
    let chosen = PathBuf::from(dir.trim());
    if !chosen.is_dir() {
        return Err(format!("Selected path is not a directory: {}", chosen.display()));
    }
    if let Ok(mut guard) = state.kompile_home.lock() {
        *guard = chosen.clone();
    }
    let _ = DesktopConfig::save_kompile_home_override(&default_kompile_home(), &chosen);
    state.set_boot_starting(
        "Connecting to selected Kompile folder…",
        "Tauri v2 Desktop Wrapper",
    );
    let result = state.start_or_restart();
    match result {
        Ok(status) => {
            if let Some(main_win) = app.get_webview_window("main") {
                if let Ok(parsed) = url::Url::parse(&status.url) {
                    let _ = main_win.navigate(parsed);
                }
            }
            Ok(status)
        }
        Err(err) => {
            state.set_boot_error(&err);
            Err(err)
        }
    }
}

#[tauri::command]
pub async fn kompile_restart_harness(
    app: AppHandle,
    state: State<'_, DesktopState>,
) -> Result<HarnessStatus, String> {
    state.set_boot_starting(
        "Restarting Kompile CLI Web Harness…",
        "Tauri v2 Desktop Wrapper",
    );
    match state.start_or_restart() {
        Ok(status) => {
            if let Some(main_win) = app.get_webview_window("main") {
                if let Ok(parsed) = url::Url::parse(&status.url) {
                    let _ = main_win.navigate(parsed);
                }
            }
            Ok(status)
        }
        Err(err) => {
            state.set_boot_error(&err);
            Err(err)
        }
    }
}

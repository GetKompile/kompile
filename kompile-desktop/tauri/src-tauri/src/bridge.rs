/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

use kompile_harness_supervisor::{DesktopConfig, HarnessStatus, ManagedHarness};
use serde::Deserialize;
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

pub struct DesktopState {
    pub kompile_home: PathBuf,
    pub bundled_harness_dir: Option<PathBuf>,
    pub config: DesktopConfig,
    pub harness: Mutex<Option<ManagedHarness>>,
}

impl DesktopState {
    pub fn start_or_restart(&self) -> Result<HarnessStatus, String> {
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
            self.kompile_home.clone(),
            self.bundled_harness_dir.clone(),
            self.config.clone(),
            Duration::from_secs(30),
        )?;
        let status = managed.status.clone();
        *guard = Some(managed);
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
        let resolved = picked.and_then(|fp| fp.into_path().ok()).map(|p| p.display().to_string());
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
        // Non-local links open in the user's system browser rather than inside a privileged webview.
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
pub async fn kompile_restart_harness(
    app: AppHandle,
    state: State<'_, DesktopState>,
) -> Result<HarnessStatus, String> {
    let status = state.start_or_restart()?;
    if let Some(main_win) = app.get_webview_window("main") {
        if let Ok(parsed) = url::Url::parse(&status.url) {
            let _ = main_win.navigate(parsed);
        }
    }
    Ok(status)
}

/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod bridge;

use bridge::{BootState, DesktopState, PRELOAD_SCRIPT};
use kompile_harness_supervisor::{resolve_kompile_home, DesktopConfig};
use std::sync::Mutex;
use tauri::menu::{MenuBuilder, MenuItemBuilder};
use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};
use tauri::{AppHandle, Manager, RunEvent, WebviewUrl, WebviewWindowBuilder, WindowEvent};
use tauri_plugin_deep_link::DeepLinkExt;
use tauri_plugin_global_shortcut::{GlobalShortcutExt, ShortcutState};

fn focus_main_window(app: &AppHandle) {
    if let Some(window) = app.get_webview_window("main") {
        let _ = window.show();
        let _ = window.unminimize();
        let _ = window.set_focus();
    }
}

fn route_deep_link(app: &AppHandle, raw_url: &str) {
    let Some(stripped) = raw_url.strip_prefix("kompile://") else {
        return;
    };
    let hash_route = format!("/{}", stripped.trim_start_matches('/'));
    if let Some(window) = app.get_webview_window("main") {
        if let Ok(json_route) = serde_json::to_string(&hash_route) {
            let _ = window.eval(&format!("window.location.hash = '#' + {json_route};"));
        }
        focus_main_window(app);
    }
}

fn bootstrap_harness_async(app: AppHandle) {
    std::thread::spawn(move || {
        let state = app.state::<DesktopState>();
        let home_str = state.current_kompile_home().display().to_string();
        state.set_boot_starting(
            "Starting Kompile CLI Web Harness…",
            "Tauri v2 Desktop Wrapper",
        );
        if let Some(win) = app.get_webview_window("main") {
            if let Ok(escaped_home) = serde_json::to_string(&home_str) {
                let _ = win.eval(&format!(
                    "window.__KOMPILE_SPLASH__?.setStatus('Starting Kompile CLI Web Harness…', 'Tauri v2 Desktop Wrapper', {escaped_home});"
                ));
            }
        }
        match state.start_or_restart() {
            Ok(status) => {
                if let Some(win) = app.get_webview_window("main") {
                    if let Ok(parsed) = url::Url::parse(&status.url) {
                        let _ = win.navigate(parsed);
                    }
                }
            }
            Err(err) => {
                state.set_boot_error(&err);
                if let Some(win) = app.get_webview_window("main") {
                    if let (Ok(escaped), Ok(escaped_home)) =
                        (serde_json::to_string(&err), serde_json::to_string(&home_str))
                    {
                        let _ = win.eval(&format!(
                            "window.__KOMPILE_SPLASH__?.setError({escaped}, {escaped_home});"
                        ));
                    }
                }
            }
        }
    });
}

fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let kompile_home = resolve_kompile_home(&args);
    let mut config = DesktopConfig::load(&kompile_home);
    config.apply_cli_and_env(&args);
    let keep_in_tray = config.keep_in_tray;
    let shortcut = config.global_shortcut.clone();

    let app = tauri::Builder::default()
        .plugin(tauri_plugin_dialog::init())
        .plugin(tauri_plugin_notification::init())
        .plugin(tauri_plugin_opener::init())
        .plugin(tauri_plugin_deep_link::init())
        .plugin(tauri_plugin_single_instance::init(|app, argv, _cwd| {
            focus_main_window(app);
            for arg in argv {
                if arg.starts_with("kompile://") {
                    route_deep_link(app, &arg);
                }
            }
        }))
        .plugin(
            tauri_plugin_global_shortcut::Builder::new()
                .with_handler(|app, _shortcut, event| {
                    if event.state == ShortcutState::Pressed {
                        focus_main_window(app);
                    }
                })
                .build(),
        )
        .invoke_handler(tauri::generate_handler![
            bridge::kompile_pick_directory,
            bridge::kompile_open_external,
            bridge::kompile_open_companion_window,
            bridge::kompile_notify,
            bridge::kompile_get_harness_info,
            bridge::kompile_get_boot_state,
            bridge::kompile_set_kompile_home,
            bridge::kompile_restart_harness,
        ])
        .setup(move |app| {
            let bundled_harness_dir = app
                .path()
                .resource_dir()
                .ok()
                .map(|dir| dir.join("resources").join("harness"))
                .filter(|dir| dir.is_dir())
                .or_else(|| {
                    app.path()
                        .resource_dir()
                        .ok()
                        .map(|dir| dir.join("harness"))
                        .filter(|dir| dir.is_dir())
                });

            let initial_boot = BootState {
                phase: "starting".to_string(),
                status: "Checking for a running Kompile Web Harness…".to_string(),
                subtitle: "Tauri v2 Desktop Wrapper".to_string(),
                error: None,
                kompile_home: kompile_home.display().to_string(),
            };

            app.manage(DesktopState {
                kompile_home: Mutex::new(kompile_home),
                bundled_harness_dir,
                config: Mutex::new(config),
                harness: Mutex::new(None),
                boot_state: Mutex::new(initial_boot),
            });

            // Build main window with initialization_script so window.__KOMPILE_DESKTOP__ is injected
            // before Angular boots both on splash.html and after navigating to http://127.0.0.1:<port>/.
            let _main_win = WebviewWindowBuilder::new(
                app,
                "main",
                WebviewUrl::App("splash.html".into()),
            )
            .title("Kompile")
            .inner_size(1360.0, 880.0)
            .min_inner_size(900.0, 620.0)
            .resizable(true)
            .initialization_script(PRELOAD_SCRIPT)
            .build()?;

            // System tray menu
            let open_item = MenuItemBuilder::with_id("open", "Open Kompile").build(app)?;
            let restart_item = MenuItemBuilder::with_id("restart", "Restart Harness").build(app)?;
            let quit_item = MenuItemBuilder::with_id("quit", "Quit Kompile").build(app)?;
            let tray_menu = MenuBuilder::new(app)
                .items(&[&open_item, &restart_item, &quit_item])
                .build()?;

            let mut tray_builder = TrayIconBuilder::new()
                .menu(&tray_menu)
                .tooltip("Kompile")
                .on_menu_event(|app, event| match event.id().as_ref() {
                    "open" => focus_main_window(app),
                    "restart" => bootstrap_harness_async(app.clone()),
                    "quit" => {
                        app.state::<DesktopState>().shutdown_owned();
                        app.exit(0);
                    }
                    _ => {}
                })
                .on_tray_icon_event(|tray, event| {
                    if let TrayIconEvent::Click {
                        button: MouseButton::Left,
                        button_state: MouseButtonState::Up,
                        ..
                    } = event
                    {
                        focus_main_window(tray.app_handle());
                    }
                });
            if let Some(icon) = app.default_window_icon() {
                tray_builder = tray_builder.icon(icon.clone());
            }
            let _tray = tray_builder.build(app)?;

            // Register optional global summon hotkey (best-effort so Wayland/restricted desktops never fail boot).
            if !shortcut.trim().is_empty() {
                let _ = app.global_shortcut().register(shortcut.as_str());
            }

            // Listen for kompile:// deep links while running.
            let deep_handle = app.handle().clone();
            app.deep_link().on_open_url(move |event| {
                for url in event.urls() {
                    route_deep_link(&deep_handle, url.as_str());
                }
            });

            bootstrap_harness_async(app.handle().clone());
            Ok(())
        })
        .on_window_event(move |window, event| {
            if window.label() == "main" {
                if let WindowEvent::CloseRequested { api, .. } = event {
                    if keep_in_tray {
                        api.prevent_close();
                        let _ = window.hide();
                    }
                }
            }
        })
        .build(tauri::generate_context!())
        .expect("error while building Kompile Tauri application");

    app.run(|app_handle, event| {
        if let RunEvent::ExitRequested { .. } | RunEvent::Exit = event {
            app_handle.state::<DesktopState>().shutdown_owned();
        }
    });
}

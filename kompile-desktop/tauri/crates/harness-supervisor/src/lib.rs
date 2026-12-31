/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::env;
use std::fs::{self, OpenOptions};
use std::io::{Read, Write};
use std::net::{SocketAddr, TcpStream};
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::time::{Duration, Instant};

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum HarnessSource {
    /// Prefer an existing `~/.kompile` / `PATH` install; fall back to bundled sidecar.
    Auto,
    /// Only use an existing user install (`~/.kompile` or `PATH`).
    Existing,
    /// Prefer/require the bundled sidecar in `resources/harness/`.
    Bundled,
}

impl Default for HarnessSource {
    fn default() -> Self {
        Self::Auto
    }
}

impl HarnessSource {
    pub fn parse(raw: &str) -> Option<Self> {
        match raw.trim().to_ascii_lowercase().as_str() {
            "auto" => Some(Self::Auto),
            "existing" | "installed" => Some(Self::Existing),
            "bundled" | "sidecar" => Some(Self::Bundled),
            _ => None,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum HarnessMode {
    Attached,
    Existing,
    Bundled,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Ownership {
    External,
    Spawned,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DesktopConfig {
    #[serde(default = "default_true")]
    pub attach_if_running: bool,
    #[serde(default)]
    pub harness_source: HarnessSource,
    #[serde(default)]
    pub allow_lan: bool,
    #[serde(default = "default_true")]
    pub keep_in_tray: bool,
    #[serde(default = "default_shortcut")]
    pub global_shortcut: String,
    #[serde(default)]
    pub explicit_url: Option<String>,
}

fn default_true() -> bool {
    true
}

fn default_shortcut() -> String {
    "CmdOrCtrl+Shift+K".to_string()
}

impl Default for DesktopConfig {
    fn default() -> Self {
        Self {
            attach_if_running: true,
            harness_source: HarnessSource::Auto,
            allow_lan: false,
            keep_in_tray: true,
            global_shortcut: default_shortcut(),
            explicit_url: None,
        }
    }
}

impl DesktopConfig {
    pub fn load(kompile_home: &Path) -> Self {
        let path = kompile_home.join("desktop-config.json");
        let Ok(raw) = fs::read_to_string(&path) else {
            return Self::default();
        };
        serde_json::from_str(&raw).unwrap_or_default()
    }

    pub fn apply_cli_and_env(&mut self, args: &[String]) {
        if let Ok(url) = env::var("KOMPILE_CHAT_URL") {
            let trimmed = url.trim();
            if !trimmed.is_empty() {
                self.explicit_url = Some(normalize_base_url(trimmed));
            }
        }
        if let Ok(src) = env::var("KOMPILE_DESKTOP_SOURCE") {
            if let Some(parsed) = HarnessSource::parse(&src) {
                self.harness_source = parsed;
            }
        }
        let mut i = 0;
        while i < args.len() {
            let arg = args[i].as_str();
            if arg == "--isolated" || arg == "--no-attach" {
                self.attach_if_running = false;
            } else if arg == "--allow-lan" {
                self.allow_lan = true;
            } else if let Some(val) = arg.strip_prefix("--url=") {
                if !val.trim().is_empty() {
                    self.explicit_url = Some(normalize_base_url(val));
                }
            } else if arg == "--url" && i + 1 < args.len() {
                i += 1;
                if !args[i].trim().is_empty() {
                    self.explicit_url = Some(normalize_base_url(&args[i]));
                }
            } else if let Some(val) = arg.strip_prefix("--source=") {
                if let Some(parsed) = HarnessSource::parse(val) {
                    self.harness_source = parsed;
                }
            } else if arg == "--source" && i + 1 < args.len() {
                i += 1;
                if let Some(parsed) = HarnessSource::parse(&args[i]) {
                    self.harness_source = parsed;
                }
            }
            i += 1;
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct HarnessStatus {
    pub shell: String,
    pub shell_version: String,
    pub platform: String,
    pub mode: HarnessMode,
    pub url: String,
    pub pid: Option<u32>,
    pub kompile_home: String,
    pub executable: Option<String>,
    pub attach_if_running: bool,
    pub harness_source: HarnessSource,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum LaunchCandidate {
    NativeChatBinary {
        mode: HarnessMode,
        binary: PathBuf,
        cli_binary: Option<PathBuf>,
    },
    CliWebCommand {
        mode: HarnessMode,
        cli_binary: PathBuf,
    },
    BundledJar {
        mode: HarnessMode,
        java_binary: PathBuf,
        jar_path: PathBuf,
        cli_binary: Option<PathBuf>,
    },
}

impl LaunchCandidate {
    pub fn mode(&self) -> HarnessMode {
        match self {
            Self::NativeChatBinary { mode, .. }
            | Self::CliWebCommand { mode, .. }
            | Self::BundledJar { mode, .. } => *mode,
        }
    }

    pub fn executable_display(&self) -> String {
        match self {
            Self::NativeChatBinary { binary, .. } => binary.display().to_string(),
            Self::CliWebCommand { cli_binary, .. } => cli_binary.display().to_string(),
            Self::BundledJar { jar_path, .. } => jar_path.display().to_string(),
        }
    }
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct InstanceRecord {
    #[serde(default, rename = "type")]
    instance_type: String,
    #[serde(default)]
    port: u16,
    #[serde(default)]
    pid: u32,
    #[serde(default)]
    url: Option<String>,
    #[serde(default)]
    started_at: Option<String>,
}

pub fn resolve_kompile_home(args: &[String]) -> PathBuf {
    let mut i = 0;
    while i < args.len() {
        if let Some(val) = args[i].strip_prefix("--kompile-home=") {
            if !val.trim().is_empty() {
                return PathBuf::from(val.trim());
            }
        } else if args[i] == "--kompile-home" && i + 1 < args.len() {
            let val = args[i + 1].trim();
            if !val.is_empty() {
                return PathBuf::from(val);
            }
        }
        i += 1;
    }
    if let Ok(val) = env::var("KOMPILE_HOME") {
        if !val.trim().is_empty() {
            return PathBuf::from(val.trim());
        }
    }
    if let Ok(home) = env::var("HOME").or_else(|_| env::var("USERPROFILE")) {
        if !home.trim().is_empty() {
            return PathBuf::from(home.trim()).join(".kompile");
        }
    }
    PathBuf::from(".kompile")
}

pub fn normalize_base_url(raw: &str) -> String {
    raw.trim().trim_end_matches('/').to_string()
}

pub fn platform_name() -> &'static str {
    if cfg!(target_os = "macos") {
        "macos"
    } else if cfg!(target_os = "windows") {
        "windows"
    } else if cfg!(target_os = "linux") {
        "linux"
    } else {
        std::env::consts::OS
    }
}

fn exe_names(base: &str) -> Vec<String> {
    if cfg!(windows) {
        vec![format!("{base}.exe"), format!("{base}.cmd"), format!("{base}.bat"), base.to_string()]
    } else {
        vec![base.to_string(), format!("{base}.sh")]
    }
}

fn is_usable_file(path: &Path) -> bool {
    let Ok(meta) = fs::metadata(path) else {
        return false;
    };
    if !meta.is_file() {
        return false;
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        meta.permissions().mode() & 0o111 != 0
    }
    #[cfg(not(unix))]
    {
        true
    }
}

fn find_in_dir(dir: &Path, base: &str) -> Option<PathBuf> {
    for name in exe_names(base) {
        let candidate = dir.join(name);
        if is_usable_file(&candidate) {
            return Some(candidate);
        }
    }
    None
}

fn find_on_path(base: &str, path_env: Option<&str>) -> Option<PathBuf> {
    let owned;
    let raw = match path_env {
        Some(v) => v,
        None => {
            owned = env::var("PATH").ok()?;
            owned.as_str()
        }
    };
    for dir in env::split_paths(raw) {
        if let Some(found) = find_in_dir(&dir, base) {
            return Some(found);
        }
    }
    None
}

/// Discovers candidate local launch targets in deterministic precedence order.
pub fn resolve_launch_candidates(
    source: HarnessSource,
    kompile_home: &Path,
    bundled_harness_dir: Option<&Path>,
    path_env: Option<&str>,
) -> Vec<LaunchCandidate> {
    let existing = discover_existing_candidates(kompile_home, path_env);
    let bundled = bundled_harness_dir
        .map(|dir| discover_bundled_candidates(dir, path_env))
        .unwrap_or_default();

    match source {
        HarnessSource::Existing => existing,
        HarnessSource::Bundled => bundled,
        HarnessSource::Auto => {
            let mut combined = existing;
            combined.extend(bundled);
            combined
        }
    }
}

fn discover_existing_candidates(kompile_home: &Path, path_env: Option<&str>) -> Vec<LaunchCandidate> {
    let mut out = Vec::new();
    let bin_dir = kompile_home.join("bin");
    let lib_dir = kompile_home.join("lib");
    let cli_binary = env::var("KOMPILE_CLI_BINARY")
        .ok()
        .map(PathBuf::from)
        .filter(|p| is_usable_file(p))
        .or_else(|| find_in_dir(&bin_dir, "kompile"))
        .or_else(|| find_on_path("kompile", path_env));

    // 1. Prefer installed standalone chat harness binary or launcher under ~/.kompile/bin
    for name in ["kompile-chat", "kompile-chat-harness"] {
        if let Some(binary) = find_in_dir(&bin_dir, name) {
            out.push(LaunchCandidate::NativeChatBinary {
                mode: HarnessMode::Existing,
                binary,
                cli_binary: cli_binary.clone(),
            });
        }
    }

    // 2. Installed kompile CLI + chat-harness jar (or full kompile-chat.jar)
    let has_jar = lib_dir.join("kompile-chat-harness.jar").is_file()
        || lib_dir.join("kompile-chat.jar").is_file();
    if let Some(cli) = cli_binary.clone() {
        if has_jar || out.is_empty() {
            out.push(LaunchCandidate::CliWebCommand {
                mode: HarnessMode::Existing,
                cli_binary: cli,
            });
        }
    }

    // 3. Direct JAR fallback if lib/kompile-chat-harness.jar is installed with Java on PATH
    if has_jar {
        if let Some(java) = find_on_path("java", path_env) {
            let jar = if lib_dir.join("kompile-chat-harness.jar").is_file() {
                lib_dir.join("kompile-chat-harness.jar")
            } else {
                lib_dir.join("kompile-chat.jar")
            };
            out.push(LaunchCandidate::BundledJar {
                mode: HarnessMode::Existing,
                java_binary: java,
                jar_path: jar,
                cli_binary,
            });
        }
    }

    out
}

fn discover_bundled_candidates(bundled_dir: &Path, path_env: Option<&str>) -> Vec<LaunchCandidate> {
    let mut out = Vec::new();
    if !bundled_dir.is_dir() {
        return out;
    }

    let bundled_cli = find_in_dir(bundled_dir, "kompile")
        .or_else(|| find_in_dir(&bundled_dir.join("bin"), "kompile"));

    // 1. Bundled GraalVM native chat-harness binary
    for dir in [bundled_dir.to_path_buf(), bundled_dir.join("bin")] {
        for name in ["kompile-chat", "kompile-chat-harness"] {
            if let Some(binary) = find_in_dir(&dir, name) {
                out.push(LaunchCandidate::NativeChatBinary {
                    mode: HarnessMode::Bundled,
                    binary,
                    cli_binary: bundled_cli.clone(),
                });
            }
        }
    }

    // 2. Bundled CLI launcher (`kompile chat --web`)
    if let Some(cli) = bundled_cli.clone() {
        out.push(LaunchCandidate::CliWebCommand {
            mode: HarnessMode::Bundled,
            cli_binary: cli,
        });
    }

    // 3. Bundled JAR + bundled JRE (or system Java fallback)
    let jar_candidates = [
        bundled_dir.join("kompile-chat-harness.jar"),
        bundled_dir.join("lib").join("kompile-chat-harness.jar"),
        bundled_dir.join("kompile-chat.jar"),
        bundled_dir.join("lib").join("kompile-chat.jar"),
    ];
    if let Some(jar_path) = jar_candidates.into_iter().find(|p| p.is_file()) {
        let java_binary = find_in_dir(&bundled_dir.join("jre").join("bin"), "java")
            .or_else(|| find_on_path("java", path_env));
        if let Some(java_binary) = java_binary {
            out.push(LaunchCandidate::BundledJar {
                mode: HarnessMode::Bundled,
                java_binary,
                jar_path,
                cli_binary: bundled_cli,
            });
        }
    }

    out
}

/// Scans `<kompile_home>/instances/*.json` for live `chat-harness` or `chat` web servers,
/// returning newest candidates first.
pub fn discover_registered_web_urls(kompile_home: &Path) -> Vec<(String, u32)> {
    let dir = kompile_home.join("instances");
    let Ok(entries) = fs::read_dir(&dir) else {
        return Vec::new();
    };
    let mut found: Vec<(String, String, u32)> = Vec::new();
    for entry in entries.flatten() {
        let path = entry.path();
        if path.extension().and_then(|e| e.to_str()) != Some("json") {
            continue;
        }
        let Ok(raw) = fs::read_to_string(&path) else {
            continue;
        };
        let Ok(rec) = serde_json::from_str::<InstanceRecord>(&raw) else {
            continue;
        };
        let ty = rec.instance_type.trim().to_ascii_lowercase();
        if ty != "chat-harness" && ty != "chat" && ty != "kompile-app-chat-harness" {
            continue;
        }
        let url = rec
            .url
            .filter(|u| !u.trim().is_empty())
            .map(|u| normalize_base_url(&u))
            .or_else(|| {
                if rec.port > 0 {
                    Some(format!("http://127.0.0.1:{}", rec.port))
                } else {
                    None
                }
            });
        if let Some(url) = url {
            found.push((rec.started_at.unwrap_or_default(), url, rec.pid));
        }
    }
    found.sort_by(|a, b| b.0.cmp(&a.0));
    found.into_iter().map(|(_, url, pid)| (url, pid)).collect()
}

/// Performs a lightweight HTTP/1.1 `GET /api/setup/status` probe against a local harness URL.
pub fn probe_setup_status(base_url: &str, timeout: Duration) -> bool {
    let Some((host, port)) = parse_http_host_port(base_url) else {
        return false;
    };
    let addr_str = format!("{host}:{port}");
    let Ok(addrs) = std::net::ToSocketAddrs::to_socket_addrs(&addr_str) else {
        return false;
    };
    let Some(sock_addr): Option<SocketAddr> = addrs.into_iter().next() else {
        return false;
    };
    let Ok(mut stream) = TcpStream::connect_timeout(&sock_addr, timeout) else {
        return false;
    };
    let _ = stream.set_read_timeout(Some(timeout));
    let _ = stream.set_write_timeout(Some(timeout));
    let req = format!(
        "GET /api/setup/status HTTP/1.1\r\nHost: {host}:{port}\r\nConnection: close\r\n\r\n"
    );
    if stream.write_all(req.as_bytes()).is_err() {
        return false;
    }
    let mut buf = [0u8; 512];
    let Ok(n) = stream.read(&mut buf) else {
        return false;
    };
    if n == 0 {
        return false;
    }
    let head = String::from_utf8_lossy(&buf[..n]);
    head.starts_with("HTTP/1.1 200") || head.starts_with("HTTP/1.0 200")
}

pub fn parse_http_host_port(base_url: &str) -> Option<(String, u16)> {
    let trimmed = base_url.trim();
    let rest = trimmed
        .strip_prefix("http://")
        .or_else(|| trimmed.strip_prefix("https://"))?;
    let authority = rest.split('/').next()?;
    if let Some((host, port_str)) = authority.rsplit_once(':') {
        let port = port_str.parse::<u16>().ok()?;
        Some((host.to_string(), port))
    } else {
        let port = if trimmed.starts_with("https://") { 443 } else { 80 };
        Some((authority.to_string(), port))
    }
}

/// Extracts the latest `http://127.0.0.1:<port>` or `http://localhost:<port>` URL from a log file.
pub fn extract_local_url_from_log(log_path: &Path) -> Option<String> {
    let raw = fs::read_to_string(log_path).ok()?;
    let mut last: Option<String> = None;
    for token in raw.split_whitespace() {
        let clean = token.trim_matches(|c: char| matches!(c, '"' | '\'' | '(' | ')' | ',' | ';'));
        if clean.starts_with("http://127.0.0.1:") || clean.starts_with("http://localhost:") {
            let mut base = clean.to_string();
            if let Some(pos) = base[7..].find('/') {
                base.truncate(7 + pos);
            }
            if parse_http_host_port(&base).is_some() {
                last = Some(normalize_base_url(&base));
            }
        }
    }
    last
}

pub struct ManagedHarness {
    pub status: HarnessStatus,
    pub ownership: Ownership,
    child: Option<Child>,
}

impl ManagedHarness {
    /// Attaches to an explicit/live Web Harness or spawns one using `config`, waiting until
    /// `GET /api/setup/status` responds `200 OK`.
    pub fn start(
        shell: &str,
        shell_version: &str,
        kompile_home: PathBuf,
        bundled_harness_dir: Option<PathBuf>,
        config: DesktopConfig,
        startup_timeout: Duration,
    ) -> Result<Self, String> {
        let probe_timeout = Duration::from_millis(750);

        // 1. Explicit URL override
        if let Some(url) = config.explicit_url.as_deref() {
            if !probe_setup_status(url, Duration::from_secs(2)) {
                return Err(format!(
                    "Configured Kompile Web Harness at {url} did not answer GET /api/setup/status."
                ));
            }
            return Ok(Self {
                status: HarnessStatus {
                    shell: shell.to_string(),
                    shell_version: shell_version.to_string(),
                    platform: platform_name().to_string(),
                    mode: HarnessMode::Attached,
                    url: normalize_base_url(url),
                    pid: None,
                    kompile_home: kompile_home.display().to_string(),
                    executable: None,
                    attach_if_running: config.attach_if_running,
                    harness_source: config.harness_source,
                },
                ownership: Ownership::External,
                child: None,
            });
        }

        // 2. Attach to already-running local Web Harness
        if config.attach_if_running {
            for (url, pid) in discover_registered_web_urls(&kompile_home) {
                if probe_setup_status(&url, probe_timeout) {
                    return Ok(Self {
                        status: HarnessStatus {
                            shell: shell.to_string(),
                            shell_version: shell_version.to_string(),
                            platform: platform_name().to_string(),
                            mode: HarnessMode::Attached,
                            url,
                            pid: if pid > 0 { Some(pid) } else { None },
                            kompile_home: kompile_home.display().to_string(),
                            executable: None,
                            attach_if_running: config.attach_if_running,
                            harness_source: config.harness_source,
                        },
                        ownership: Ownership::External,
                        child: None,
                    });
                }
            }
        }

        // 3. Resolve and spawn local harness (existing install and/or bundled sidecar)
        let candidates = resolve_launch_candidates(
            config.harness_source,
            &kompile_home,
            bundled_harness_dir.as_deref(),
            None,
        );
        if candidates.is_empty() {
            return Err(format!(
                "No Kompile Web Harness found (source={:?}, KOMPILE_HOME={}). \
                 Install Kompile CLI (`kompile install chat-harness`) or use a bundled desktop build.",
                config.harness_source,
                kompile_home.display()
            ));
        }

        let mut errors = Vec::new();
        for candidate in candidates {
            match Self::spawn_candidate(
                shell,
                shell_version,
                &kompile_home,
                &config,
                &candidate,
                startup_timeout,
            ) {
                Ok(managed) => return Ok(managed),
                Err(err) => errors.push(format!("{} -> {}", candidate.executable_display(), err)),
            }
        }

        Err(format!(
            "Failed to start Kompile Web Harness:\n{}",
            errors.join("\n")
        ))
    }

    fn spawn_candidate(
        shell: &str,
        shell_version: &str,
        kompile_home: &Path,
        config: &DesktopConfig,
        candidate: &LaunchCandidate,
        timeout: Duration,
    ) -> Result<Self, String> {
        let log_dir = kompile_home.join("logs");
        let _ = fs::create_dir_all(&log_dir);
        let log_path = log_dir.join("desktop-harness-launch.log");
        let log_file = OpenOptions::new()
            .create(true)
            .write(true)
            .truncate(true)
            .open(&log_path)
            .map_err(|e| format!("cannot open launch log {}: {e}", log_path.display()))?;
        let stderr_file = log_file
            .try_clone()
            .map_err(|e| format!("cannot clone log handle: {e}"))?;

        let bind_addr = if config.allow_lan { "0.0.0.0" } else { "127.0.0.1" };
        let mut cmd = match candidate {
            LaunchCandidate::NativeChatBinary { binary, .. } => {
                let mut c = Command::new(binary);
                c.arg(format!("--server.address={bind_addr}"))
                    .arg("--server.port=0");
                c
            }
            LaunchCandidate::CliWebCommand { cli_binary, .. } => {
                let mut c = Command::new(cli_binary);
                c.args(["chat", "--web", "--web-port", "0"]);
                if !config.allow_lan {
                    c.args(["--web-host", "127.0.0.1"]);
                }
                c
            }
            LaunchCandidate::BundledJar {
                java_binary,
                jar_path,
                ..
            } => {
                let mut c = Command::new(java_binary);
                c.arg("-jar")
                    .arg(jar_path)
                    .arg(format!("--server.address={bind_addr}"))
                    .arg("--server.port=0");
                c
            }
        };

        let mut env_overrides: HashMap<&str, String> = HashMap::new();
        env_overrides.insert("KOMPILE_HOME", kompile_home.display().to_string());
        if let LaunchCandidate::NativeChatBinary {
            cli_binary: Some(cli),
            ..
        }
        | LaunchCandidate::BundledJar {
            cli_binary: Some(cli),
            ..
        } = candidate
        {
            if env::var("KOMPILE_CLI_BINARY").is_err() {
                env_overrides.insert("KOMPILE_CLI_BINARY", cli.display().to_string());
            }
        }
        for (k, v) in env_overrides {
            cmd.env(k, v);
        }

        cmd.stdin(Stdio::null())
            .stdout(Stdio::from(log_file))
            .stderr(Stdio::from(stderr_file));

        let mut child = cmd
            .spawn()
            .map_err(|e| format!("failed to spawn process: {e}"))?;
        let pid = child.id();

        let deadline = Instant::now() + timeout;
        let probe_timeout = Duration::from_millis(500);
        while Instant::now() < deadline {
            // Check registered instance matching our spawned PID first, then any live log URL.
            for (url, reg_pid) in discover_registered_web_urls(kompile_home) {
                if (reg_pid == pid || matches!(candidate, LaunchCandidate::CliWebCommand { .. }))
                    && probe_setup_status(&url, probe_timeout)
                {
                    return Ok(Self {
                        status: HarnessStatus {
                            shell: shell.to_string(),
                            shell_version: shell_version.to_string(),
                            platform: platform_name().to_string(),
                            mode: candidate.mode(),
                            url,
                            pid: Some(if reg_pid > 0 { reg_pid } else { pid }),
                            kompile_home: kompile_home.display().to_string(),
                            executable: Some(candidate.executable_display()),
                            attach_if_running: config.attach_if_running,
                            harness_source: config.harness_source,
                        },
                        ownership: Ownership::Spawned,
                        child: Some(child),
                    });
                }
            }
            if let Some(url) = extract_local_url_from_log(&log_path) {
                if probe_setup_status(&url, probe_timeout) {
                    return Ok(Self {
                        status: HarnessStatus {
                            shell: shell.to_string(),
                            shell_version: shell_version.to_string(),
                            platform: platform_name().to_string(),
                            mode: candidate.mode(),
                            url,
                            pid: Some(pid),
                            kompile_home: kompile_home.display().to_string(),
                            executable: Some(candidate.executable_display()),
                            attach_if_running: config.attach_if_running,
                            harness_source: config.harness_source,
                        },
                        ownership: Ownership::Spawned,
                        child: Some(child),
                    });
                }
            }
            if let Ok(Some(exit)) = child.try_wait() {
                let tail = read_tail(&log_path, 10);
                return Err(format!("exited early with {exit}: {tail}"));
            }
            std::thread::sleep(Duration::from_millis(250));
        }

        let _ = child.kill();
        let _ = child.wait();
        let tail = read_tail(&log_path, 10);
        Err(format!(
            "timed out after {}s waiting for /api/setup/status ({tail})",
            timeout.as_secs()
        ))
    }

    pub fn shutdown(&mut self) {
        if self.ownership != Ownership::Spawned {
            return;
        }
        let Some(mut child) = self.child.take() else {
            return;
        };
        #[cfg(unix)]
        {
            // Ask JVM / Spring Boot to exit cleanly so HarnessInstanceRegistrar runs its shutdown hook.
            let _ = Command::new("kill")
                .args(["-TERM", &child.id().to_string()])
                .status();
            let deadline = Instant::now() + Duration::from_secs(5);
            while Instant::now() < deadline {
                if matches!(child.try_wait(), Ok(Some(_))) {
                    return;
                }
                std::thread::sleep(Duration::from_millis(100));
            }
        }
        let _ = child.kill();
        let _ = child.wait();
    }
}

impl Drop for ManagedHarness {
    fn drop(&mut self) {
        self.shutdown();
    }
}

fn read_tail(path: &Path, max_lines: usize) -> String {
    let Ok(content) = fs::read_to_string(path) else {
        return String::new();
    };
    let lines: Vec<&str> = content.lines().filter(|l| !l.trim().is_empty()).collect();
    let start = lines.len().saturating_sub(max_lines);
    lines[start..].join(" | ")
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::TcpListener;
    use tempfile::tempdir;

    fn make_exec(path: &Path) {
        if let Some(parent) = path.parent() {
            fs::create_dir_all(parent).unwrap();
        }
        fs::write(path, "#!/bin/sh\nexit 0\n").unwrap();
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let mut perms = fs::metadata(path).unwrap().permissions();
            perms.set_mode(0o755);
            fs::set_permissions(path, perms).unwrap();
        }
    }

    #[test]
    fn auto_prefers_existing_install_before_bundled_sidecar() {
        let home = tempdir().unwrap();
        let bundled = tempdir().unwrap();
        make_exec(&home.path().join("bin/kompile-chat"));
        make_exec(&bundled.path().join("kompile-chat"));

        let candidates = resolve_launch_candidates(
            HarnessSource::Auto,
            home.path(),
            Some(bundled.path()),
            Some(""),
        );
        assert!(candidates.len() >= 2);
        assert_eq!(candidates[0].mode(), HarnessMode::Existing);
        assert!(candidates.iter().any(|c| c.mode() == HarnessMode::Bundled));
    }

    #[test]
    fn auto_falls_back_to_bundled_when_no_existing_install() {
        let home = tempdir().unwrap();
        let bundled = tempdir().unwrap();
        make_exec(&bundled.path().join("kompile-chat"));
        make_exec(&bundled.path().join("kompile"));

        let candidates = resolve_launch_candidates(
            HarnessSource::Auto,
            home.path(),
            Some(bundled.path()),
            Some(""),
        );
        assert!(!candidates.is_empty());
        assert_eq!(candidates[0].mode(), HarnessMode::Bundled);
        match &candidates[0] {
            LaunchCandidate::NativeChatBinary { cli_binary, .. } => {
                assert!(cli_binary.is_some(), "should wire bundled kompile CLI");
            }
            other => panic!("expected bundled native binary first, got {other:?}"),
        }
    }

    #[test]
    fn bundled_mode_ignores_existing_install() {
        let home = tempdir().unwrap();
        let bundled = tempdir().unwrap();
        make_exec(&home.path().join("bin/kompile-chat"));
        make_exec(&bundled.path().join("kompile-chat"));

        let candidates = resolve_launch_candidates(
            HarnessSource::Bundled,
            home.path(),
            Some(bundled.path()),
            Some(""),
        );
        assert!(!candidates.is_empty());
        assert!(candidates.iter().all(|c| c.mode() == HarnessMode::Bundled));
    }

    #[test]
    fn existing_mode_ignores_bundled_sidecar() {
        let home = tempdir().unwrap();
        let bundled = tempdir().unwrap();
        make_exec(&bundled.path().join("kompile-chat"));

        let candidates = resolve_launch_candidates(
            HarnessSource::Existing,
            home.path(),
            Some(bundled.path()),
            Some(""),
        );
        assert!(candidates.is_empty());
    }

    #[test]
    fn discovers_newest_registered_instance_first() {
        let home = tempdir().unwrap();
        let inst = home.path().join("instances");
        fs::create_dir_all(&inst).unwrap();
        fs::write(
            inst.join("chat-harness-8081-100.json"),
            r#"{"type":"chat-harness","port":8081,"pid":100,"startedAt":"2026-12-30T01:00:00Z"}"#,
        )
        .unwrap();
        fs::write(
            inst.join("chat-harness-9081-200.json"),
            r#"{"type":"chat-harness","port":9081,"pid":200,"startedAt":"2026-12-30T02:00:00Z"}"#,
        )
        .unwrap();
        fs::write(
            inst.join("crawl-8082-300.json"),
            r#"{"type":"crawl","port":8082,"pid":300,"startedAt":"2026-12-30T03:00:00Z"}"#,
        )
        .unwrap();

        let urls = discover_registered_web_urls(home.path());
        assert_eq!(urls.len(), 2);
        assert_eq!(urls[0].0, "http://127.0.0.1:9081");
        assert_eq!(urls[1].0, "http://127.0.0.1:8081");
    }

    #[test]
    fn probes_live_local_setup_status_and_attaches_without_spawning() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let server = std::thread::spawn(move || {
            if let Ok((mut stream, _)) = listener.accept() {
                let mut req = [0u8; 256];
                let _ = stream.read(&mut req);
                let _ = stream.write_all(
                    b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 22\r\n\r\n{\"setupComplete\":true}",
                );
            }
        });

        let home = tempdir().unwrap();
        let inst = home.path().join("instances");
        fs::create_dir_all(&inst).unwrap();
        fs::write(
            inst.join(format!("chat-harness-{port}-999.json")),
            format!(r#"{{"type":"chat-harness","port":{port},"pid":999,"startedAt":"2026-12-30T04:00:00Z"}}"#),
        )
        .unwrap();

        let managed = ManagedHarness::start(
            "tauri",
            "0.1.0",
            home.path().to_path_buf(),
            None,
            DesktopConfig::default(),
            Duration::from_secs(3),
        )
        .expect("should attach to live registered web harness");

        assert_eq!(managed.ownership, Ownership::External);
        assert_eq!(managed.status.mode, HarnessMode::Attached);
        assert_eq!(managed.status.url, format!("http://127.0.0.1:{port}"));
        let _ = server.join();
    }

    #[test]
    fn parses_cli_flags_cleanly() {
        let mut cfg = DesktopConfig::default();
        cfg.apply_cli_and_env(&[
            "--isolated".to_string(),
            "--allow-lan".to_string(),
            "--source=bundled".to_string(),
            "--url".to_string(),
            "http://127.0.0.1:9999/".to_string(),
        ]);
        assert!(!cfg.attach_if_running);
        assert!(cfg.allow_lan);
        assert_eq!(cfg.harness_source, HarnessSource::Bundled);
        assert_eq!(cfg.explicit_url.as_deref(), Some("http://127.0.0.1:9999"));
    }

    #[test]
    fn extracts_local_url_from_launch_log() {
        let dir = tempdir().unwrap();
        let log = dir.path().join("launch.log");
        fs::write(
            &log,
            "Starting...\nKompile Web Harness listening on http://127.0.0.1:41523/#/chat\n",
        )
        .unwrap();
        assert_eq!(
            extract_local_url_from_log(&log).as_deref(),
            Some("http://127.0.0.1:41523")
        );
    }
}

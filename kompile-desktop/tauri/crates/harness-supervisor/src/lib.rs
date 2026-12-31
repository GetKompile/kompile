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
use std::collections::{HashMap, HashSet};
use std::env;
use std::fs::{self, OpenOptions};
use std::io::{Read, Write};
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr, TcpStream};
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
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub kompile_home: Option<String>,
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
            kompile_home: None,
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

    pub fn save_kompile_home_override(config_dir: &Path, chosen_home: &Path) -> Result<(), String> {
        fs::create_dir_all(config_dir)
            .map_err(|e| format!("failed to create {}: {e}", config_dir.display()))?;
        let path = config_dir.join("desktop-config.json");
        let mut cfg = Self::load(config_dir);
        cfg.kompile_home = Some(chosen_home.display().to_string());
        let json = serde_json::to_string_pretty(&cfg)
            .map_err(|e| format!("failed to serialize desktop-config.json: {e}"))?;
        fs::write(&path, json)
            .map_err(|e| format!("failed to write {}: {e}", path.display()))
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
        install_root: PathBuf,
        cli_binary: Option<PathBuf>,
    },
    BundledJar {
        mode: HarnessMode,
        java_binary: PathBuf,
        jar_path: PathBuf,
        install_root: PathBuf,
        cli_binary: Option<PathBuf>,
    },
    CliWebCommand {
        mode: HarnessMode,
        cli_binary: PathBuf,
        install_root: PathBuf,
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

    pub fn install_root(&self) -> &Path {
        match self {
            Self::NativeChatBinary { install_root, .. }
            | Self::BundledJar { install_root, .. }
            | Self::CliWebCommand { install_root, .. } => install_root.as_path(),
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

pub fn user_home_dir() -> Option<PathBuf> {
    if let Ok(home) = env::var("HOME").or_else(|_| env::var("USERPROFILE")) {
        let trimmed = home.trim();
        if !trimmed.is_empty() {
            return Some(PathBuf::from(trimmed));
        }
    }
    if let (Ok(drive), Ok(path)) = (env::var("HOMEDRIVE"), env::var("HOMEPATH")) {
        let combined = format!("{drive}{path}");
        if !combined.trim().is_empty() {
            return Some(PathBuf::from(combined));
        }
    }
    None
}

pub fn default_kompile_home() -> PathBuf {
    user_home_dir()
        .map(|home| home.join(".kompile"))
        .unwrap_or_else(|| PathBuf::from(".kompile"))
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
    let default_home = default_kompile_home();
    let saved = DesktopConfig::load(&default_home);
    if let Some(custom) = saved.kompile_home.as_deref() {
        let trimmed = custom.trim();
        if !trimmed.is_empty() {
            let candidate = PathBuf::from(trimmed);
            if candidate.is_dir() {
                return candidate;
            }
        }
    }
    default_home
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
        vec![
            format!("{base}.exe"),
            format!("{base}.cmd"),
            format!("{base}.bat"),
            base.to_string(),
        ]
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

fn java_exe_name() -> &'static str {
    if cfg!(windows) {
        "java.exe"
    } else {
        "java"
    }
}

fn usable_java_in_home(jdk_home: &Path) -> Option<PathBuf> {
    let candidate = jdk_home.join("bin").join(java_exe_name());
    if is_usable_file(&candidate) {
        Some(candidate)
    } else {
        None
    }
}

fn scan_jbang_java(root: &Path) -> Option<PathBuf> {
    if !root.is_dir() {
        return None;
    }
    for rel in [
        "currentjdk",
        "cache/jdks/21",
        "cache/jdks/24",
        "cache/jdks/23",
        "cache/jdks/22",
        "cache/jdks/17",
    ] {
        if let Some(java) = usable_java_in_home(&root.join(rel)) {
            return Some(java);
        }
    }
    let jdks_dir = root.join("cache").join("jdks");
    if let Ok(entries) = fs::read_dir(&jdks_dir) {
        let mut dirs: Vec<PathBuf> = entries
            .flatten()
            .map(|e| e.path())
            .filter(|p| p.is_dir())
            .collect();
        dirs.sort_by(|a, b| b.file_name().cmp(&a.file_name()));
        for dir in dirs {
            if let Some(java) = usable_java_in_home(&dir) {
                return Some(java);
            }
        }
    }
    None
}

fn scan_jdk_children(parent: &Path, prefer_modern: bool) -> Option<PathBuf> {
    if !parent.is_dir() {
        return None;
    }
    let Ok(entries) = fs::read_dir(parent) else {
        return None;
    };
    let mut dirs: Vec<PathBuf> = entries
        .flatten()
        .map(|e| e.path())
        .filter(|p| p.is_dir())
        .collect();
    dirs.sort_by(|a, b| {
        if prefer_modern {
            let score = |p: &Path| -> u8 {
                let name = p
                    .file_name()
                    .and_then(|n| n.to_str())
                    .unwrap_or_default()
                    .to_ascii_lowercase();
                if name.contains("21") {
                    6
                } else if name.contains("24") || name.contains("23") || name.contains("22") {
                    5
                } else if name.contains("17") {
                    4
                } else if name.contains("current") || name.contains("default") {
                    3
                } else if name.contains("11") || name.contains("8") {
                    1
                } else {
                    2
                }
            };
            score(b)
                .cmp(&score(a))
                .then_with(|| b.file_name().cmp(&a.file_name()))
        } else {
            b.file_name().cmp(&a.file_name())
        }
    });
    for dir in dirs {
        if let Some(java) = usable_java_in_home(&dir) {
            return Some(java);
        }
        // macOS .jdk bundles place Home under Contents/Home
        if let Some(java) = usable_java_in_home(&dir.join("Contents").join("Home")) {
            return Some(java);
        }
    }
    None
}

/// Resolves a usable Java 17+ executable across explicit env vars, Kompile-bundled JREs,
/// JBang/SDKMAN user installs, platform JDK locations, and `PATH` — so GUI launches
/// (which inherit a bare OS `PATH` without shell profiles) still locate Java cleanly.
pub fn resolve_java_binary(
    install_root: Option<&Path>,
    path_env: Option<&str>,
    allow_system_scan: bool,
) -> Option<PathBuf> {
    if allow_system_scan {
        if let Ok(val) = env::var("KOMPILE_JAVA") {
            let p = PathBuf::from(val.trim());
            if is_usable_file(&p) {
                return Some(p);
            }
        }
        if let Ok(val) = env::var("JAVA_HOME") {
            if let Some(java) = usable_java_in_home(Path::new(val.trim())) {
                return Some(java);
            }
        }
    }

    if let Some(root) = install_root {
        for sub in ["runtime", "jre", "jdk"] {
            if let Some(java) = usable_java_in_home(&root.join(sub)) {
                return Some(java);
            }
        }
        if let Some(java) = scan_jbang_java(&root.join("runtime").join("jbang")) {
            return Some(java);
        }
    }

    if !allow_system_scan {
        return find_on_path("java", path_env);
    }

    if let Ok(jbang_dir) = env::var("JBANG_DIR") {
        if let Some(java) = scan_jbang_java(Path::new(jbang_dir.trim())) {
            return Some(java);
        }
    }
    if let Some(home) = user_home_dir() {
        if let Some(java) = scan_jbang_java(&home.join(".jbang")) {
            return Some(java);
        }
        let sdkman_root = env::var("SDKMAN_DIR")
            .ok()
            .filter(|v| !v.trim().is_empty())
            .map(PathBuf::from)
            .unwrap_or_else(|| home.join(".sdkman"));
        let sdkman_java_dir = sdkman_root.join("candidates").join("java");
        if let Some(java) = usable_java_in_home(&sdkman_java_dir.join("current")) {
            return Some(java);
        }
        if let Some(java) = scan_jdk_children(&sdkman_java_dir, true) {
            return Some(java);
        }
    }

    // Platform JDK locations (checked before macOS /usr/bin/java stub!)
    #[cfg(target_os = "macos")]
    {
        for candidate in [
            "/opt/homebrew/opt/openjdk@21",
            "/opt/homebrew/opt/openjdk@17",
            "/opt/homebrew/opt/openjdk",
            "/usr/local/opt/openjdk@21",
            "/usr/local/opt/openjdk@17",
            "/usr/local/opt/openjdk",
        ] {
            if let Some(java) = usable_java_in_home(Path::new(candidate)) {
                return Some(java);
            }
        }
        if let Some(java) = scan_jdk_children(Path::new("/Library/Java/JavaVirtualMachines"), true)
        {
            return Some(java);
        }
        if let Some(home) = user_home_dir() {
            if let Some(java) =
                scan_jdk_children(&home.join("Library/Java/JavaVirtualMachines"), true)
            {
                return Some(java);
            }
        }
    }

    #[cfg(target_os = "linux")]
    {
        for parent in ["/usr/lib/jvm", "/opt/java", "/usr/java"] {
            if let Some(java) = scan_jdk_children(Path::new(parent), true) {
                return Some(java);
            }
        }
    }

    #[cfg(windows)]
    {
        for env_key in ["ProgramFiles", "ProgramFiles(x86)"] {
            if let Ok(base) = env::var(env_key) {
                let root = PathBuf::from(base);
                for vendor in [
                    "Eclipse Adoptium",
                    "Microsoft",
                    "Java",
                    "Zulu",
                    "Amazon Corretto",
                    "BellSoft",
                ] {
                    if let Some(java) = scan_jdk_children(&root.join(vendor), true) {
                        return Some(java);
                    }
                }
            }
        }
        if let Ok(local_app) = env::var("LOCALAPPDATA") {
            let root = PathBuf::from(local_app).join("Programs");
            for vendor in ["Eclipse Adoptium", "Java"] {
                if let Some(java) = scan_jdk_children(&root.join(vendor), true) {
                    return Some(java);
                }
            }
        }
    }

    if let Some(java) = find_on_path("java", path_env) {
        // On macOS, /usr/bin/java is a stub that opens an OS popup when no JDK is installed.
        #[cfg(target_os = "macos")]
        {
            if java == Path::new("/usr/bin/java") {
                return None;
            }
        }
        return Some(java);
    }

    None
}

fn find_component_jar(root: &Path, component_id: &str) -> Option<PathBuf> {
    let comp_dir = root.join("components").join(component_id);
    if !comp_dir.is_dir() {
        return None;
    }
    let Ok(entries) = fs::read_dir(&comp_dir) else {
        return None;
    };
    let mut version_dirs: Vec<PathBuf> = entries
        .flatten()
        .map(|e| e.path())
        .filter(|p| p.is_dir())
        .collect();
    version_dirs.sort_by(|a, b| b.file_name().cmp(&a.file_name()));
    for ver_dir in version_dirs {
        let Ok(files) = fs::read_dir(&ver_dir) else {
            continue;
        };
        let mut jars: Vec<PathBuf> = files
            .flatten()
            .map(|e| e.path())
            .filter(|p| {
                p.is_file()
                    && p.file_name()
                        .and_then(|n| n.to_str())
                        .map(|n| n.starts_with(component_id) && n.ends_with(".jar"))
                        .unwrap_or(false)
            })
            .collect();
        jars.sort_by(|a, b| b.file_name().cmp(&a.file_name()));
        if let Some(jar) = jars.into_iter().next() {
            return Some(jar);
        }
    }
    None
}

fn infer_install_root_from_cli(cli_path: &Path) -> Option<PathBuf> {
    let resolved = fs::canonicalize(cli_path).unwrap_or_else(|_| cli_path.to_path_buf());
    let bin_dir = resolved.parent()?;
    if bin_dir.file_name().and_then(|n| n.to_str()) != Some("bin") {
        return None;
    }
    let root = bin_dir.parent()?.to_path_buf();
    if root.join("lib").is_dir() || root.join("components").is_dir() {
        Some(root)
    } else {
        None
    }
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
    let allow_system_scan = path_env.is_none();
    let mut install_roots: Vec<PathBuf> = vec![kompile_home.to_path_buf()];

    if allow_system_scan {
        for var in ["KOMPILE_INSTALL_DIR", "KOMPILE_DIST_HOME"] {
            if let Ok(val) = env::var(var) {
                let p = PathBuf::from(val.trim());
                if p.is_dir() && !install_roots.contains(&p) {
                    install_roots.push(p);
                }
            }
        }
    }

    let explicit_cli = if allow_system_scan {
        env::var("KOMPILE_CLI_BINARY")
            .ok()
            .map(PathBuf::from)
            .filter(|p| is_usable_file(p))
    } else {
        None
    };

    let path_cli = find_on_path("kompile", path_env);
    for cli in explicit_cli.iter().chain(path_cli.iter()) {
        if let Some(root) = infer_install_root_from_cli(cli) {
            if !install_roots.contains(&root) {
                install_roots.push(root);
            }
        }
    }

    let mut out = Vec::new();
    let mut seen_native: HashSet<PathBuf> = HashSet::new();
    let mut seen_jars: HashSet<PathBuf> = HashSet::new();
    let mut seen_cli: HashSet<PathBuf> = HashSet::new();

    for root in &install_roots {
        let bin_dir = root.join("bin");
        let lib_dir = root.join("lib");
        let cli_binary = explicit_cli
            .clone()
            .or_else(|| find_in_dir(&bin_dir, "kompile"))
            .or_else(|| path_cli.clone());

        // 1. Installed standalone chat-harness binary or launcher script under <root>/bin or components/
        for name in ["kompile-chat-harness", "kompile-chat"] {
            if let Some(binary) = find_in_dir(&bin_dir, name) {
                if seen_native.insert(binary.clone()) {
                    out.push(LaunchCandidate::NativeChatBinary {
                        mode: HarnessMode::Existing,
                        binary,
                        install_root: root.clone(),
                        cli_binary: cli_binary.clone(),
                    });
                }
            }
        }
        for comp_id in ["kompile-app-chat-harness", "kompile-app-chat"] {
            if let Some(binary) = find_in_dir(&root.join("components").join(comp_id), comp_id) {
                if seen_native.insert(binary.clone()) {
                    out.push(LaunchCandidate::NativeChatBinary {
                        mode: HarnessMode::Existing,
                        binary,
                        install_root: root.clone(),
                        cli_binary: cli_binary.clone(),
                    });
                }
            }
        }

        // 2. Direct JAR launch under <root>/lib or <root>/components using resolved Java.
        // Preferred ahead of `kompile chat --web` because standard install.sh/install.ps1 installs
        // ship lib/kompile-chat-harness.jar directly, direct JVM launch boots in ~2s with clean
        // parent-child lifecycle ownership, and never registers `/` as a workspace folder.
        let mut jar_candidates: Vec<PathBuf> = Vec::new();
        for jar_name in ["kompile-chat-harness.jar", "kompile-chat.jar"] {
            let p = lib_dir.join(jar_name);
            if p.is_file() {
                jar_candidates.push(p);
            }
        }
        for comp_id in ["kompile-app-chat-harness", "kompile-app-chat"] {
            if let Some(p) = find_component_jar(root, comp_id) {
                jar_candidates.push(p);
            }
        }

        if !jar_candidates.is_empty() {
            if let Some(java_binary) = resolve_java_binary(Some(root), path_env, allow_system_scan)
            {
                for jar_path in jar_candidates {
                    if seen_jars.insert(jar_path.clone()) {
                        out.push(LaunchCandidate::BundledJar {
                            mode: HarnessMode::Existing,
                            java_binary: java_binary.clone(),
                            jar_path,
                            install_root: root.clone(),
                            cli_binary: cli_binary.clone(),
                        });
                    }
                }
            }
        }

        // 3. Fallback to installed `kompile chat --web` (handles auto-JBang Java bootstrap or
        // custom native CLI installs where no direct JAR/Java pair was discovered above).
        if let Some(cli) = cli_binary {
            if seen_cli.insert(cli.clone()) {
                out.push(LaunchCandidate::CliWebCommand {
                    mode: HarnessMode::Existing,
                    cli_binary: cli,
                    install_root: root.clone(),
                });
            }
        }
    }

    out
}

fn discover_bundled_candidates(bundled_dir: &Path, path_env: Option<&str>) -> Vec<LaunchCandidate> {
    let mut out = Vec::new();
    if !bundled_dir.is_dir() {
        return out;
    }
    let allow_system_scan = path_env.is_none();

    let bundled_cli = find_in_dir(bundled_dir, "kompile")
        .or_else(|| find_in_dir(&bundled_dir.join("bin"), "kompile"));

    // 1. Bundled GraalVM native chat-harness binary
    for dir in [bundled_dir.to_path_buf(), bundled_dir.join("bin")] {
        for name in ["kompile-chat-harness", "kompile-chat"] {
            if let Some(binary) = find_in_dir(&dir, name) {
                out.push(LaunchCandidate::NativeChatBinary {
                    mode: HarnessMode::Bundled,
                    binary,
                    install_root: bundled_dir.to_path_buf(),
                    cli_binary: bundled_cli.clone(),
                });
            }
        }
    }

    // 2. Bundled JAR + bundled JRE (or resolved system Java)
    let jar_candidates = [
        bundled_dir.join("kompile-chat-harness.jar"),
        bundled_dir.join("lib").join("kompile-chat-harness.jar"),
        bundled_dir.join("kompile-chat.jar"),
        bundled_dir.join("lib").join("kompile-chat.jar"),
    ];
    if let Some(jar_path) = jar_candidates.into_iter().find(|p| p.is_file()) {
        if let Some(java_binary) =
            resolve_java_binary(Some(bundled_dir), path_env, allow_system_scan)
        {
            out.push(LaunchCandidate::BundledJar {
                mode: HarnessMode::Bundled,
                java_binary,
                jar_path,
                install_root: bundled_dir.to_path_buf(),
                cli_binary: bundled_cli.clone(),
            });
        }
    }

    // 3. Bundled CLI launcher (`kompile chat --web`)
    if let Some(cli) = bundled_cli {
        out.push(LaunchCandidate::CliWebCommand {
            mode: HarnessMode::Bundled,
            cli_binary: cli,
            install_root: bundled_dir.to_path_buf(),
        });
    }

    out
}

/// Scans `<kompile_home>/instances/*.json` for live `chat-harness` or `chat` web servers,
/// returning newest unique URLs first.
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
        if ty != "chat-harness"
            && ty != "chat"
            && ty != "kompile-app-chat-harness"
            && ty != "kompile-app-chat"
        {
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
    let mut seen = HashSet::new();
    let mut deduped = Vec::new();
    for (_, url, pid) in found {
        if seen.insert(url.clone()) {
            deduped.push((url, pid));
        }
    }
    deduped
}

fn probe_socket_addr(sock_addr: SocketAddr, host_header: &str, port: u16, timeout: Duration) -> bool {
    let Ok(mut stream) = TcpStream::connect_timeout(&sock_addr, timeout) else {
        return false;
    };
    let _ = stream.set_read_timeout(Some(timeout));
    let _ = stream.set_write_timeout(Some(timeout));
    let req = format!(
        "GET /api/setup/status HTTP/1.1\r\nHost: {host_header}:{port}\r\nConnection: close\r\n\r\n"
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

/// Probes `GET /api/setup/status` across all resolved socket addresses (dual-stack safe:
/// IPv4 `127.0.0.1` + IPv6 `::1` for `localhost`), returning the reachable base URL.
pub fn probe_reachable_base_url(base_url: &str, timeout: Duration) -> Option<String> {
    let (host, port) = parse_http_host_port(base_url)?;
    let mut candidates: Vec<SocketAddr> = Vec::new();

    // For `localhost`, try IPv4 loopback first because Spring Boot / `--server.address=127.0.0.1`
    // binds IPv4 while OS DNS (`getent hosts localhost`) frequently lists `::1` first.
    if host.eq_ignore_ascii_case("localhost") {
        candidates.push(SocketAddr::new(IpAddr::V4(Ipv4Addr::LOCALHOST), port));
        candidates.push(SocketAddr::new(IpAddr::V6(Ipv6Addr::LOCALHOST), port));
    }

    let addr_str = format!("{host}:{port}");
    if let Ok(addrs) = std::net::ToSocketAddrs::to_socket_addrs(&addr_str) {
        for addr in addrs {
            if !candidates.contains(&addr) {
                candidates.push(addr);
            }
        }
    }

    for sock_addr in candidates {
        if probe_socket_addr(sock_addr, &host, port, timeout) {
            if host.eq_ignore_ascii_case("localhost") && sock_addr.is_ipv4() {
                return Some(format!("http://127.0.0.1:{port}"));
            }
            return Some(normalize_base_url(base_url));
        }
    }
    None
}

/// Performs a lightweight HTTP/1.1 `GET /api/setup/status` probe against a local harness URL.
pub fn probe_setup_status(base_url: &str, timeout: Duration) -> bool {
    probe_reachable_base_url(base_url, timeout).is_some()
}

pub fn parse_http_host_port(base_url: &str) -> Option<(String, u16)> {
    let trimmed = base_url.trim();
    let rest = trimmed
        .strip_prefix("http://")
        .or_else(|| trimmed.strip_prefix("https://"))?;
    let authority = rest.split('/').next()?;
    if let Some(bracket_rest) = authority.strip_prefix('[') {
        if let Some((v6_host, after)) = bracket_rest.split_once(']') {
            let port = if let Some(port_str) = after.strip_prefix(':') {
                port_str.parse::<u16>().ok()?
            } else if trimmed.starts_with("https://") {
                443
            } else {
                80
            };
            return Some((v6_host.to_string(), port));
        }
    }
    if let Some((host, port_str)) = authority.rsplit_once(':') {
        let port = port_str.parse::<u16>().ok()?;
        Some((host.to_string(), port))
    } else {
        let port = if trimmed.starts_with("https://") {
            443
        } else {
            80
        };
        Some((authority.to_string(), port))
    }
}

/// Extracts the latest local HTTP URL from a launch log, supporting both explicit
/// `http://127.0.0.1:<port>` / `http://localhost:<port>` lines and Spring Boot's
/// `Tomcat started on port <port> (http)` startup banner.
pub fn extract_local_url_from_log(log_path: &Path) -> Option<String> {
    let raw = fs::read_to_string(log_path).ok()?;
    let mut last: Option<String> = None;
    for line in raw.lines() {
        for token in line.split_whitespace() {
            let clean =
                token.trim_matches(|c: char| matches!(c, '"' | '\'' | '(' | ')' | ',' | ';'));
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
        // Match Spring Boot 3 ("Tomcat started on port 34379 (http)") and Boot 2 ("port(s): 34379 (http)")
        for marker in ["Tomcat started on port ", "Tomcat started on port(s): "] {
            if let Some(idx) = line.find(marker) {
                let rest = &line[idx + marker.len()..];
                let port_digits: String = rest
                    .chars()
                    .skip_while(|c| !c.is_ascii_digit())
                    .take_while(|c| c.is_ascii_digit())
                    .collect();
                if let Ok(port) = port_digits.parse::<u16>() {
                    if port > 0 && !rest.contains("(https)") {
                        last = Some(format!("http://127.0.0.1:{port}"));
                    }
                }
            }
        }
    }
    last
}

/// Builds CLI arguments for `kompile chat --web` fallback (never includes unsupported flags).
pub fn cli_web_command_args(working_dir: Option<&Path>) -> Vec<String> {
    let mut args = vec![
        "chat".to_string(),
        "--web".to_string(),
        "--web-port".to_string(),
        "0".to_string(),
    ];
    if let Some(dir) = working_dir {
        if dir.is_dir() {
            args.push("--working-dir".to_string());
            args.push(dir.display().to_string());
        }
    }
    args
}

fn build_child_path(install_root: &Path, kompile_home: &Path, java_binary: Option<&Path>) -> String {
    let mut entries: Vec<PathBuf> = Vec::new();
    let mut push_unique = |p: PathBuf| {
        if p.is_dir() && !entries.contains(&p) {
            entries.push(p);
        }
    };

    push_unique(install_root.join("bin"));
    push_unique(kompile_home.join("bin"));
    if let Some(java) = java_binary {
        if let Some(bin_dir) = java.parent() {
            push_unique(bin_dir.to_path_buf());
        }
    }
    #[cfg(target_os = "macos")]
    {
        push_unique(PathBuf::from("/opt/homebrew/bin"));
        push_unique(PathBuf::from("/usr/local/bin"));
    }
    if let Ok(existing) = env::var("PATH") {
        for dir in env::split_paths(&existing) {
            if !entries.contains(&dir) {
                entries.push(dir);
            }
        }
    }
    env::join_paths(entries)
        .map(|os| os.to_string_lossy().into_owned())
        .unwrap_or_else(|_| env::var("PATH").unwrap_or_default())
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
            let Some(reachable) = probe_reachable_base_url(url, Duration::from_secs(2)) else {
                return Err(format!(
                    "Configured Kompile Web Harness at {url} did not answer GET /api/setup/status."
                ));
            };
            return Ok(Self {
                status: HarnessStatus {
                    shell: shell.to_string(),
                    shell_version: shell_version.to_string(),
                    platform: platform_name().to_string(),
                    mode: HarnessMode::Attached,
                    url: reachable,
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

        // 2. Attach to an already-running Kompile Web Harness registered in ~/.kompile/instances/
        if config.attach_if_running {
            for (url, pid) in discover_registered_web_urls(&kompile_home) {
                if let Some(reachable) = probe_reachable_base_url(&url, probe_timeout) {
                    return Ok(Self {
                        status: HarnessStatus {
                            shell: shell.to_string(),
                            shell_version: shell_version.to_string(),
                            platform: platform_name().to_string(),
                            mode: HarnessMode::Attached,
                            url: reachable,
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
                 Install Kompile CLI (`kompile install kompile-app-chat-harness`) or point Desktop at your existing .kompile folder.",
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
            "Failed to start Kompile Web Harness (KOMPILE_HOME={}):\n{}",
            kompile_home.display(),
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
        let tmp_dir = kompile_home.join("tmp");
        let _ = fs::create_dir_all(&tmp_dir);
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

        let pre_existing_instances: HashSet<(String, u32)> =
            discover_registered_web_urls(kompile_home)
                .into_iter()
                .collect();

        let install_root = candidate.install_root();
        let resolved_java = match candidate {
            LaunchCandidate::BundledJar { java_binary, .. } => Some(java_binary.clone()),
            _ => resolve_java_binary(Some(install_root), None, true),
        };
        let work_dir = user_home_dir()
            .filter(|p| p.is_dir())
            .unwrap_or_else(|| kompile_home.to_path_buf());

        let bind_addr = if config.allow_lan {
            "0.0.0.0"
        } else {
            "127.0.0.1"
        };
        let mut cmd = match candidate {
            LaunchCandidate::NativeChatBinary { binary, .. } => {
                let mut c = Command::new(binary);
                c.arg(format!("--server.address={bind_addr}"))
                    .arg("--server.port=0");
                c
            }
            LaunchCandidate::BundledJar {
                java_binary,
                jar_path,
                ..
            } => {
                let mut c = Command::new(java_binary);
                c.arg(format!("-Dkompile.dist.home={}", install_root.display()))
                    .arg(format!("-Dkompile.install.dir={}", install_root.display()))
                    .arg(format!("-Djava.io.tmpdir={}", tmp_dir.display()));
                // If the user explicitly pointed at a custom <parent>/.kompile, also align
                // user.home so KompileHome.homeDirectory() reads that exact .kompile folder.
                if kompile_home.file_name().and_then(|n| n.to_str()) == Some(".kompile") {
                    if let Some(parent) = kompile_home.parent() {
                        if parent.is_dir() && Some(parent.to_path_buf()) != user_home_dir() {
                            c.arg(format!("-Duser.home={}", parent.display()));
                        }
                    }
                }
                c.arg("-jar")
                    .arg(jar_path)
                    .arg(format!("--server.address={bind_addr}"))
                    .arg("--server.port=0");
                c
            }
            LaunchCandidate::CliWebCommand { cli_binary, .. } => {
                let mut c = Command::new(cli_binary);
                c.args(cli_web_command_args(Some(&work_dir)));
                c
            }
        };

        if work_dir.is_dir() {
            cmd.current_dir(&work_dir);
        }

        let mut env_overrides: HashMap<&str, String> = HashMap::new();
        env_overrides.insert("KOMPILE_HOME", kompile_home.display().to_string());
        env_overrides.insert("KOMPILE_DIST_HOME", install_root.display().to_string());
        env_overrides.insert("KOMPILE_INSTALL_DIR", install_root.display().to_string());
        env_overrides.insert(
            "PATH",
            build_child_path(install_root, kompile_home, resolved_java.as_deref()),
        );

        if let Some(java) = resolved_java.as_deref() {
            if env::var("KOMPILE_JAVA").is_err() {
                env_overrides.insert("KOMPILE_JAVA", java.display().to_string());
            }
            if env::var("JAVA_HOME").is_err() {
                if let Some(java_home) = java.parent().and_then(|p| p.parent()) {
                    env_overrides.insert("JAVA_HOME", java_home.display().to_string());
                }
            }
        }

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

        let is_cli_launcher = matches!(candidate, LaunchCandidate::CliWebCommand { .. });
        let deadline = Instant::now() + timeout;
        let probe_timeout = Duration::from_millis(500);
        let mut cli_exited_ok_at: Option<Instant> = None;

        while Instant::now() < deadline {
            // 1. Check registered instances matching our spawned PID or newly registered since spawn.
            for (url, reg_pid) in discover_registered_web_urls(kompile_home) {
                let is_new = !pre_existing_instances.contains(&(url.clone(), reg_pid));
                if (reg_pid == pid || is_new || is_cli_launcher)
                    && probe_reachable_base_url(&url, probe_timeout).is_some()
                {
                    let reachable =
                        probe_reachable_base_url(&url, probe_timeout).unwrap_or(url);
                    let ownership = if is_cli_launcher {
                        Ownership::External
                    } else {
                        Ownership::Spawned
                    };
                    return Ok(Self {
                        status: HarnessStatus {
                            shell: shell.to_string(),
                            shell_version: shell_version.to_string(),
                            platform: platform_name().to_string(),
                            mode: candidate.mode(),
                            url: reachable,
                            pid: Some(if reg_pid > 0 { reg_pid } else { pid }),
                            kompile_home: kompile_home.display().to_string(),
                            executable: Some(candidate.executable_display()),
                            attach_if_running: config.attach_if_running,
                            harness_source: config.harness_source,
                        },
                        ownership,
                        child: if ownership == Ownership::Spawned {
                            Some(child)
                        } else {
                            None
                        },
                    });
                }
            }

            // 2. Check stdout/stderr log for explicit URL or Spring Boot Tomcat port line.
            if let Some(url) = extract_local_url_from_log(&log_path) {
                if let Some(reachable) = probe_reachable_base_url(&url, probe_timeout) {
                    let ownership = if is_cli_launcher {
                        Ownership::External
                    } else {
                        Ownership::Spawned
                    };
                    return Ok(Self {
                        status: HarnessStatus {
                            shell: shell.to_string(),
                            shell_version: shell_version.to_string(),
                            platform: platform_name().to_string(),
                            mode: candidate.mode(),
                            url: reachable,
                            pid: Some(pid),
                            kompile_home: kompile_home.display().to_string(),
                            executable: Some(candidate.executable_display()),
                            attach_if_running: config.attach_if_running,
                            harness_source: config.harness_source,
                        },
                        ownership,
                        child: if ownership == Ownership::Spawned {
                            Some(child)
                        } else {
                            None
                        },
                    });
                }
            }

            // 3. Check child exit. For `kompile chat --web` (detached launcher), exit 0 is expected;
            // allow a brief 2s grace window to read the printed URL / instance file before failing.
            if let Ok(Some(exit)) = child.try_wait() {
                if is_cli_launcher && exit.success() {
                    let grace_start = *cli_exited_ok_at.get_or_insert_with(Instant::now);
                    if grace_start.elapsed() >= Duration::from_secs(2) {
                        let tail = read_tail(&log_path, 10);
                        return Err(format!(
                            "CLI launcher exited cleanly without a reachable URL (log: {}): {tail}",
                            log_path.display()
                        ));
                    }
                } else {
                    let tail = read_tail(&log_path, 10);
                    return Err(format!(
                        "exited early with {exit} (log: {}): {tail}",
                        log_path.display()
                    ));
                }
            }
            std::thread::sleep(Duration::from_millis(250));
        }

        let _ = child.kill();
        let _ = child.wait();
        let tail = read_tail(&log_path, 10);
        Err(format!(
            "timed out after {}s waiting for /api/setup/status (log: {}): {tail}",
            timeout.as_secs(),
            log_path.display()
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
    fn standard_install_prefers_direct_jar_with_bundled_or_runtime_java_before_cli_web() {
        let home = tempdir().unwrap();
        make_exec(&home.path().join("bin/kompile"));
        make_exec(&home.path().join("runtime/bin").join(java_exe_name()));
        fs::create_dir_all(home.path().join("lib")).unwrap();
        fs::write(home.path().join("lib/kompile-chat-harness.jar"), b"stub").unwrap();

        let candidates = resolve_launch_candidates(HarnessSource::Existing, home.path(), None, Some(""));
        assert!(candidates.len() >= 2);
        match &candidates[0] {
            LaunchCandidate::BundledJar {
                mode,
                jar_path,
                cli_binary,
                ..
            } => {
                assert_eq!(*mode, HarnessMode::Existing);
                assert!(jar_path.ends_with("kompile-chat-harness.jar"));
                assert!(cli_binary.is_some());
            }
            other => panic!("expected direct JAR candidate first, got {other:?}"),
        }
        assert!(matches!(candidates[1], LaunchCandidate::CliWebCommand { .. }));
    }

    #[test]
    fn discovers_component_jar_under_components_directory() {
        let home = tempdir().unwrap();
        make_exec(&home.path().join("runtime/bin").join(java_exe_name()));
        let ver_dir = home.path().join("components/kompile-app-chat-harness/0.1.0-rc.3");
        fs::create_dir_all(&ver_dir).unwrap();
        fs::write(ver_dir.join("kompile-app-chat-harness-0.1.0-rc.3.jar"), b"stub").unwrap();

        let candidates = resolve_launch_candidates(HarnessSource::Existing, home.path(), None, Some(""));
        assert_eq!(candidates.len(), 1);
        assert!(matches!(candidates[0], LaunchCandidate::BundledJar { .. }));
    }

    #[test]
    fn cli_web_command_never_passes_unsupported_web_host_flag() {
        let dir = tempdir().unwrap();
        let args = cli_web_command_args(Some(dir.path()));
        assert!(args.contains(&"chat".to_string()));
        assert!(args.contains(&"--web".to_string()));
        assert!(args.contains(&"--web-port".to_string()));
        assert!(
            !args.iter().any(|a| a.contains("--web-host")),
            "kompile chat --web does not support --web-host: {args:?}"
        );
    }

    #[test]
    fn discovers_newest_registered_instance_first_and_deduplicates() {
        let home = tempdir().unwrap();
        let inst = home.path().join("instances");
        fs::create_dir_all(&inst).unwrap();
        fs::write(
            inst.join("chat-harness-8081-100.json"),
            r#"{"type":"chat-harness","port":8081,"pid":100,"startedAt":"2026-12-30T01:00:00Z"}"#,
        )
        .unwrap();
        fs::write(
            inst.join("kompile-app-chat-8081-101.json"),
            r#"{"type":"kompile-app-chat","port":8081,"pid":101,"startedAt":"2026-12-30T01:30:00Z"}"#,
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
        assert_eq!(urls[1].1, 101);
    }

    #[test]
    fn probes_live_local_setup_status_via_localhost_on_ipv4_listener() {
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
        // Register as http://localhost:<port> (exact format HarnessInstanceRegistrar writes)
        // to prove dual-stack probe attaches even when OS DNS puts ::1 ahead of 127.0.0.1.
        fs::write(
            inst.join(format!("chat-harness-{port}-999.json")),
            format!(
                r#"{{"type":"chat-harness","port":{port},"pid":999,"url":"http://localhost:{port}","startedAt":"2026-12-30T04:00:00Z"}}"#
            ),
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
        .expect("should attach to live registered web harness over localhost->127.0.0.1");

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
    fn extracts_local_url_from_explicit_url_and_tomcat_log_lines() {
        let dir = tempdir().unwrap();
        let log1 = dir.path().join("launch1.log");
        fs::write(
            &log1,
            "Starting...\nKompile Web Harness listening on http://127.0.0.1:41523/#/chat\n",
        )
        .unwrap();
        assert_eq!(
            extract_local_url_from_log(&log1).as_deref(),
            Some("http://127.0.0.1:41523")
        );

        let log2 = dir.path().join("launch2.log");
        fs::write(
            &log2,
            "2026-12-31T13:24:19.207+09:00  INFO 4065524 --- [kompile-chat-harness] o.s.b.w.embedded.tomcat.TomcatWebServer  : Tomcat started on port 34379 (http) with context path ''\n",
        )
        .unwrap();
        assert_eq!(
            extract_local_url_from_log(&log2).as_deref(),
            Some("http://127.0.0.1:34379")
        );
    }

    #[test]
    fn saves_and_loads_custom_kompile_home_override() {
        let cfg_dir = tempdir().unwrap();
        let custom = tempdir().unwrap();
        DesktopConfig::save_kompile_home_override(cfg_dir.path(), custom.path()).unwrap();
        let loaded = DesktopConfig::load(cfg_dir.path());
        assert_eq!(
            loaded.kompile_home.as_deref(),
            Some(custom.path().to_str().unwrap())
        );
    }
}

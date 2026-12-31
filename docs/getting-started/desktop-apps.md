---
title: Desktop Apps (Tauri v2 & Thin Electron)
description: Overview, version comparison, downloads, configuration, and lifecycle of Kompile's minimal desktop wrappers (Tauri v2 and Thin Electron, in thin and bundled flavors) for macOS, Windows, and Linux.
---

# Kompile Desktop Apps (Tauri v2 & Thin Electron)

Kompile ships native desktop wrappers for **macOS (Apple Silicon)**, **Windows (x64)**, and **Linux (x64)** that wrap the existing **[Web Harness](/concepts/web-harness)** without duplicating a single line of agent, tool, permission, or PTY logic.

Every prompt, [Enforcer](/concepts/enforcer) rule, [Judge](/concepts/judge) verdict, subagent budget, and terminal session still executes inside the real `kompile` CLI harness (`CLI-as-Authority`). The desktop app is strictly a thin native shell (~400–600 lines) adding OS integration that a browser tab cannot provide: **system tray, global summon shortcut (`Cmd/Ctrl+Shift+K`), native OS folder picker, secondary companion windows (`:8082`/`:8083`/`:8084`/`:8090`), native notifications, `kompile://` deep links, and clean local harness lifecycle management**.

> [!TIP]
> **Looking for terminal-only or browser-only workflows?** See **[CLI vs. Web Harness](./cli-vs-web.md)**. All three surfaces — CLI (`kompile chat`), Browser (`kompile chat --web`), and Desktop Apps — share the exact same `~/.kompile` home directory, credentials, sessions, memory, peers, and project workspaces.

---

## Which version should you choose?

Kompile publishes desktop installers along **two independent axes**:

1. **Desktop shell engine**: **Tauri v2** *(lightweight OS WebView — recommended default)* vs. **Thin Electron** *(bundled Chromium with guaranteed Linux WebGPU parity)*.
2. **Harness packaging**: **`thin`** *(uses your existing `~/.kompile` install)* vs. **`bundled`** *(standalone installer with `cli-harness-any` embedded inside the app)*.

### Shell comparison: Tauri v2 vs. Thin Electron

| Dimension | Tauri v2 (`tauri`) — Recommended default | Thin Electron (`electron`) — Chromium & WebGPU parity |
|---|---|---|
| **Rendering engine** | OS-native WebView: `WKWebView` (macOS), `WebView2` / Edge (Windows), `WebKitGTK` (Linux) | Bundled Chromium 35 (`contextIsolation: true`, `sandbox: true`, zero Node backend logic, zero `node-pty`) |
| **Thin installer size** | **2.3–3.9 MB** (`.exe`, `.msi`, `.dmg`, `.deb`, `.rpm`); 82 MB Linux `.AppImage` | **78–117 MB** (`.deb`, `.rpm`, `.exe`, `.dmg`, `.AppImage`, `.zip`) |
| **Measured Linux RSS** | **~530 MB** across 4 processes (native dark titlebar, no extra chrome) | **~840 MB** across 9 processes (`autoHideMenuBar: true`, dark theme) |
| **In-app Browser WebGPU Runner (`/models`)** | Works on macOS (`WKWebView`) & Windows (`WebView2`). **Linux `WebKitGTK` lacks `navigator.gpu`** — the WebGPU guide automatically shows a one-click **Open in Browser** button. | **Guaranteed WebGPU across Linux, macOS, and Windows** (`--enable-unsafe-webgpu` + Linux Vulkan/Skia flags enabled out of the box) |
| **Best for** | Daily driver on macOS, Windows, and Linux; smallest footprint and fastest startup | Linux desktop users running the in-app **Browser WebGPU Runner** (`/models`), or teams wanting 100% identical Chromium rendering everywhere |

### Packaging comparison: `thin` vs. `bundled`

| Flavor | What's inside | How updates work | Best for |
|---|---|---|---|
| **`thin`** | Desktop shell only (no Java/harness binaries bundled). Attaches to a running `kompile chat --web` or spawns your existing `~/.kompile` install. | Running `kompile update` automatically upgrades the backend harness without reinstalling the desktop app. | Existing Kompile CLI users, developers, and anyone who wants tiny 2–4 MB installers. |
| **`bundled`** | Desktop shell **plus** `cli-harness-any` (`kompile-chat-harness.jar` + `kompile-cli.jar` + launchers) under `resources/harness/`. Still shares `~/.kompile` for sessions, credentials, and memory. | Uses an existing `~/.kompile` install if present (`harnessSource: "auto"`), and falls back to its bundled harness automatically on fresh machines. | Fresh workstations, non-CLI users, or zero-terminal onboarding. |

---

## Downloads (`v0.1.0-rc.3`)

Every installer on **[GitHub Releases (`v0.1.0-rc.3`)](https://github.com/GetKompile/kompile/releases/tag/v0.1.0-rc.3)** ships with a matching `.sha256` checksum file (and is mirrored to Cloudflare R2).

### Tauri v2 (Lightweight OS WebView — Recommended)

| Platform | `thin` (Existing `~/.kompile`) | `bundled` (Standalone with sidecar harness) |
|---|---|---|
| **macOS ARM64** | [`kompile-desktop-0.1.0-rc.3-tauri-macos-arm64-thin.dmg`](https://github.com/GetKompile/kompile/releases/download/v0.1.0-rc.3/kompile-desktop-0.1.0-rc.3-tauri-macos-arm64-thin.dmg) (2.7 MB) | [`kompile-desktop-0.1.0-rc.3-tauri-macos-arm64-bundled.dmg`](https://github.com/GetKompile/kompile/releases/download/v0.1.0-rc.3/kompile-desktop-0.1.0-rc.3-tauri-macos-arm64-bundled.dmg) (117 MB) |
| **Windows x64** | [`.exe` NSIS](https://github.com/GetKompile/kompile/releases/download/v0.1.0-rc.3/kompile-desktop-0.1.0-rc.3-tauri-windows-x64-thin.exe) (2.3 MB) · [`.msi`](https://github.com/GetKompile/kompile/releases/download/v0.1.0-rc.3/kompile-desktop-0.1.0-rc.3-tauri-windows-x64-thin.msi) (3.3 MB) | [`.exe` NSIS](https://github.com/GetKompile/kompile/releases/download/v0.1.0-rc.3/kompile-desktop-0.1.0-rc.3-tauri-windows-x64-bundled.exe) (116 MB) · [`.msi`](https://github.com/GetKompile/kompile/releases/download/v0.1.0-rc.3/kompile-desktop-0.1.0-rc.3-tauri-windows-x64-bundled.msi) (117 MB) |
| **Linux x64** | [`.deb`](https://github.com/GetKompile/kompile/releases/download/v0.1.0-rc.3/kompile-desktop-0.1.0-rc.3-tauri-linux-x64-thin.deb) (3.9 MB) · [`.rpm`](https://github.com/GetKompile/kompile/releases/download/v0.1.0-rc.3/kompile-desktop-0.1.0-rc.3-tauri-linux-x64-thin.rpm) · [`.AppImage`](https://github.com/GetKompile/kompile/releases/download/v0.1.0-rc.3/kompile-desktop-0.1.0-rc.3-tauri-linux-x64-thin.AppImage) (82 MB) | [`.deb`](https://github.com/GetKompile/kompile/releases/download/v0.1.0-rc.3/kompile-desktop-0.1.0-rc.3-tauri-linux-x64-bundled.deb) (118 MB) · [`.rpm`](https://github.com/GetKompile/kompile/releases/download/v0.1.0-rc.3/kompile-desktop-0.1.0-rc.3-tauri-linux-x64-bundled.rpm) · [`.AppImage`](https://github.com/GetKompile/kompile/releases/download/v0.1.0-rc.3/kompile-desktop-0.1.0-rc.3-tauri-linux-x64-bundled.AppImage) (196 MB) |

### Thin Electron (Guaranteed Chromium & Linux WebGPU Parity)

| Platform | `thin` (Existing `~/.kompile`) | `bundled` (Standalone with sidecar harness) |
|---|---|---|
| **Linux x64** | [`.deb`](https://github.com/GetKompile/kompile/releases/download/v0.1.0-rc.3/kompile-desktop-0.1.0-rc.3-electron-linux-x64-thin.deb) (78 MB) · [`.rpm`](https://github.com/GetKompile/kompile/releases/download/v0.1.0-rc.3/kompile-desktop-0.1.0-rc.3-electron-linux-x64-thin.rpm) · [`.AppImage`](https://github.com/GetKompile/kompile/releases/download/v0.1.0-rc.3/kompile-desktop-0.1.0-rc.3-electron-linux-x64-thin.AppImage) (113 MB) | [`.deb`](https://github.com/GetKompile/kompile/releases/download/v0.1.0-rc.3/kompile-desktop-0.1.0-rc.3-electron-linux-x64-bundled.deb) (165 MB) · [`.rpm`](https://github.com/GetKompile/kompile/releases/download/v0.1.0-rc.3/kompile-desktop-0.1.0-rc.3-electron-linux-x64-bundled.rpm) · [`.AppImage`](https://github.com/GetKompile/kompile/releases/download/v0.1.0-rc.3/kompile-desktop-0.1.0-rc.3-electron-linux-x64-bundled.AppImage) (227 MB) |
| **macOS ARM64** | [`.dmg`](https://github.com/GetKompile/kompile/releases/download/v0.1.0-rc.3/kompile-desktop-0.1.0-rc.3-electron-macos-arm64-thin.dmg) (105 MB) · [`.zip`](https://github.com/GetKompile/kompile/releases/download/v0.1.0-rc.3/kompile-desktop-0.1.0-rc.3-electron-macos-arm64-thin.zip) (102 MB) | [`.dmg`](https://github.com/GetKompile/kompile/releases/download/v0.1.0-rc.3/kompile-desktop-0.1.0-rc.3-electron-macos-arm64-bundled.dmg) (220 MB) · [`.zip`](https://github.com/GetKompile/kompile/releases/download/v0.1.0-rc.3/kompile-desktop-0.1.0-rc.3-electron-macos-arm64-bundled.zip) (216 MB) |
| **Windows x64** | [`.exe` NSIS](https://github.com/GetKompile/kompile/releases/download/v0.1.0-rc.3/kompile-desktop-0.1.0-rc.3-electron-windows-x64-thin.exe) (86 MB) · [`.zip`](https://github.com/GetKompile/kompile/releases/download/v0.1.0-rc.3/kompile-desktop-0.1.0-rc.3-electron-windows-x64-thin.zip) (117 MB) | [`.exe` NSIS](https://github.com/GetKompile/kompile/releases/download/v0.1.0-rc.3/kompile-desktop-0.1.0-rc.3-electron-windows-x64-bundled.exe) (199 MB) · [`.zip`](https://github.com/GetKompile/kompile/releases/download/v0.1.0-rc.3/kompile-desktop-0.1.0-rc.3-electron-windows-x64-bundled.zip) (231 MB) |

### Verify checksums before running

```bash
# Example: Linux Tauri v2 thin AppImage
curl -fLO https://github.com/GetKompile/kompile/releases/download/v0.1.0-rc.3/kompile-desktop-0.1.0-rc.3-tauri-linux-x64-thin.AppImage
curl -fLO https://github.com/GetKompile/kompile/releases/download/v0.1.0-rc.3/kompile-desktop-0.1.0-rc.3-tauri-linux-x64-thin.AppImage.sha256
sha256sum -c kompile-desktop-0.1.0-rc.3-tauri-linux-x64-thin.AppImage.sha256
chmod +x kompile-desktop-0.1.0-rc.3-tauri-linux-x64-thin.AppImage
```

---

## How it works (same CLI-as-Authority architecture)

```mermaid
flowchart LR
    SHELL["Desktop Shell\n(Tauri v2 or Thin Electron)\nTray • Global Hotkey • Native Picker\nCompanion Windows • kompile://"] <-->|"http://127.0.0.1:<port>\n+ window.__KOMPILE_DESKTOP__"| WEB["kompile-app-chat-harness\nAngular Web Harness SPA\nSSE Replay • PTY4J Terminal"]
    WEB <-->|"web-json / stream-json\n+ live controls"| CLI["kompile CLI Harness\nEnforcer • Judge • Permissions\nSubagents • MCP • Peers • Local Serving"]
```

Both desktop shells inject the exact same 7-method `window.__KOMPILE_DESKTOP__` contract (`pickDirectory`, `openExternal`, `openCompanionWindow`, `notify`, `getHarnessInfo`, `restartHarness`) consumed optionally by Angular's `DesktopBridgeService`:

- **Native OS folder picker**: Clicking **Connect project directory…** opens the OS file dialog directly in desktop mode (plain browsers keep the built-in host-folder browser modal).
- **Companion app windows**: Clicking running companion tabs (**Crawl Manager `:8082`**, **Contextual Intelligence `:8083`**, **Coding Tools `:8084`**, **Kourier `:8085`**, **Model Staging `:8090`**) opens them in dedicated desktop windows instead of kicking out to an external browser.
- **External links & OAuth**: Non-loopback URLs always open in your default OS browser. On Linux Tauri (`WebKitGTK`), the WebGPU setup card also offers a one-click **Open in Browser** fallback.
- **Loopback-scoped security**: Tauri v2's capability policy (`capabilities/default.json`) allows desktop IPC strictly on `http://127.0.0.1:*` and `http://localhost:*`; Thin Electron runs with `contextIsolation: true`, `nodeIntegration: false`, and `sandbox: true`.

---

## Harness resolution & lifecycle

Both shells run an identical, deterministic startup sequence:

1. **Explicit URL override**: `--url <url>` or `KOMPILE_CHAT_URL` attaches directly (`ownership = External`, never terminated on quit).
2. **Attach to live local harness** *(default `attachIfRunning: true`)*: Scans `<KOMPILE_HOME>/instances/*.json` for live `chat-harness`, `chat`, or `kompile-app-chat-harness` entries answering `GET /api/setup/status` → attaches cleanly without spawning a duplicate server (`ownership = External`).
3. **Spawn local harness** *(controlled by `harnessSource`: `"auto"` | `"existing"` | `"bundled"`, default `"auto"`)*:
   - **`existing`**: `<KOMPILE_HOME>/bin/kompile-chat` or `kompile-chat-harness` → `<KOMPILE_HOME>/bin/kompile chat --web --web-port 0` → `kompile` on `PATH` → `<KOMPILE_HOME>/lib/kompile-chat-harness.jar`.
   - **`bundled`**: Sidecar binaries/JARs inside `resources/harness/` (still pointing `KOMPILE_HOME` at `~/.kompile` so all state is shared).
   - **`auto`**: Tries `existing` first (so `kompile update` automatically upgrades your desktop backend), then falls back to `bundled`.
4. **Loopback-only binding & owned-only teardown**:
   - Spawned harnesses bind `127.0.0.1` on an ephemeral port (`0`) unless `--allow-lan` / `allowLan: true` is configured.
   - Closing the window minimizes to the system tray when `keepInTray: true`. Choosing **Quit Kompile** gracefully stops (`SIGTERM`, 5 s grace) **only** a process spawned by the desktop app — externally attached terminal sessions (`kompile chat --web`) are never touched.

---

## Configuration & CLI flags

Create or edit `~/.kompile/desktop-config.json` (shared by both Tauri v2 and Thin Electron):

```json
{
  "attachIfRunning": true,
  "harnessSource": "auto",
  "allowLan": false,
  "keepInTray": true,
  "globalShortcut": "CmdOrCtrl+Shift+K"
}
```

| CLI Flag | Environment Variable | What it does |
|---|---|---|
| `--url <url>` | `KOMPILE_CHAT_URL` | Attach directly to a specific Web Harness URL |
| `--isolated` / `--no-attach` | — | Skip attaching to any already-running `:8081` instance; spawn a dedicated ephemeral loopback harness |
| `--source=auto\|existing\|bundled` | `KOMPILE_DESKTOP_SOURCE` | Override harness resolution source |
| `--kompile-home <dir>` | `KOMPILE_HOME` | Point at an alternate Kompile home directory |
| `--allow-lan` | — | Bind a spawned harness on `0.0.0.0` instead of `127.0.0.1` |

---

## Platform install notes

### Linux (`.deb`, `.rpm`, & `.AppImage`)

- **Debian / Ubuntu (`.deb`)**: Install directly with `sudo apt install ./kompile-desktop-0.1.0-rc.3-tauri-linux-x64-thin.deb` (or the `electron` `.deb` for WebGPU parity).
- **Fedora / RHEL / openSUSE (`.rpm`)**: Install directly with `sudo dnf install ./kompile-desktop-0.1.0-rc.3-tauri-linux-x64-thin.rpm` (or `sudo rpm -Uvh ...`, or the `electron` `.rpm` for WebGPU parity).
- **Universal Linux (`.AppImage`)**: Make executable (`chmod +x *.AppImage`) and run directly, or place under `~/Applications/Kompile/` with a desktop launcher in `~/.local/share/applications/kompile-desktop.desktop`:

```ini
[Desktop Entry]
Type=Application
Name=Kompile
Comment=Kompile AI Desktop Harness
Exec=/home/<user>/Applications/Kompile/kompile-desktop-0.1.0-rc.3-tauri-linux-x64-thin.AppImage %U
Icon=kompile-desktop
Terminal=false
Categories=Development;Utility;
MimeType=x-scheme-handler/kompile;
StartupNotify=true
StartupWMClass=kompile-desktop
```

*(For the Thin Electron AppImage, use `StartupWMClass=kompile-desktop-electron`.)*

### macOS (Apple Silicon)

Prerelease `.dmg` installers are currently unsigned. After dragging **Kompile.app** to `/Applications`, if macOS Gatekeeper warns on first launch, right-click → **Open** (or run `xattr -dr com.apple.quarantine /Applications/Kompile.app`).

### Windows (x64)

Windows 10/11 includes Edge `WebView2` for Tauri v2 automatically. If Windows SmartScreen prompts on an unsigned prerelease `.exe`/`.msi`, click **More info → Run anyway**.

---

## Building from source

Both shells live under [`kompile-desktop/`](https://github.com/GetKompile/kompile/tree/main/kompile-desktop) and are built in CI by [`.github/workflows/build-desktop.yml`](https://github.com/GetKompile/kompile/blob/main/.github/workflows/build-desktop.yml):

```bash
# Stage thin (empty sidecar) or bundled (copy from ~/.kompile or dist dir)
./kompile-desktop/scripts/stage-harness.sh --mode thin
./kompile-desktop/scripts/stage-harness.sh --mode bundled --from ~/.kompile

# Tauri v2 pure-Rust supervisor tests (works on headless Linux without GTK/WebKit headers)
cd kompile-desktop/tauri && cargo test -p kompile-harness-supervisor

# Thin Electron TypeScript tests & Linux package
cd kompile-desktop/electron && npm install && npm test && npm run dist:linux
```

---

## Related guides

- **[Installation & Updates](./installation.md)** — CLI install script, `kompile update`, Docker, and Mobile Phone Harnesses
- **[CLI vs. Web Harness](./cli-vs-web.md)** — Comparing terminal, browser, and desktop workflows
- **[The Web Harness](/concepts/web-harness)** — All ten workspace tabs, bidirectional 3rd-party sessions, SSE replay, and live controls
- **[Browser WebGPU Runner](/local-models/webgpu-browser-runner)** — Running local LLMs in-browser via WebGPU (works natively inside Thin Electron on Linux)
- **[Modular Companion Apps](./companion-modules.md)** — Installing `:8082`, `:8083`, `:8084`, and `:8090` companion apps that open in desktop windows

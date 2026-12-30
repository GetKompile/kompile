# Kompile Desktop Wrappers (Tauri v2 + Thin Electron)

Minimal desktop wrappers around Kompile's existing **CLI-as-Authority** Web Harness (`kompile-app-chat-harness` + `kompile-app-ui:chat`).

Neither wrapper duplicates agent logic, tool execution, Enforcer/Judge policies, or PTY code—everything runs in the real Kompile CLI & Web Harness.

## Shells

| Directory | Engine | Best For |
|---|---|---|
| `kompile-desktop/tauri/` | **Tauri v2 (Rust + OS WebView)** | Default lightweight desktop app for **macOS (`WKWebView`), Windows (`WebView2`), and Linux (`WebKitGTK`)** (~10 MB shell) |
| `kompile-desktop/electron/` | **Thin Electron (Chromium)** | **Guaranteed Chromium & Linux WebGPU parity** (`/models` WebGPU Runner, Vulkan/WebGPU flags enabled out of the box) |

Both shells expose the exact same 7-method `window.__KOMPILE_DESKTOP__` contract ([shared/desktop-bridge.d.ts](shared/desktop-bridge.d.ts)) consumed optionally by Angular's `DesktopBridgeService` (complete no-op in plain browsers).

## Harness Resolution (Existing Install + Bundled Sidecar)

Both wrappers share one deterministic resolution order:

1. **Explicit URL**: `--url <url>` or `KOMPILE_CHAT_URL` → attach externally (never killed on quit).
2. **Live local instance** (`attachIfRunning: true`, default): scans `<KOMPILE_HOME>/instances/*.json` for live `chat-harness`/`chat` instances answering `GET /api/setup/status` → attaches externally without spawning a second server.
3. **Spawn local harness** (`harnessSource: "auto" | "existing" | "bundled"`, default `"auto"`):
   - **`existing`**: `<KOMPILE_HOME>/bin/kompile-chat` or `kompile-chat-harness` → `<KOMPILE_HOME>/bin/kompile chat --web --web-port 0` → `PATH` `kompile` → `lib/kompile-chat-harness.jar`.
   - **`bundled`**: sidecar binaries/JARs under `resources/harness/` (shares `~/.kompile` so sessions, peers, memory, and credentials stay unified with CLI/browser).
   - **`auto`**: tries `existing` first (so CLI upgrades automatically upgrade the desktop backend), then falls back to `bundled`.

Override defaults in `~/.kompile/desktop-config.json`:

```json
{
  "attachIfRunning": true,
  "harnessSource": "auto",
  "allowLan": false,
  "keepInTray": true,
  "globalShortcut": "CmdOrCtrl+Shift+K"
}
```

CLI flags: `--url <url>`, `--isolated` (skip attaching to existing live instance), `--source=auto|existing|bundled`, `--kompile-home <dir>`, `--allow-lan`.

## Local Development & Packaging

### Thin vs. Bundled Staging

```bash
# Thin desktop app (attaches to or launches existing ~/.kompile install)
./kompile-desktop/scripts/stage-harness.sh --mode thin

# Bundled standalone desktop app (stages binaries/JARs from ~/.kompile or a dist folder)
./kompile-desktop/scripts/stage-harness.sh --mode bundled --from ~/.kompile
```

### Tauri v2 (`kompile-desktop/tauri/`)

```bash
# Run pure-Rust supervisor tests (works on headless Linux without GTK/WebKit headers)
cd kompile-desktop/tauri
cargo test -p kompile-harness-supervisor

# Build Tauri desktop bundle (requires OS WebView dev deps + tauri-cli)
cargo tauri build
```

### Thin Electron (`kompile-desktop/electron/`)

```bash
cd kompile-desktop/electron
npm install
npm test          # TypeScript compile + Node unit tests for harness supervisor
npm start         # Launch thin Electron wrapper locally
npm run dist:linux
```

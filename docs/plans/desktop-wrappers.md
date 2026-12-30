# Kompile Desktop Wrappers Plan (Tauri v2 + Thin Electron)

## Goal

Provide minimal, zero-duplication desktop wrappers around Kompile's existing **CLI-as-Authority** Web Harness (`kompile-app-chat-harness` + `kompile-app-ui:chat`) with:

1. **Primary lightweight desktop shell (`kompile-desktop/tauri/`)**: Tauri v2 (Rust) targeting **macOS (`WKWebView`), Windows (`WebView2`), and Linux (`WebKitGTK`)**.
2. **Thin Chromium desktop shell (`kompile-desktop/electron/`)**: Minimal Electron wrapper for **guaranteed Chromium + Linux WebGPU parity** (and optional macOS/Windows builds), zero Node backend logic and zero `node-pty`.
3. **Both bundled and existing installs supported** in both shells with one identical deterministic resolution order and configuration schema (`~/.kompile/desktop-config.json`).

## Architecture & Invariants

- **CLI-as-Authority unchanged**: Neither shell runs agent turns, tool calls, Enforcer rules, Judge checks, or PTY backends. Everything executes inside the real `kompile` CLI harness and `kompile-app-chat-harness`.
- **One shared frontend contract (`window.__KOMPILE_DESKTOP__`)**: Defined in `kompile-desktop/shared/desktop-bridge.d.ts` and exposed identically by `tauri/src/preload.js` and `electron/src/preload.ts`. Plain browsers see `undefined` and behave identically to `kompile chat --web`.
- **Deterministic harness resolution** (aligned with `WebHarnessLauncher.java` and `HarnessInstanceRegistrar.java`):
  1. Explicit URL override (`--url <url>` or `KOMPILE_CHAT_URL`) -> attach (`ownership = External`).
  2. Live local instance discovery (`~/.kompile/instances/*.json` where `type` is `chat-harness` or `chat` and `GET /api/setup/status` responds `200`, when `attachIfRunning: true`) -> attach (`ownership = External`).
  3. Spawn local harness according to `harnessSource` (`auto` | `existing` | `bundled`, default `auto` = existing first, bundled fallback):
     - **Existing install**: `<KOMPILE_HOME>/bin/kompile-chat` or `bin/kompile-chat-harness` (GraalVM native binary) -> else `<KOMPILE_HOME>/bin/kompile` or `PATH` `kompile chat --web --web-port 0`.
     - **Bundled sidecar** (`resources/harness/`): bundled native `kompile-chat` / `kompile-chat-harness` -> else bundled `kompile-chat-harness.jar` launched with bundled/system `java`, sharing `KOMPILE_HOME` (`~/.kompile`) and exporting `KOMPILE_CLI_BINARY` when a bundled `kompile` CLI is present.
  4. Loopback-only by default (`127.0.0.1` on an ephemeral port `0`), unless `allowLan: true`.
  5. Clean teardown: only processes spawned by the desktop shell (`ownership = Spawned`) are stopped on quit; externally attached harnesses are never killed.

## Phases

1. **Phase 1 — Shared contract, splash UI, and optional Angular `DesktopBridgeService`**:
   - `kompile-desktop/shared/desktop-bridge.d.ts`, `splash.html`, icons.
   - `DesktopBridgeService` in `kompile-ui-shared` + unit tests (`desktop-bridge.service.spec.ts`).
   - Minimal optional hooks in `AppShellComponent` (open companion `:8082`/`:8083`/`:8084`/`:8090` in desktop companion windows), `ChatWorkspaceComponent` (native OS folder picker), and `WebGpuSetupGuideComponent` (one-click "Open in System Browser" fallback when running on Tauri without `navigator.gpu`).
2. **Phase 2 — Tauri v2 wrapper (`kompile-desktop/tauri/`)**:
   - Rust supervisor (`harness.rs`), bridge commands (`bridge.rs`), window/tray/shortcut/single-instance/deep-link setup (`main.rs`), `preload.js`, `tauri.conf.json`, and Rust unit tests (`cargo test`).
3. **Phase 3 — Thin Electron wrapper (`kompile-desktop/electron/`)**:
   - TypeScript supervisor (`harness.ts`), `main.ts`, `preload.ts`, `electron-builder.yml`, Chromium WebGPU flags, and Node unit tests (`npm test`).
4. **Phase 4 — Staging scripts & CI workflow**:
   - `kompile-desktop/scripts/stage-harness.sh` and `stage-harness.ps1` (`--mode thin` / `--mode bundled`).
   - `.github/workflows/build-desktop.yml` building macOS/Windows/Linux artifacts for Tauri v2 and thin Electron in both thin and bundled modes.

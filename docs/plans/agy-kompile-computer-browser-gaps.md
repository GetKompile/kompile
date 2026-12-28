# Implementation Plan: Zero-Hack Cross-Platform Computer Use (`agy` ↔ `kompile`)

## Goal
Make Kompile's Computer Use stack (`computer`, `browser`, `phone`) work out of the box across **Linux, macOS, Windows, Android, and `agy`** with zero manual hacks:
- `agy` can **see** screenshots from `computer`/`browser`/`phone` and has `mcp_kompile_computer` & `mcp_kompile_phone` declared eagerly alongside `mcp_kompile_browser`.
- `browser` can **spawn Chrome/Chromium/Edge/Brave itself** on Linux, macOS, and Windows with a persistent profile (`~/.kompile/browser-profile`) and safe `TMPDIR`, list/switch/open/close tabs across profiles, and never get hijacked by Chrome extension offscreen documents.
- `computer` handles HiDPI/Retina scaling accurately across Linux/macOS/Windows and surfaces clear Wayland / macOS permission diagnostics in `status()`.
- `phone` auto-discovers `adb` across standard Linux/macOS/Windows Android SDK paths even when `adb` is not on `PATH`.

---

## Minimal Unavoidable OS Prerequisites (User-Side Only)
These are OS security boundaries no tool can bypass:
- **Linux (X11):** None — works out of the box. *(Wayland requires XWayland or `grim`+`ydotool`/desktop portal.)*
- **macOS:** One-time System Settings → Privacy & Security → grant **Screen Recording** and **Accessibility** to the terminal/Kompile app.
- **Windows:** None for standard desktop apps (non-elevated sessions cannot drive UAC-elevated windows).
- **Android:** One-time enable **Developer Options → USB/Wireless Debugging** (or run an Android emulator) with `adb` installed.
- **Browser:** Zero manual CLI flags — `browser action=launch` spawns Chrome automatically with a persistent `~/.kompile/browser-profile` (sign in once, stays logged in across sessions), or attaches to an existing Chrome started with `--remote-debugging-port=9222`.

---

## Proposed Changes

### 1. Fix `agy` Screenshot Vision Deadlock (`kompile-cli-common`)
#### [MODIFY] `kompile-cli/kompile-cli-common/src/main/java/ai/kompile/cli/common/agent/acp/AgyNativeToolGuard.java`
- Replace the unconditional `cat deny-read_file.json` / `cat deny-view_file.json` PreToolUse hook with `read-file-guard.sh` (POSIX) / `read-file-guard.cmd` (Windows):
  - Allow `read_file`/`view_file` when target path (`Path`, `file_path`, `AbsolutePath`, `TargetFile`, `path`) ends in a binary multimodal media extension (`.png`, `.jpg`, `.jpeg`, `.webp`, `.gif`, `.heic`, `.heif`, `.pdf`, `.mp3`, `.wav`, `.m4a`, `.mp4`, `.webm`).
  - Continue denying all text/code/markdown/JSON/SVG files with `deny-read_file.json` / `deny-view_file.json`.
- In `brain-guard.sh` / `brain-guard.cmd`:
  - Keep blocking all reads/lists/searches/writes/shell commands on `antigravity(-cli)?/brain` (notes, artifacts, plans, walkthroughs, transcripts).
  - Narrowly exempt `read_file`/`view_file` targeting `antigravity(-cli)?/brain/[^/]+/\.system_generated/steps/[0-9]+/media_[0-9]+\.(png|jpe?g|webp|gif|heic|heif|mp3|wav|m4a|mp4|webm|pdf)` so `agy` can view its own offloaded MCP screenshot attachments.
- Update `routingNote()` (`AGENTS.md`) to document:
  - `mcp_kompile_computer`, `mcp_kompile_browser`, and `mcp_kompile_phone`.
  - Using `read_file` to inspect screenshots saved by `computer`/`browser`/`phone` or offloaded `media_*` image files.

#### [MODIFY] `kompile-cli/kompile-cli-common/src/test/java/ai/kompile/cli/common/agent/acp/AgyNativeToolGuardTest.java`
- Test that `read_file`/`view_file` deny `.java`/`.md`/`.json`/`.svg` and allow `.png`/`.jpg`/`.webp`/`.pdf`/`.mp4`.
- Test that `brain-guard` blocks `brain/<id>/notes.md`, `plan.md`, `transcript.jsonl`, and `mcp_kompile_read` on brain paths, while allowing `read_file` on `brain/<id>/.system_generated/steps/327/media_0.jpg`.

---

### 2. Declare `computer` & `phone` Eagerly in `agy` (`kompile-cli-main`)
#### [MODIFY] `kompile-cli/kompile-cli-main/src/main/java/ai/kompile/cli/main/chat/mcp/McpToolInjection.java`
- In `writeAgyConfig(...)`, mark `"computer"` and `"phone"` as `eager: true` alongside `AgyNativeToolGuard.kompileTools()` and `memory`.

#### [MODIFY] `kompile-cli/kompile-cli-main/src/test/java/ai/kompile/cli/main/chat/mcp/McpToolInjectionTest.java`
- Assert `computer` and `phone` are marked `eager: true`.

---

### 3. Self-Launching, Multi-Tab, Extension-Proof `BrowserTool` (`kompile-cli-main`)
#### [MODIFY] `kompile-cli/kompile-cli-main/src/main/java/ai/kompile/cli/main/chat/tools/BrowserTool.java`
- **Add `action="launch"` (zero-hack cross-platform browser spawner)**:
  - Auto-discover Chromium-family browsers across:
    - **Linux:** `google-chrome`, `google-chrome-stable`, `chromium`, `chromium-browser`, `brave-browser`, `microsoft-edge`
    - **macOS:** `/Applications/Google Chrome.app/Contents/MacOS/Google Chrome`, Chromium, Brave, Edge
    - **Windows:** `%ProgramFiles%\Google\Chrome\Application\chrome.exe`, `%ProgramFiles(x86)%`, `%LOCALAPPDATA%`, Edge, Brave
  - If CDP is already reachable on the target port, return immediately (`browser: already connected`) instead of spawning a duplicate.
  - Launch with `--remote-debugging-port=<port>`, `--remote-allow-origins=*`, `--no-first-run`, `--no-default-browser-check`, optional `--headless=new` (default visible when desktop is available, headless if requested or `GraphicsEnvironment.isHeadless()`), persistent `--user-data-dir=~/.kompile/browser-profile` (overridable via `user_data_dir`), and optional initial `url`.
  - On Unix, force `TMPDIR=/tmp` (and `TMP`/`TEMP`) if the inherited `TMPDIR` exceeds 60 chars so Chrome's `SingletonSocket` never overflows Linux's 108-byte `sun_path` limit (`SIGTRAP 133`).
  - Poll `/json/version` up to ~8s until CDP is live and return connection details.
- **Fix `firstPageTargetId(int port)`**:
  - Skip non-user targets (`chrome-extension://`, `devtools://`, `chrome-untrusted://`, `edge-extension://`).
  - Prefer `http://`/`https://` pages over `chrome://`/`about:`; fall back only if no web page is open.
- **Add multi-tab management**:
  - `AtomicReference<String> pinnedTargetId` + optional `target_id` parameter on any action (auto-clears if tab closes).
  - `action="tabs"` — lists all real `"page"` targets (`target_id`, `title`, `url`, active marker).
  - `action="switch_tab"` — matches `target_id` (exact/prefix) or `url` (case-insensitive URL/title substring), activates via `/json/activate/<id>`, and pins `pinnedTargetId`.
  - `action="new_tab"` — opens a new tab via `/json/new?<url>` and pins it.
  - `action="close_tab"` — closes a tab via `/json/close/<id>` and clears pin if matched.

#### [NEW] `kompile-cli/kompile-cli-main/src/test/java/ai/kompile/cli/main/chat/tools/BrowserToolTest.java`
- Test extension/devtools filtering in `firstPageTargetId`, `http/https` preference, `tabs`, `switch_tab` (by `target_id` and URL substring), `new_tab`, `close_tab`, and `launch` when CDP is already running + cross-platform candidate discovery.

---

### 4. Cross-Platform Desktop, Process & Android Polish (`kompile-cli-main`)
#### [MODIFY] `kompile-cli/kompile-cli-main/src/main/java/ai/kompile/cli/main/chat/tools/BackgroundProcessManager.java`
- Forward desktop environment variables when set (`DISPLAY`, `WAYLAND_DISPLAY`, `XAUTHORITY`, `DBUS_SESSION_BUS_ADDRESS`, `XDG_RUNTIME_DIR`).
- Protect Chrome/Chromium/Brave launches from Linux's 108-byte `SingletonSocket` limit by setting `TMPDIR=/tmp` when the command invokes a Chromium binary and the session `TMPDIR` exceeds 60 chars.

#### [MODIFY] `kompile-cli/kompile-cli-main/src/main/java/ai/kompile/cli/main/chat/tools/ComputerBackend.java`
- Detect HiDPI/Retina display transform (`GraphicsConfiguration.getDefaultTransform()`) cleanly on macOS/Windows/Linux so `status()` reports both logical/physical scale and coordinates stay accurate.
- Detect Linux Wayland (`XDG_SESSION_TYPE=wayland`) and macOS blank/permission-gated captures in `status()` with clear, actionable diagnostics (e.g., exact macOS Screen Recording / Accessibility setting or Wayland notice instead of silent failure).

#### [MODIFY] `kompile-cli/kompile-cli-main/src/main/java/ai/kompile/cli/main/chat/tools/PhoneBackend.java`
- Auto-discover `adb` from standard Android SDK paths on Linux (`~/Android/Sdk/platform-tools/adb`), macOS (`~/Library/Android/sdk/platform-tools/adb`), Windows (`%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe`), and `ANDROID_HOME` / `ANDROID_SDK_ROOT` when `adb` is not on `PATH`.

---

## Verification Plan

### Automated Tests
1. `mvn -pl kompile-cli/kompile-cli-common -Dtest=AgyNativeToolGuardTest test`
2. `mvn -pl kompile-cli/kompile-cli-main -Dtest=McpToolInjectionTest,BrowserToolTest,ComputerToolTest,PhoneToolTest test`

### Redeploy & End-to-End Verification
1. Redeploy CLI jar (`./redeploy.sh` or `./redeploy.sh --harness` — per user choice).
2. Restart `agy` session and verify:
   - `mcp_kompile_computer`, `mcp_kompile_browser`, `mcp_kompile_phone` are all Eager.
   - `mcp_kompile_computer(action="screenshot")` + `read_file` displays real desktop pixels cleanly.
   - `mcp_kompile_browser(action="tabs")` lists real tabs cleanly (no `chrome-extension://` hijack) and `action="launch"` spawns Chrome cleanly when no CDP browser is running.

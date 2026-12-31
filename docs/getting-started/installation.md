# Installation

> [!TIP]
> **Prefer not to pipe a remote script to your shell?** Follow the **[Step-by-Step Manual Install (No Script)](./manual-install.md)** to download a release archive, verify its SHA-256 checksum, extract it into `~/.kompile`, and add it to your `PATH` by hand.

## Install script (recommended)

### macOS & Linux

```bash
curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash
```

### Windows (PowerShell)

```powershell
irm https://raw.githubusercontent.com/GetKompile/kompile/main/install.ps1 | iex
```

The installer detects your OS/architecture (including Rosetta 2 on Apple Silicon), downloads the
matching distribution from [GitHub Releases](https://github.com/GetKompile/kompile/releases),
verifies its SHA-256 checksum, extracts it into your personal Kompile home folder (`~/.kompile`, or
`%USERPROFILE%\.kompile` on Windows — where Kompile keeps installed binaries, provider sign-ins,
and global defaults; see **[Projects](./projects.md)**), and adds `bin/` to your shell `PATH`
idempotently.

Override defaults with flags:

```bash
# pin a version, opt into the native binary, or skip shell PATH edits
curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash -s -- \
  --version 0.1.0-rc.3 --native --no-modify-path

# overlay a standalone companion app onto an existing cli-harness install
curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash -s -- \
  --variant contextual-intelligence

# install the full server platform instead of the default harness
curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash -s -- \
  --variant full --dir ~/.kompile
```

```powershell
# Windows: pin a version, opt into the native binary, or skip PATH edits
& ([scriptblock]::Create((irm https://raw.githubusercontent.com/GetKompile/kompile/main/install.ps1))) `
  -Version 0.1.0-rc.3 -Native -NoModifyPath
```

**Variants:** Without `--variant`, the installer installs `cli-harness` (the core CLI and Web Harness). Use `--native` / `-Native` if you prefer a standalone native binary.

Standalone **companion add-ons** can be installed anytime on top of an existing install via `kompile install <component>` or `install.sh --variant <component>` (see **[Modular Companion Apps Quickstart](./companion-modules.md)**):

- `contextual-intelligence` — `:8083` (`kompile web --app contextual-intelligence`) for Graph Explorer, Fact Sheets, GraphRAG QA, OWL RL entailment, and entity extraction controls
- `crawl-manager` — `:8082` (`kompile web --app crawl-manager`) for scheduled/batch document & connector crawl pools and shared `:8096` graph-matrix authority
- `local-runtime` — folder-local embeddings, dense search, OCR/VLMs, `.kgraph` reasoning, and local models (auto-configured for your machine)
- `model-staging` — `:8090` (`bin/kompile-model-staging`) for model downloads, format conversion, and quantization
- `pipeline-serving` *(alias: `model-serving`)* — `bin/kompile-pipeline-serving` for isolated `UnifiedPipelineDefinition` runs

For shared team deployments, pass `--variant full` (includes all server personas). Hardware-specific build variants (`cpu-intel`, `cpu-arm`, `cuda`, `amd-zluda`) are covered in **[Local Models & `local-runtime`](/local-models/)**.

Common flags (`install.sh`): `--channel <prerelease|stable>` (`--prerelease` / `--stable`), `--version <v>`,
`--variant <name>`, `--native`, `--dir <path>`, `--no-modify-path` (`KOMPILE_MODIFY_PATH=0`),
`--doctor` (run `kompile doctor` after install).

## Update an installed distribution

```bash
kompile list                           # list installed distribution and companion overlays (--all for available)
kompile update --check                 # ping for updates on the active channel
kompile update                         # update core distribution AND installed companion overlays (SHA-256 verified)
kompile update --channel stable --check # check stable releases only
kompile update channel                 # show active release channel and startup-check status
kompile update channel stable          # persist the stable channel (~/.kompile/config/update.json)
kompile update channel prerelease      # switch back to prerelease (current default)
kompile update channel --startup-check off # disable automatic startup update pings
kompile update --version 0.2.0         # select an exact release
kompile update --version 0.2.0 \
  --url file:///srv/kompile/releases   # custom mirror or local build output
kompile uninstall <component>          # remove an installed companion overlay (e.g. coding-tools, local-runtime)
```

**Release channels & startup update pings:** Kompile supports `prerelease` (the current default while
release candidates are active) and `stable` (non-prerelease versions only). You can override the channel
per command with `--channel <prerelease|stable>` (or `--prerelease` / `--stable`), via the
`KOMPILE_UPDATE_CHANNEL` environment variable, or persist it with `kompile update channel <name>`.
Interactive managed CLI sessions (`kompile chat`, interactive commands) automatically ping for updates
at most once every 24 hours in the background (cached in `~/.kompile/cache/update-check.json`, zero
startup latency, skipped in CI, non-TTY, JSON, and MCP protocol modes). Opt out with
`KOMPILE_NO_UPDATE_CHECK=1` or `kompile update channel --startup-check off`.

`kompile update` reads `.dist-info.json` from the active installation root and preserves its exact
variant, platform, backend profile, and distribution classifier. It never falls back from CUDA/ZLUDA
to CPU or from `full` to `cli-only`. Update archives require both the external SHA-256 sidecar and a
valid internal `manifest.sha256`; mutable state under `config/`, `data/`, `models/`, `components/`,
`fact-sheets/`, `archives/`, and `anserini/` is preserved. Implicit updates never downgrade; use
`--force` only to replace a locally modified managed payload or reinstall the current version.

On Windows, `kompile update` downloads, checksum-verifies, and validates the staged update in Java,
then hands off final file replacement to a detached post-exit PowerShell promoter (with backup and
automatic rollback) once the running CLI releases its file locks. Promotion logs are written to
`%USERPROFILE%\.kompile\.last-windows-update.log`. Companion overlays (`local-runtime`,
`pipeline-serving`, etc.) apply directly in Java before the base CLI swap.

The command updates complete distributions installed by this script or manually extracted from a
release archive. Other loading mechanisms retain their own lifecycle:

| How Kompile is loaded | Update action |
|---|---|
| GitHub archive / install script | `kompile update` |
| Custom HTTPS mirror or local `file:` archive directory | `kompile update --version <v> --url <base>` |
| JBang stable-JAR alias | Refresh the catalog/version reference and relaunch the alias |
| Source checkout, Maven execution, or `install.sh --dev` | Rebuild, then rerun the development install |
| Docker image | Pull the desired image/tag and recreate the container |
| Individually installed component | Reinstall that component with `kompile install ... --force` |

A CLI without managed `.dist-info.json` fails closed and prints this guidance rather than guessing
which distribution lane to install.

## Managing Kompile harness tiers & versions

### Portable JBang (default) vs. Native binary

The default `cli-harness` install downloads `cli-harness-any` (portable shaded JARs + `jbang-catalog.json`). On launch, `bin/kompile` / `bin/kompile.cmd` reuses any system or cached Java 21 runtime — or auto-bootstraps Java 21 via JBang into `~/.kompile/runtime/jbang` on first run (set `KOMPILE_NO_AUTO_JAVA=1` to disable automatic Java download).

```bash
# Default: portable JBang zero-JDK archive (cli-harness-any)
curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash

# Opt into the standalone native binary (faster cold start, lower memory)
curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash -s -- --native

# Switch back to portable JBang explicitly
curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash -s -- --jvm --force

# Run directly from GitHub Releases via JBang without installing
jbang kompile@getkompile/kompile --help
```

You can also set `KOMPILE_HARNESS_TIER=jvm` or `KOMPILE_HARNESS_TIER=native` in your environment.

### Pinning, rolling back, or running versions side by side

```bash
# Pin or switch to a specific release version
curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash -s -- \
  --version 0.1.0-rc.3 --force

# Keep an isolated test version alongside your primary ~/.kompile install
curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash -s -- \
  --version 0.1.0-rc.3 --dir ~/.kompile-rc --no-modify-path
~/.kompile-rc/bin/kompile --version

# Install directly from a local source checkout (copies latest shaded/exec JARs to lib/)
bash install.sh --dev
```

To add optional companion overlays onto an existing `cli-harness` install without reinstalling the CLI:

```bash
kompile install contextual-intelligence   # :8083 Graph Explorer, Fact Sheets, GraphRAG QA, OWL RL, extraction controls
kompile install crawl-manager             # :8082 managed document/connector crawl pool & graph-matrix authority (:8096)
kompile install local-runtime             # folder-local embeddings, dense search, .kgraph & local LLMs
kompile install model-staging             # :8090 standalone model download/conversion/staging server
kompile install pipeline-serving          # isolated UnifiedPipelineDefinition execution worker (alias: model-serving)
kompile install kompile-app               # full multi-process server stack (:8080 admin + personas)
```

Launch installed web companions directly with `kompile web --app <contextual-intelligence|crawl-manager>` (see **[Modular Companion Apps Quickstart](./companion-modules.md)**).

## Installing & managing external CLI harnesses (`/install`)

Kompile can orchestrate and inject MCP tools into external coding CLIs (**Claude Code**, **Codex**, **Gemini**, **OpenCode**, **Antigravity**, and **Pi**). Rather than repackaging those CLIs, Kompile runs each vendor's official installer from `cli-agents.json`, streams installer output directly in chat, verifies the resulting binary, and prints the vendor's sign-in command.

### In-chat `/install` command

Works inside both Standard and Passthrough `kompile chat` sessions:

```text
/install                  # list every harness with installed/missing status and open a picker
/install claude           # install Claude Code via its official installer
/install codex            # install OpenAI Codex CLI
/install opencode         # install OpenCode
/install agy              # install Antigravity CLI
/install gemini           # install Gemini CLI
/install pi               # install Pi coding agent
/install claude --force   # rerun the vendor installer to upgrade or repair an existing install
```

| Harness | Command | macOS / Linux install (`cli-agents.json`) | Windows PowerShell install | Sign-in command |
| --- | --- | --- | --- | --- |
| **Claude Code** | `claude` | `curl -fsSL https://claude.ai/install.sh \| bash` | `irm https://claude.ai/install.ps1 \| iex` | `claude auth login` |
| **Codex** | `codex` | `curl -fsSL https://chatgpt.com/codex/install.sh \| sh` | `irm https://chatgpt.com/codex/install.ps1 \| iex` | `codex login` |
| **Antigravity** | `agy` | `curl -fsSL https://antigravity.google/cli/install.sh \| bash` | `irm https://antigravity.google/cli/install.ps1 \| iex` | `kompile auth login agy` |
| **OpenCode** | `opencode` | `curl -fsSL https://opencode.ai/install \| bash` | `npm install -g opencode-ai` | `opencode auth login` |
| **Pi** | `pi` | `npm install -g @earendil-works/pi-coding-agent` | `npm install -g @earendil-works/pi-coding-agent` | `pi` |
| **Gemini** | `gemini` | `npm install -g @google/gemini-cli` | `npm install -g @google/gemini-cli` | `gemini` |

See **[Installable Client Harnesses](/concepts/installable-harnesses)** for a full overview of how Kompile drives each installed CLI as a client (first-class native/passthrough routes, MCP & tool-guard integration, and generic ACP v1 presets).

### On-demand auto-install vs. manual mode

By default, selecting or delegating to an uninstalled harness that declares a vendor installer downloads it automatically in-harness on first use. For air-gapped machines or strictly manual control, disable on-demand downloads and run `/install <agent>` only when you want to install or upgrade a CLI:

```bash
export KOMPILE_DISABLE_AUTO_INSTALL=1
# or pass JVM property: -Dkompile.harness.autoInstall=false
```

## Manual download

Download the archive for your platform from
[GitHub Releases](https://github.com/GetKompile/kompile/releases). Archives are named:

```
kompile-dist-<version>-<variant>-<release-lane>.<ext>
```

The release lane begins with `<os>-<arch>` and retains backend qualifiers when present;
for example, ROCm 10 uses
`kompile-dist-0.1.0-amd-zluda-linux-x86_64-cuda-12.9-zluda-rocm-10.0.0.tar.gz`.
Here `os` ∈ {`linux`, `macosx`, `windows`}, `arch` ∈ {`x86_64`, `arm64`}, and `ext` is
`zip` for every archive. The `cli-only` archives and the Linux x86\_64 `full` archive are also
published as `tar.gz`, which the install script prefers on Linux and macOS. For example:

| Platform / Companion | Example archive |
|---|---|
| Portable CLI Harness (any OS/arch) | `kompile-dist-0.1.0-rc.3-cli-harness-any.zip` |
| Contextual Intelligence Companion (any OS/arch) | `kompile-dist-0.1.0-rc.3-contextual-intelligence-any.tar.gz` (`.zip` also published) |
| Crawl Manager Companion | `kompile-dist-0.1.0-rc.3-crawl-manager-linux-x86_64.zip` (`linux-arm64`, `macosx-arm64`, `windows-x86_64`) |
| Model Staging Companion | `kompile-dist-0.1.0-rc.3-model-staging-linux-x86_64.zip` (`linux-arm64`, `macosx-arm64`, `windows-x86_64`) |
| Pipeline Serving Companion | `kompile-dist-0.1.0-rc.3-pipeline-serving-linux-x86_64.zip` (`linux-arm64`, `macosx-arm64`, `windows-x86_64`) |
| Native CLI Harness (Linux / macOS / Windows) | `kompile-dist-0.1.0-rc.3-cli-harness-linux-x86_64.tar.gz` (`linux-arm64`, `macosx-arm64`, `windows-x86_64.zip`) |
| Android ARM64 Package | `kompile-cli-mobile-aot-0.1.0-rc.3-android-arm64.zip` |

Extract and add `bin/` to your PATH:

```bash
tar xzf kompile-dist-*-linux-x86_64.tar.gz
export PATH="$PWD/kompile-*/bin:$PATH"

# Verify
kompile --version
```

Each archive ships a matching `.sha256`; verify with `sha256sum -c <archive>.sha256`.
For the `hosted` variant, native libraries auto-resolve from the adjacent `lib/` directory —
no environment variables or setup needed.

## Bootstrap (from source checkout)

If you are building from source, the CLI can install its own dependencies:

```bash
# Initialize Kompile directory (~/.kompile)
kompile bootstrap

# Install optional companion runtimes and dependencies
kompile install all

# Install specific components
kompile install graalvm
kompile install python
```

## Docker (GitHub Container Registry)

Official multi-architecture images (`linux/amd64` and `linux/arm64`) are published to GitHub Container Registry at **[`ghcr.io/getkompile/kompile`](https://github.com/GetKompile/kompile/pkgs/container/kompile)**:

```bash
# Pull the latest release image (or pin a version like :0.1.0-rc.3)
docker pull ghcr.io/getkompile/kompile:latest

# Run CLI in container
docker run --rm -it ghcr.io/getkompile/kompile:latest --version

# Mount your project workspace & persist Kompile state (~/.kompile)
docker run --rm -it \
  -v "$(pwd)":/workspace \
  -v kompile-home:/home/kompile/.kompile \
  ghcr.io/getkompile/kompile:latest chat

# Run the browser Web Harness on port 8081
docker run --rm -it \
  -p 8081:8081 \
  -v "$(pwd)":/workspace \
  -v kompile-home:/home/kompile/.kompile \
  ghcr.io/getkompile/kompile:latest chat --web --web-port 8081
```

For ready-to-run **Docker Compose** stacks covering **NVIDIA CUDA (`cuda-12.9` / `cuda-13.1`)**, **AMD ROCm/ZLUDA (`zluda-rocm-7.2.4` / `zluda-rocm-10.0.0`)**, **Vulkan GPUs**, **hardware-optimized presets (NVIDIA DGX Spark GB10, AMD Strix Halo `gfx1151`, RTX 5090/4090)**, **CPU `local-runtime`**, **multi-peer federated meshes (`compose.multi-peer.yml`)**, and **all Kompile sub-applications (`:8081` Web Chat, `:8082` Crawl Manager, `:8083` Contextual Intelligence, `:8084` Coding Tools, `:8090` Model Staging, optional `:8080` Admin)**, see **[Docker, GPU Compose & Mobile Phone Harnesses](./docker.md)** and [`deploy/docker-compose/`](https://github.com/GetKompile/kompile/tree/main/deploy/docker-compose).

## Desktop Apps (macOS, Windows & Linux)

If you prefer a native desktop window with a system tray icon, global shortcut (`Cmd/Ctrl+Shift+K`), native OS folder picker, and companion app windows — without duplicating any agent logic — Kompile publishes minimal wrappers around the Web Harness on **[GitHub Releases](https://github.com/GetKompile/kompile/releases)**:

- **Tauri v2 (`tauri`, recommended default):** Uses the OS WebView (`WKWebView` / `WebView2` / `WebKitGTK`) — **2.3–3.9 MB** thin installers (`.dmg`, `.exe`, `.msi`, `.deb`, `.rpm`, `.AppImage`) and lowest memory footprint.
- **Thin Electron (`electron`, WebGPU parity):** Bundles Chromium with WebGPU + Linux Vulkan flags enabled out of the box for running the in-app **Browser WebGPU Runner** (`/models`) on Linux.
- **Both `thin` (existing `~/.kompile`) and `bundled` (standalone with sidecar `cli-harness-any`)** flavors are published for every platform.

See **[Desktop Apps (Tauri v2 & Thin Electron)](./desktop-apps.md)** for the full version comparison, direct downloads, SHA-256 verification, and `~/.kompile/desktop-config.json` options.

## Mobile Phone Harnesses (Android & iOS)

Kompile also publishes native mobile harnesses on **[GitHub Releases](https://github.com/GetKompile/kompile/releases)**:

- **Standalone offline mobile graph-chat apps (`kompile-chat-local`):** Android ARM64 APKs (`android-vulkan`, `android-tensorG3`) and iOS ARM64 Metal archive (`ios-arm64-metal`) with on-device `.kgraph` reasoning and SDX LLM acceleration — see **[Mobile Phone Harnesses](./docker.md#_5-mobile-phone-harnesses-android-ios)**.
- **Embeddable native AOT libraries (zero JVM / zero Spring):** Android ARM64 `.so` (`kompile-cli-mobile-aot-*-android-arm64.zip`, `kompile-graph-reasoning-local-*-android-arm64.zip`) and iOS ARM64 XCFrameworks (`kompile-cli-mobile-aot-*-ios-arm64.xcframework.zip`, `kompile-graph-reasoning-local-*-ios-arm64.xcframework.zip`) — see **[Embeddable AOT Mobile Harness (Android & iOS)](/concepts/mobile-embeddable-harness)**.

## First-time configuration

After installation, initialize the config directory and run the interactive wizard:

```bash
kompile configure init          # Creates ~/.kompile/ and default config files
kompile configure app           # Interactive 9-section config wizard
```

Or configure individual areas:

```bash
kompile configure chat          # Chat session mode, LLM provider, agent preferences
kompile configure mcp           # MCP profile and schema level
kompile configure enforcer      # Per-project policy rules
```

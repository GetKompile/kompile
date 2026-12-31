# Blog Post Draft: No Terminal Required — Kompile Desktop Brings Local-First AI Agents, Memory & WebGPU to macOS, Windows, and Linux

> **Channel:** Canonical post on [Kompile Substack](https://getkompile.substack.com/), then cross-post to [Kompile Medium](https://medium.com/kompile) with canonical URL pointing back to Substack and `?utm_source=medium&utm_medium=blog` on outbound links.  
> **Pre-Publish Check:** Update `v0.1.0-rc.3` to the final stable release tag (e.g. `v0.1.0`) once promoted to stable.  
> **Suggested Substack Slug:** `kompile-desktop-local-first-agents-macos-windows-linux`

---

**Title:** No Terminal Required: Kompile Desktop Brings Local-First AI Agents, Shared Memory & WebGPU to macOS, Windows, and Linux  
**Subtitle:** Native installers for macOS, Windows, and Linux backed by the exact same local Markdown memory, staged drafts, and multi-agent harness as the Kompile CLI.

---

Power users love a terminal. Plenty of engineers, analysts, and team leads do not want to live in shell flags just to inspect a multi-file diff, compare model spend across providers, or open a local knowledge graph.

Until now, running [Kompile](https://www.getkompile.com/?utm_source=substack&utm_medium=desktop_post) meant starting in the terminal (`kompile chat --web`) and opening `localhost:8081` in a browser tab.

With **Kompile Desktop** (now packaged across **macOS Apple Silicon, Windows x64, and Linux x64**), you get a native desktop app—without giving up a single local-first guarantee of the CLI.

---

### One Authority, Zero Split Brain (CLI-as-Authority Architecture)

Many desktop AI apps duplicate backend logic into a heavyweight wrapper that drifts out of sync with your terminal tools. Kompile Desktop is deliberately thin:
- **Exact same local state as the CLI:** Global preferences and encrypted provider tokens live in `~/.kompile/`; project-specific memories, code indexes, staged drafts, and `.kgraph` files stay inside `<project>/.kompile/`. Switch between Kompile Desktop and `kompile chat` in your terminal at any time with zero migration.
- **Keep your existing subscriptions and agents:** Connect Anthropic (Claude), OpenAI (Codex), Google (Gemini / Antigravity), GitHub Copilot, OpenRouter, or local open-weight models—and browse or resume past sessions side by side in one workspace.
- **Two shells, two modes — pick what fits your machine:**

| Build Option | Best For | Published Installers (`v0.1.0-rc.3` → stable) |
|---|---|---|
| **Tauri v2 (Lightweight Native)** | Smallest footprint using OS native webviews | macOS ARM64 `.dmg` · Windows x64 `.exe` / `.msi` · Linux x64 `.deb` / `.AppImage` |
| **Thin Electron (Chromium + WebGPU)** | Guaranteed Chromium + Linux WebGPU parity for in-app local model acceleration | Linux x64 `.deb` / `.AppImage` · macOS ARM64 `.dmg` / `.zip` · Windows x64 `.exe` / `.zip` |
| **Thin vs. Bundled Mode** | **Thin** attaches to an existing `~/.kompile` install; **Bundled** ships self-contained for zero-prereq installs | Every installer includes a matching `.sha256` checksum on GitHub Releases |

- **One-click companion windows:** As you enable optional companions—like **Coding Tools** (side-by-side staged draft & diff review), **Contextual Intelligence** (visual knowledge graph & ontology explorer), **Crawl Manager**, or **Kourier** (async schedules & inbox triage)—Kompile Desktop opens them in clean companion windows from the top bar.

---

### Worked Example: 2-Minute Zero-Terminal Setup With Kompile Desktop

#### 1. Download & Verify Your Installer
Grab the **bundled** installer for your platform from [Kompile Releases](https://github.com/GetKompile/kompile/releases?utm_source=substack&utm_medium=desktop_post) (choose the Thin Electron build on Linux if you want built-in Chromium WebGPU support):
- **macOS (Apple Silicon):** Open the `.dmg` and drag **Kompile** to Applications.
- **Windows (x64):** Run the `.exe` or `.msi` installer.
- **Linux (x64):** Install the `.deb` or make the `.AppImage` executable.

#### 2. Sign In Visually (No Env Vars or JSON Editing)
Launch **Kompile Desktop** and sign in to any provider you already use. Your credentials stay encrypted locally in `~/.kompile/auth.json`—never sent to a Kompile cloud server.

#### 3. Open Any Project Folder
Click **Open Folder** using your OS native folder picker to select a repository or document folder. Kompile initializes `<project>/.kompile/` automatically so you immediately get:
- **Scoped Markdown memory + ranked local recall** (`91.8%` on full LoCoMo `1,986/1,986` and `88.6%` on full LongMemEval-S `500/500` at `$0` ingest cost—see [Long-Term Memory Benchmarks](https://docs.getkompile.com/concepts/memory-benchmarks?utm_source=substack&utm_medium=desktop_post))
- **Live cost & token dashboard** across subscriptions and local models
- **Staged drafts & fail-closed diagnostics** before edits land in your working tree

#### 4. Jump Back to Terminal Anytime
Open a terminal in that same folder and run `kompile chat`—your session history, project memories, and staged drafts are already there.

---

### Get Kompile Desktop Today

- **[Download Kompile Desktop Installers (GitHub Releases) →](https://github.com/GetKompile/kompile/releases?utm_source=substack&utm_medium=desktop_post)**
- **[Explore Kompile Open Source (CLI, Desktop, Docker & Mobile) →](https://www.getkompile.com/open-source?utm_source=substack&utm_medium=desktop_post)**
- **[Gradual Onboarding Guide (Web/Desktop → Kourier → Graphs) →](https://docs.getkompile.com/getting-started/gradual-onboarding?utm_source=substack&utm_medium=desktop_post)**
- **[Evaluating Managed Cloud or On-Premise for Your Team? →](https://www.getkompile.com/#contacts?utm_source=substack&utm_medium=desktop_post)**
- **[Join the Kompile Discord →](https://discord.gg/wjbxqVZFdF)**

---

### Ready-to-Post Social Hooks

**LinkedIn:**  
Not everyone on an engineering or ops team wants to start in a terminal. Kompile Desktop now ships native installers for macOS (`.dmg`), Windows (`.exe`/`.msi`), and Linux (`.deb`/`.AppImage`)—available in lightweight Tauri v2 and Thin Electron (for guaranteed Linux WebGPU parity)—wrapped directly around the exact same local `~/.kompile/` & `<project>/.kompile/` Markdown memory, staged drafts, and multi-agent harness as the CLI. Zero cloud lock-in, zero split brain. Download & walkthrough → [Substack / Releases link]

**X / Short:**  
Kompile Desktop is here for macOS, Windows & Linux—in both lightweight Tauri v2 and Thin Electron (WebGPU) installers. Same local Markdown memory, staged drafts, live cost dashboard, and multi-agent harness as the CLI—no terminal required. Releases & walkthrough → [Substack / Releases link]

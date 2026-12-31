# The Web Harness: Browser UI Driven by the CLI

Kompile's **Web Harness** gives you a multi-project browser interface — live streaming chat with bidirectional third-party CLI sessions, interactive subagent & process controls, dedicated local and peer log browsing, local-model runtime and diagnostics management, read-only workspace integrations, messaging channels, an embedded PTY terminal, disk/storage auditing, provider authentication, and cross-session insights — **without duplicating a single line of agent logic**.

Every prompt, Enforcer rule, Judge verdict, permission check, failover ladder, and tool call still executes inside the real `kompile` CLI harness. The web server is strictly a thin transport, replay buffer, and UI shell over it.

> [!TIP]
> **Deciding whether to start in the terminal or the browser?** See the companion getting-started guide: **[CLI vs. Web Harness](../getting-started/cli-vs-web.md)**.

---

## Slim vs. full persona packaging

Kompile ships the Web Harness in two lightweight forms sharing the exact same browser workspace:

| Mode | Included In | Capabilities |
|---|---|---|
| **Slim Web Harness (`kompile chat --web`)** | Base CLI install | Multi-project chat workspace, bidirectional 3rd-party sessions, live controls, embedded terminal, processes, local & peer logs, sources/peers & local-model controls, integrations, channels, insights & usage alarms, storage, provider auth, and live MCP reasoning traces — no heavy server dependencies |
| **Full Workspace Chat** | Full multi-persona install | Everything in the slim Web Harness **plus** shared team knowledge-base RAG chat and `/project` browsing |

Both run on port **`:8081`** by default and keep every companion surface cleanly separated: admin console on **`:8080`**, crawl management on **`:8082`**, Graph Explorer / Fact Sheets / Ontologies / Hybrid Reasoning in **Contextual Intelligence** on **`:8083`**, and PR/diff review in **Coding Tools** on **`:8084`**.

### Companion auto-detection, one-click launch & live MCP reasoning traces

The slim Chat UI stays fast and backend-agnostic while integrating seamlessly with companion apps whenever you install or start them:

- **Automatic companion links & one-click Start pills**: On load, the slim harness detects installed and running companion surfaces. When **Coding Tools (`:8084`)**, **Contextual Intelligence (`:8083`)**, or **Crawl Manager (`:8082`)** is running (locally or via `KOMPILE_CODING_TOOLS_URL` / `KOMPILE_CONTEXTUAL_INTELLIGENCE_URL` / `KOMPILE_CRAWL_MANAGER_URL`), external navigation links appear automatically in the UI shell. When `coding-tools` or `contextual-intelligence` is installed but not yet running, the shell displays a one-click **Start** pill to launch it on demand. Sibling-app and peer links dynamically follow the host the page was opened from rather than hardcoding `localhost`, so LAN and VPN browsers navigate cleanly across companion apps.
- **Live MCP reasoning traces**: Whenever an agent invokes graph reasoning tools (`graph_reason`, `ask_graph_verify`, `ask_graph_explain`, `graph_search`, `graph_extraction`, etc.) during a chat turn, the Web Harness streams structured reasoning traces directly onto the assistant message so you can inspect supporting evidence, rules, and verdicts inline without leaving chat.

See **[Modular Companion Apps Quickstart](../getting-started/companion-modules.md)** to install and pair `:8084`, `:8083`, or `:8082` alongside `kompile chat --web`.

---

## Launching the Web Harness

Launch directly from any repository with `kompile chat --web`, or run the standalone launcher script:

```bash
# Default: LAN-accessible multi-project workspace on :8081 (or next free port)
cd /path/to/your/repo
kompile chat --web

# Automatically open your default browser
kompile chat --web --open-browser

# Bind a specific port (0 = automatic ephemeral port)
kompile chat --web --web-port 9081

# Restrict to a single-project chat view (no multi-project sidebar)
kompile chat --web --single-chat

# Standalone launcher
bin/kompile-chat.sh --port 8081
```

> [!TIP]
> **Zero-config startup:** `kompile chat --web` does not require pre-existing provider credentials — it prints the local URL immediately so you can configure providers, accounts, and models right inside the browser (or pass `--setup` to run the CLI wizard first).

### Instance registration (`HarnessInstanceRegistrar`)

On startup, every Web Harness instance registers its bound port, PID, and canonical Kompile home under `~/.kompile/instances/`. Running multiple Web Harness instances against the same home is immediately visible to CLI commands, peer status checks, and the browser UI.

---

## Architecture: CLI-as-Authority transport

```mermaid
flowchart LR
    UI["Browser Workspace (:8081)\n/chat /insights /processes /logs\n/sources /integrations /channels\n/storage /settings"] <-->|"Live Event Stream +\nInteractive Terminal"| WEB["Local Web Host\nEvent Replay & Session Bridge"]
    WEB -->|"Live Controls"| CLIENT["Session Worker Pool\n(4 default, cap 8)"]
    CLIENT -->|"Structured Event Stream"| WEB
    CLIENT <--> CLI["kompile chat Session\n(Standard & Passthrough Modes)"]
    CLI --> ENGINE["Enforcer • Judge • Permissions\nSubagent Budgets • Model Failover\nMCP Tools • Native CLIs • Local Serving"]
    WEB <-->|"interactive PTY"| TERM["Embedded CLI Terminal"]
```

### How a browser turn executes

1. **Launch**: `KompileCliHarnessClient` spawns `kompile chat --input-format web-json --output-format stream-json --web-controls -` inside the selected project's working directory. Unlike plain one-shot `exec`, `--web-controls -` consumes one initial `web-json` payload and keeps `stdin` open for live JSONL control frames. *(Embedded immutable product profiles use a persistent `--web-session-worker` managed by `KompileCliSessionWorker` with explicit `session_open` framing.)*
2. **Authority stays in the harness**: The browser UI never constructs system prompts, never runs tool calls itself, and never bypasses permission policies. Every session enforces the exact same [Enforcer](./enforcer.md), [Judge](./judge.md), [Subagent](./subagents.md) budget/failover rules, and request-boundary retry logic as terminal chat.
3. **Serialized turn loop**: The CLI's dispatch owner serializes model turns. Queued follow-up inputs and background task/process completion wake-ups trigger follow-up turns inside the same live run before emitting the final `result` event.

---

## Multi-project workspace & native session browser

By default (`kompile chat --web`), the browser opens in **Workspace mode**:

- **Explicit canonical project roots**: Your launch directory is registered automatically (and scratch/handoff roots are resolved safely). Add additional **absolute directories on the server host** from the project sidebar. The non-secret index persists at `~/.kompile/chat-workspace.json` using cross-process locking and atomic replacement. Registering a parent directory never implicitly authorizes arbitrary subdirectories.
- **Independent concurrent panes**: Open up to **64 panes** across one or many projects. Switching tabs hides rather than destroys panes, so multiple chats keep streaming in parallel. Each pane owns its own CLI transport, provider/model state, scoped history, and live controls (keyboard shortcuts and the header settings gear always target only the active pane).
- **Bounded CLI worker pool**: Workspace mode defaults to **16 concurrent CLI workers** (single-chat mode uses **1**). Override via `-Dkompile.web.chat.harness.maxConcurrent=<N>` (capped at 64, with 32 queued turns).
- **Project-scoped session identity**: Session identity combines the canonical project root and browser chat ID, so one project cannot accidentally resume another project's transcript.
- **Bidirectional third-party native sessions & real-time polling**: Browse and open existing native sessions from external coding CLIs (`claude-code`, `codex`, `agy`, `opencode`, `gemini`, `qwen`, `pi`, etc.) directly inside the workspace — using the same import and resume flow documented in [Import & Resume](./import-and-resume.md). Opened third-party sessions default to their native vendor harness so typing in the browser **resumes the vendor session bilaterally** via managed passthrough while deduplicating mirrored turns against live vendor transcripts. Background transcript polling, live CLI activity indicators, and the live chat event log stream terminal-side progress into the browser pane in real time.
- **Vendor thinking & Session Metadata header dropdown**: External session adapters capture vendor thinking/reasoning blocks alongside rich session metadata. Clicking the chat header model badge opens an expandable **Session Metadata** dropdown displaying **Source, Model, Provider, Thinking, Framework, Route, Git branch, Session ID, and Directory**, while keeping the Vendor, Model, and Thinking selectors synchronized across background polls.

![Kompile Web Harness multi-project workspace showing top-bar companion Start pills, all ten navigation tabs, project sidebar, and bottom quick actions](/images/web-harness/workspace-landing.png)

*Step 1 — Multi-project workspace landing (`/#/chat`): connect project directories, launch companion apps (`Start Graphs`, `Start Code`, `Start Models`), switch across all ten workspace tabs, or jump directly to the embedded CLI terminal.*

![Kompile Web Harness zero-config New Chat browser setup modal](/images/web-harness/new-chat-setup.png)

*Step 2 — Creating a new project chat right in the browser: pick Standard Chat or Passthrough mode, choose a saved project profile or fresh defaults, and configure runtime, provider authentication, and model routing without touching the terminal.*

![Kompile Web Harness Chat view with multi-CLI source filter, quick slash-command chips, remote screen indicator, and vendor/model/thinking controls](/images/web-harness/chat-view.png)

*Step 3 — Active chat surface (`/#/single-chat` & `/#/chat`): filter persisted transcripts across Kompile CLI, Claude Code, Codex, OpenCode, Gemini, Qwen, and Pi; invoke `/` slash commands; toggle remote screen (`Screen: Ready ASK`); and pick vendor, model, persona, and thinking effort inline.*

---

## Live controls, streaming & bounded reconnect

### Bidirectional control protocol

While a run is active, the browser streams live events and sends interactive control actions (`background`, `input`, `command`, etc.) whenever you click UI buttons, press `Ctrl+B`, or type into the input bar:

| Control Action / Shortcut | What It Does |
|---|---|
| `background` (`Ctrl+B` / **Background**) | Transfers an eligible blocking subagent invocation into the CLI's retained background-task lifecycle *(model thinking is not backgroundable)* |
| `input` (`Enter` while running) | Queues plain-text follow-up input for the next turn boundary (visible in the Activity panel; capped at 64 queued inputs per run) |
| `command` (`/` during a run) | Dispatches live slash commands directly to `WebHarnessControls` — never injected into the model's prompt text |
| `subagent_input` / `subagent_cancel` | Sends targeted follow-up input to, or cancels, a single retained child subagent (`Enter` in a child composer / `Delete` on a focused child) |
| `process_list` / `process_output` / `process_kill` / `process_unmonitor` | Lists live processes, reads up to 2,000 log lines, stops a process, or cancels a completion wake-up monitor (**Cancel wake-up**) without killing the process |
| `workflow_approve` | Approves or rejects pending workflow / supervised action gates |
| **Stop** (`Escape`) | Ends the entire live run and all work owned by it (`Ctrl+C` stays browser copy) |

**Strict acknowledgement semantics:**
- `HTTP 202 {"accepted": true}` means the control frame was **written** to the CLI's stdin pipe — **not executed**.
- Only the correlated `control` SSE event (`requestId`, `action`, `ok`, `message`) confirms execution. A lost acknowledgement is treated as unknown and never blindly retried.
- Frame limits are enforced fail-closed in the CLI: max **64 KiB** per frame, **64** queued inputs, and **4,096** request IDs per run.

### Bounded SSE replay & resilient browser reconnect

Disconnecting a browser tab or putting a laptop/phone to sleep **only detaches the SSE subscriber** — the CLI child keeps running.

- **Atomic replay + live attach**: Every event carries a monotonic sequence ID. Refreshing or reconnecting replays missed events and reattaches to the live stream without losing output.
- **No tab fighting (`superseded`)**: If a new connection takes over a run, the superseded view receives a `superseded` event and stops automatic reconnect instead of racing for ownership.
- **Origin-scoped checkpoints**: The browser checkpoints rendered message state, turn identity, cursor, and `runId` (never credentials) to `localStorage` at turn boundaries and at most every 250 ms. Reloading a tab, navigating back (`pageshow`), or waking a page hidden for ≥5 s automatically drops stale sockets and replays from the saved cursor.
- **Backoff & resync**: Broken streams retry up to 8 visible/online attempts with exponential backoff (`0.5 s` → `8 s`, treating proxy `502`/`503`/`504` as network errors). If a cursor falls behind the replay buffer (**1 MiB / 2,000 events per run**, **32 completed runs**, **35-minute retention**), the server sends `resync` and the browser reloads the full CLI transcript once the run ends so partial replay is never shown as complete.
- **Clean expiration**: After server restart or buffer expiration (`410`), the browser clears the checkpoint cleanly and loads the saved CLI transcript — never silently resubmitting user input.

---

## Web Harness surfaces (UI tabs & embedded terminal)

The browser UI exposes **ten primary navigation tabs** plus **Connections (`/settings`)** (and one-click launch links for **Coding Tools `:8084`**, **Contextual Intelligence `:8083`**, **Model Staging `:8090`**, and **Crawl Manager `:8082`**):

| Route | What You Can Do |
|---|---|
| **`/chat`** & **`/single-chat`** | Multi-project workspace or single chat, bidirectional 3rd-party sessions with live updates, expandable **Session Metadata** header, live `/` command autocomplete, local-model load/runtime status, thinking effort & thinking streaming, structured failed-turn diagnostics with inline log viewer, week-over-week usage alarm banner, live context budget (`/context-budget`) and `/compact`, settings dialog, child conversation picker, live reasoning traces, and embedded terminal |
| **`/insights`** | **Dashboard & Cost**: cross-session reports for judge verdicts, tool calls, project-scoped `/test-milestones`, crawls, and graphs, plus week-over-week usage alarms (`/usage alarms`) and `/cost` summaries |
| **`/processes`** | Terminal `/processes` parity: active watchers, running commands, recent finished processes, 2,000-line log viewer, completion wake-up monitor cancellation, child subagents, token breakdowns, and live timeline **Follow** |
| **`/logs`** | Dedicated **Logs** browser across all local scopes (`project-process`, `global-process`, `runtime`, `subprocess`, `transcript`, `lsp`) **and authenticated mTLS peer logs** — with search/grep, deep-links, and full raw file downloads |
| **`/sources`** | Discover, attach, search, pull/push, and install external sources (including external harnesses like Hermes, Claude Code, Codex, `agy`, Gemini, Qwen, OpenCode); manage pinned-TLS `kompile peer` connections, peer logs, and artifact transfers; manage **Peer Models** |
| **`/integrations`** | Manage read-only workspace & knowledge connectors (Obsidian + NoteSync, Notion, Google, Microsoft, Atlassian, Reddit, Slack, Discord, Email, ERP): inspect credentials, test connections, pull, and trigger sync |
| **`/channels`** | Configure and manage messaging channels (Telegram, Slack, Discord, WhatsApp, Email), allowlists, pairing/webhooks, and live agent attachments |
| **`/evals`** | **Built-In Evals**: launch and inspect Kompile's 98 built-in benchmark suites (Graph/PSL, HaluEval, HotpotQA, OfficeQA, LongMemEval-S, Chat Speed, Long-Context Quality & $/Token, KV Quant Drift, GUI & Mobile Grounding, Computer-Use Safety) plus Jobs, Reports, Tracker & Peer Scheduler |
| **`/models`** | **Models & Post-Training Studio**: serve installed local models (`local-runtime`), launch the browser **WebGPU Runner**, configure Spec / MTP & adapters, curate masked conversation/preference/RLVR datasets, and run SFT, DPO, SimPO, ORPO, KTO, GRPO/RLVR, and distillation |
| **`/storage`** | Non-overlapping project-aware disk breakdown of `~/.kompile` and active project, interactive file browser, `kompile gc` cleanup actions, conversation pin/unpin/restore, and retention policy editing |
| **`/settings`** | **Connections**: optional Piper/Kokoro voice playback, provider auth status, API key login, named account switching, and logout (plus Harness Sources & Model Staging connection settings). The header gear icon also opens Session Configuration in place without leaving an active chat |

### Dashboard, Insights & Cost (`/insights`) & Processes & Subagents (`/processes`)

![Kompile Web Harness Dashboard, Insights & Cost tab](/images/web-harness/dashboard-cost.png)

*Dashboard, Insights & Cost (`/#/insights`): inspect Overview, Judge verdicts, Tools, Tests, Crawls, Graphs, Cost & Usage, and Dashboard views with live 10-second polling.*

![Kompile Web Harness Processes & Subagents tab](/images/web-harness/processes-subagents.png)

*Processes & Subagents (`/#/processes`): monitor live background commands, active and saved durable child subagents, active agent sessions, runtime limits/policies, and process logs.*

### Failed-turn diagnostics, inline live log viewer & usage alarms

- **Preserved failed turns with structured diagnostics (`ChatFailureDiagnostics`)**: Failed turns stay visible in the chat timeline (never dropped on error or reload) and display structured failure context — failure category, HTTP status, active provider/model route, actionable remediation hints, and linked log files (including CLI probe/setup failures and `logs/llm-failures/` artifacts).
- **Inline live log viewer**: Every failed-turn card includes an inline log viewer with **Refresh (200)** and **More (500)** tail controls, plus direct links to open the full log in **`/#/logs`** or download the raw log file.
- **Week-over-week usage regression alarms**: The chat header automatically surfaces active provider quota burn-rate, cache-hit, and token/cost surge alarms (backed by `UsageRegressionDetector` and `/usage alarms` / `/cost alarms`), with one-click shortcuts to inspect quota, list all alarms, or dismiss for the current week.

### Local & peer model controls, live load status & diagnostics (`/sources` & `/chat`)

When **`local-runtime`** is installed (or a paired GPU peer exposes models with `--allow-models`), the Web Harness provides first-class operational controls without leaving the browser:

- **Live load & runtime status streaming**: While a local model initializes or warms up, status phases, elapsed timers, and runtime hints stream live from the serving subprocess through the CLI into the chat pane.
- **Warm serving persistence & prefix caching**: Auto-managed local serving stays warm across turns with fixed-buffer prefill and KV envelopes for DSP plan reuse, automatically shuts down cleanly when `kompile chat` or the web harness exits, and recycles automatically after `local-runtime` or backend overlay updates.
- **Runtime sizing controls & tiered local compaction**: Tune `maxPrefillLength`, `maxKvCacheLength`, and `prefillChunkSize` per model or globally under `/sources` → **Local & Peer Models** (matching `kompile local-models config|start --max-prefill --max-kv-cache --prefill-chunk`), paired with live status and tiered local compaction.
- **Serving diagnostics & one-click stale Restart**: Adjust serving log verbosity (`ERROR`/`WARN`/`INFO`/`DEBUG`) directly from `/sources`. When a running model server was started with older settings, the UI flags the drift and provides a one-click **Restart** button (`kompile local-models restart`) alongside **View logs** and **Download raw** links.
- **Template-derived local thinking levels & streaming**: Local model discovery reads each model's own chat template (`tokenizer_config.json`, `chat_template.jinja`, or GGUF header `tokenizer.chat_template` without loading weights) to populate the **Thinking/effort** dropdown (`on`/`off` or template-named `reasoning_effort` values) and streams reasoning tokens live.

![Kompile Web Harness Harness Sources & Peers tab](/images/web-harness/sources-peers.png)

*Harness Sources & Peers (`/#/sources`): connect TLS peers, blob stores, local directories, and external harnesses; browse and pull/push components; run federated search; and manage peer-hosted models.*

![Kompile Web Harness Models & Post-Training Studio tab](/images/web-harness/models.png)

*Models & Post-Training Studio (`/#/models`): start/stop installed `local-runtime` models, configure Spec/MTP and adapters, launch models in the browser WebGPU Runner, curate datasets, and run SFT/DPO/GRPO post-training.*

### Local & mTLS peer log browsing (`/logs`)

- **Nested log discovery**: `ProcessLogBrowser` surfaces process logs (`project-process`, `global-process`), harness and CLI runtime logs (`runtime:cli/...`, `runtime:llm-failures/...`), nested subprocess logs (`subprocess:model-serving/...`), session transcripts (`transcript:<session>/<file>`), and LSP logs (`lsp:...`). The **Harness** quick-link filters specifically to actual chat/web harness logs rather than companion app logs.
- **Authenticated mTLS peer logs**: Switch the peer selector in `/logs` (or click **Peer logs** on a paired peer in `/sources`) to list, search, grep, tail, and download raw logs from remote paired machines over mutual TLS. The same capability is available on the CLI (`kompile peer logs <peer>` / `kompile peer log <peer> <logId>`) and via the `peer` MCP tool (`logs` / `log`). Peers opt out by launching their listener with `kompile peer listen --no-logs`.
- **Complete chunked raw downloads**: Downloading any local or peer log streams the full file chunked over HTTP (`StreamingResponseBody`) rather than truncating at the interactive tail limit.

![Kompile Web Harness Process & Runtime Logs browser](/images/web-harness/logs-browser.png)

*Logs browser (`/#/logs`): switch between local host and paired mTLS peers, filter by scope (`Project`, `Global`, `Runtime`, `Subprocess`, `Transcripts`, `LSP`), run Tail/Page/Search/Regex Grep, and open or download raw logs.*

### Read-Only Integrations (`/integrations`), Chat Channels (`/channels`) & Built-In Evals (`/evals`)

![Kompile Web Harness Read-Only Integrations tab](/images/web-harness/integrations.png)

*Read-Only Integrations (`/#/integrations`): configure OAuth and read-only connectors for Atlassian (Jira/Confluence), Google, Microsoft, Notion, Reddit, Slack, Discord, Email, Obsidian Vaults, and ERP systems directly in the local CredentialStore.*

![Kompile Web Harness Chat Channels tab](/images/web-harness/channels.png)

*Chat Channels (`/#/channels`): connect Discord, WhatsApp, Slack, Telegram, or Email bots directly to your Kompile CLI Harness agent.*

![Kompile Web Harness Built-In Evals tab](/images/web-harness/evals.png)

*Built-In Evals (`/#/evals`): run 98 pure-Java benchmark suites with one-click presets (Graph Symbolic, HaluEval, HotpotQA, OfficeQA, LongMemEval-S, Chat Speed, Long-Context $/Token, KV Quant Drift, GUI/Mobile Grounding, Computer-Use Safety) and schedule across peers.*

### Storage & Disk Space (`/storage`) & Connections (`/settings`)

![Kompile Web Harness Storage & Disk Space tab](/images/web-harness/storage-disk.png)

*Storage & Disk Space (`/#/storage`): inspect non-overlapping disk usage across `~/.kompile` and active projects, review GC reports, and reclaim caches and scratch directories safely.*

![Kompile Web Harness Connections & Settings tab](/images/web-harness/settings-connections.png)

*Connections (`/#/settings`): enable optional local Piper/Kokoro voice playback, manage provider OAuth/API-key accounts, and jump directly to Harness Sources, Peers & Blob Stores.*

### Settings drafts & saved child conversations

- **No secrets in route drafts**: The browser's `/subagent-config` and `/model failover` (alias `/model ladder`) editors save atomic JSON drafts containing only canonical route metadata (`provider`, `model`, `credentialName`, `label`, `thinking`, `authenticationMethod`). No API key/token fields are accepted, and parse errors never echo pasted input.
- **Saved child conversations**: The settings picker uses `/subagents saved`, `/subagents show <exact-id>`, and `/subagents resume` to inspect (up to 30 plain-text messages / 64 KiB) and continue durable subagents directly through the real `subagent_resume` tool — preserving child ID, caller permissions, locks, and budget totals.

### Embedded interactive CLI terminal

Need a raw interactive shell or terminal TUI without leaving the browser? The embedded terminal pane opens real interactive shell sessions bound to the active project:

- **Remote-browser access with strict anti-CSRF & public-internet boundaries**: Any browser that can reach the Web Harness (local, LAN, or Tailscale) can launch a host terminal — matching the same machine reach its agents already have. Access still requires a local `kompile chat --web` launch folder (`WebChatContext.workingDirectory()`), a strict same-origin `Origin` header check, the `X-Kompile-Terminal: 1` header on mutations (`POST`/`DELETE`), an established HTTP session bound to the terminal owner (`64 KiB` max WebSocket text frame), and **hard refusal of Tailscale Funnel** (`Tailscale-Funnel-Request` header) so host terminals are never exposed to the public internet.
- **Session lifecycle**: Supports listing sessions, inspecting transcripts, launching new sessions, and stopping/reaping idle terminals cleanly (30-minute detached timeout).

![Kompile Web Harness embedded interactive CLI terminal drawer](/images/web-harness/embedded-terminal.png)

*Embedded CLI terminal (`CLI terminal` drawer in `/#/chat`): launch `kompile chat` or `kompile auth` in a real interactive PTY bound to the active project, reconnect to detached sessions, inspect transcripts, or send `Ctrl-C` / stop processes.*

### Embedded product chat (`/play`) & live channel attach

For vertical apps built with `kompile spin`, the web interface can render a chromeless chat shell backed by a persistent session worker. When a product profile enables `channels`, the product host exposes `/#/channels` for central channel configuration, and each open product session listens for attached messaging channels (`!attach`) so incoming messages deliver turns directly into the active session without spawning a second model loop or MCP server.

### Truthful telemetry

Usage-only SSE events preserve token counts while leaving unmeasured fields (cost, elapsed generation time, throughput, turn count) explicitly omitted rather than fabricating `0`. Invalid, negative, or `NaN` values are never rendered as real measurements.

---

## CLI ↔ Web slash-command parity & boundaries

The Web Harness shares its slash-command catalog directly with terminal chat, driving the browser's `/` autocomplete menu automatically:

- **Shared report & command executors**: `WebTaskReports` (`/todos*`, `/progress-reports*`, `/dashboard-tasks`, `/subagent-breakdown`), `WebSessionReports` (`/diffs`, `/sessions`, `/conversations`, `/transcript`, `/history`, `/recall`, `/tools`, `/agents`, `/status`), `WebSessionCommands` (`/config`, `/provider`, `/resources`, `/tool`, `/local-tool`, `/crawl`), `WebMaintenanceCommands` (`/title`, `/memory`, `/auto-compact`, `/gc`, `/mcp`, `/agent`, `/mode`, `/enforcer`), and `WebTestMilestones` (`/test-milestones`, strictly project-scoped).
- **Mid-run vs. deferred execution**: Read-only and run-state commands (`/processes`, `/jobs`, `/todos`, `/progress-reports`, `/status`, …) answer immediately during an active run; state-changing builtins queue cleanly and execute when the live run finishes.
- **Terminal-bound commands**: Terminal-only commands (`restart`, `reset`, `passthrough`, `resume*`, `image`/`attach`) return an explicit `TERMINAL_REQUIRED` response naming the corresponding web UI control rather than failing cryptically.

### Explicit architectural boundaries

- **Not durable daemon recovery**: Live runs do not survive application shutdown or the run timeout (max 30 minutes). Reconnect recovers browser drops and reloads — it cannot resurrect a terminated process.
- **Per-process concurrency & local GPU reality**: Subagent admission caps apply per harness process; running multiple browser panes in parallel calls remote providers concurrently, but does not multiply local GPU VRAM capacity.
- **CLI owns permissions**: Another session's shared background process can be inspected from the browser, but never killed across session ownership boundaries.

---

## Related guides

- [Desktop Apps (Tauri v2 & Thin Electron)](../getting-started/desktop-apps.md) — Native macOS, Windows, and Linux desktop wrappers (thin & bundled) around the Web Harness
- [The CLI Harness (TUI, Navigation & Configuration)](./cli-harness.md) — Terminal UI layout, menu navigation, `/ui` presets, and `kompile configure`
- [Anatomy of a `.kompile` Folder](./anatomy-of-a-kompile-folder.md) — What lives in `~/.kompile/` and `<project>/.kompile/`, what syncs across peers, and which CLI/Web surfaces manage each folder
- [Why Kompile Is Opinionated](./opinionated-harness.md) — The shared harness model behind both CLI and Web
- [Import & Resume](./import-and-resume.md) — Importing external CLI/IDE histories and cross-agent resume
- [Peers & Sources](./peers-and-sources.md) — Multi-machine TLS peers, remote peer log browsing, blob stores, GitHub Releases, and the `/#/sources` tab
- [Channels (Messaging Surfaces)](./channels.md) — Connecting Telegram, Slack, Discord, WhatsApp, and Email via `/#/channels`
- [Integrations (Workspace, Obsidian & ERP)](./integrations.md) — Read-only connectors and NoteSync controls via `/#/integrations`
- [Local Models & `local-runtime`](/local-models/) — Local model sizing, live load status, and template-derived thinking levels
- [Browser WebGPU Runner](/local-models/webgpu-browser-runner) — In-browser WebGPU + WASM LLM execution, `web-compile`, OPFS weight caching, and client/server telemetry (`/web-runner/diagnostics`)
- [Subagents & Orchestration](./subagents.md) — Durable subagents, admission caps, and failover
- [Cost & Quota Estimation](./cost-estimation.md) — `/cost`, `/usage alarms`, and session metrics
- [Kompile Companion Apps](../server/README.md) — How `:8080`, `:8081`, `:8082`, `:8083`, and `:8084` stay isolated
- [Security & Permission Model](./security-and-permissions.md) — Minimal defaults, `/permissions`, fail-closed web overrides, and network exposure guidance
- [CLI Chat & Harness Reference](../cli/chat.md) — Terminal flags, modes, and passthrough options

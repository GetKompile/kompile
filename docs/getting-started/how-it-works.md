# How a Kompile Session Works (End-to-End Flow)

From typing `kompile chat` in a fresh repository to shipping a verified change, Kompile follows a structured, predictable flow — both for **you** (setup, navigation, live steering) and for the **agent** (research, planning, delegation, editing, verification, and memory).

---

## The end-to-end flow at a glance

```mermaid
flowchart TD
    START["1. Launch\nkompile chat (Terminal)\nor kompile chat --web (Browser)"] --> SETUP{"Config exists\nfor project/global?"}
    SETUP -->|No or --setup| WIZ["2. SetupWizard\nMode -> Runtime/Agent -> Auth ->\nLive Model Discovery -> Save Profile"]
    SETUP -->|Yes| BOOT["3. Session Bootstrap\nMerge config layers • Load MCP tools &\nAGENTS.md • Inject memory_context & incidents"]
    WIZ --> BOOT
    BOOT --> PROMPT["4. You Send a Prompt\n(or queue follow-ups while running)"]
    PROMPT --> LOOP["5. Agent Turn Loop\nOrient -> Plan -> Delegate ->\nEdit -> Verify -> Judge -> Report"]
    LOOP --> CONT["6. Continuity\nTranscript saved (~/.kompile/conversations/)\nResume in CLI, Web, another vendor, or peer"]
```

---

## Phase 1: Launch & Setup (`kompile chat` → `SetupWizard`)

Start in any repository:

```bash
cd /path/to/your/repo
kompile chat               # Terminal TUI (or add --setup to re-run the wizard)
# or
kompile chat --web         # Zero-config multi-project browser workspace on :8081
```

If you haven't configured chat yet (or pass `--setup`), `SetupWizard` walks you through numbered menus — **always asking for your session mode first**, so you never answer irrelevant API-key prompts when using a passthrough CLI or resuming a session:

1. **Step 1 — Select Chat Mode**:
   - **Standard Chat** — Kompile's own agentic REPL with RAG, persistent memory, Enforcer, Judge, subagents, and full tool suite.
   - **Passthrough** — delegate the turn loop to an installed vendor CLI (`claude`, `codex`, `agy`, `opencode`, etc.).
   - **Workflow** — launch a multi-model team (`designer → workers → reviewer`) led by either a Standard model or a Kompile-managed CLI agent.
   - **Resume Previous Conversation** — jump straight into the multi-tab `kompile resume` browser.
   - **Resume All** — reopen recently active sessions in fresh terminal windows (`30m`, `1h`, `2h`, `4h`, `8h`, or `24h` window).
2. **Step 2 — Pick Runtime or Passthrough Agent**:
   - If you chose **Passthrough**: choose **Kompile managed** (recommended — injects MCP tools, memory, skills, and guardrails inside Kompile's TUI) or **Direct** (raw native CLI terminal), pick the CLI agent, and optionally choose its model/thinking effort. No API keys are collected because the vendor CLI owns its login.
   - If you chose **Standard Chat**: pick one of four runtimes:
     1. **Kompile local model** — packaged first-party serving subprocess (`local-runtime`, no full server required).
     2. **External local endpoint** — any OpenAI-compatible local server (Ollama, vLLM, LM Studio, etc.).
     3. **Direct model provider** — cloud API or subscription OAuth (OpenAI/Codex, Anthropic/Claude, Gemini/Antigravity, GitHub Copilot, OpenCode, OpenRouter, Fireworks, Together, Groq, DeepSeek, xAI, etc.).
     4. **Kompile instance** — connect to or launch the installed `kompile-chat` service.
3. **Step 3 — Authenticate & Discover Models Live**:
   - Sign in once via OAuth, API key, or an existing saved named credential (e.g., `work` vs. `personal`).
   - Kompile queries the provider's **live model catalog** (falling back to the cached last-known-good catalog in `~/.kompile/cache/model-catalogs.json` if offline) and lets you pick a model + thinking/reasoning effort.
4. **Step 4 — Save & Optionally Name a Project Profile**:
   - Saves your configuration to project `.kompile/` or global `~/.kompile/config/`, with an option to store it as a reusable named project profile for one-key switching next time.

> [!TIP]
> Want to skip the wizard completely? Pass flags directly (`kompile chat --provider openai --auth oauth --model gpt-5.6-sol`), run `kompile onboard` for one-shot machine setup, or run `kompile chat --web` and configure everything visually in `/settings`.

---

## Phase 2: Session bootstrap (before your first prompt)

Once configured, Kompile prepares the workspace before the first model call:

- **Layered config merge**: Combines global `~/.kompile/config/`, project `<repo>/.kompile/`, and session overrides (including `chat-ui-config.json` display preferences, `subagent-config.json`, `enforcer-config.json`, and `SessionModelLadder` failover rungs).
- **Tool & MCP wiring**: Mounts Kompile's built-in coding, search, LSP, memory, build, process, delegation, and graph/source tools — plus any custom servers declared in `.mcp.json` or `kompile mcp`.
- **Project context & rules**: Loads `AGENTS.md`, `.kompile/rules/`, project skills/roles, and local code index state (`code-index` / LSP server readiness).
- **Persistent memory & incident recall**: Prepares automatic `<memory_context>` injection (standing rules, relevant past project/global memories, and warn-only historical incidents) plus any configured [`<kompile_reminders>`](/concepts/reminders).
- **Edit Coordinator & Message Bus**: Connects to `<repo>/.kompile/coordination/` via `AgentBroadcastManager`, advertises the session's wake bridge, and drains any pending peer mail or `.pending-events.json` wakes left from an earlier run.
- **UI startup**: Opens the full-screen `KompileTui` (`TopBar`, managed transcript, optional `ChatSidebar`, input pane, fixed queue/activity pane, `StatusBar`) — or connects your browser pane over SSE + `--web-controls -`.

---

## Phase 3: How the agent typically works (inside the turn loop)

When you submit a task — *"Fix the OAuth token refresh race and add regression tests"* — Kompile's harness guides the agent through a disciplined six-stage loop rather than letting it thrash blindly with shell commands:

```mermaid
flowchart LR
    A["1. Recall & Orient\nmemory • code_search • lsp\ngrep_batch • read_batch"] --> B["2. Plan & Track\ntodowrite checklist\nEvaluate parallel fan-out"]
    B --> C["3. Delegate & Coordinate\nresolve_model -> task / multi_task\nedit_coordinator locks & message bus\nsend_message • wakes • RAM/GPU lanes"]
    C --> D["4. Edit Safely\nEnforcer: read-before-edit\nedit / edit_batch / edit_patch\ndiff_index tracking"]
    D --> E["5. Verify & Build\nlsp action=check (fail-closed)\nbuild tool • process monitor\nModelFailoverController"]
    E --> F["6. Judge & Wrap Up\nJudge audit • progress report\nmemory save • final reply"]
```

### 1. Recall & orient (read-only first)
- Before touching files, the agent reads the automatically injected `<memory_context>` (relevant project memories and historical incident warnings) and recalls deeper notes via `memory action=recall` if needed.
- It explores the codebase using Kompile's dedicated tools: **`code_search`** / **`code_graph`** for semantic & symbol lookup, **`grep` / `grep_batch`** and **`glob`** for fast searches, **`lsp`** (`definition`, `references`, `symbols`) for real compiler-grade navigation, and **`read` / `read_batch`** for exact line ranges.
- The **Enforcer** deterministically blocks wasteful shell substitutes (`cat`, `grep`, `find`, `sed`) and redirects the agent to the dedicated tools.

### 2. Plan & track progress
- For multi-step work, the agent creates a live checklist with **`todowrite`** — immediately visible in your terminal Activity Pane (`/todos`) or Web Harness `/processes` tab.
- It evaluates whether research, independent modules, test writing, or review should be fanned out in parallel to subagents.

### 3. Delegate & coordinate (via the Edit Coordinator & Message Bus)
- **Discover routes first**: Before launching any subagent (`task`, `multi_task`, or `quorum_task`), the agent calls **`resolve_model`** — zero-cost discovery that honors your `/subagent-config ban` rules (keeping expensive frontier models off worker threads) and never guesses credentials.
- **Coordinate on the shared message bus (`edit_coordinator`)**: Every chat session, MCP tool host, and hosted subagent in the same repository shares a durable, file-based coordination bus under `.kompile/coordination/` (plus a user-wide RAM/GPU admission lane under `~/.kompile/`). Agents use it to:
  - **Lock files & shared lanes**: Acquire single or batch file locks (`register_edits` / `release_edits`), subscribe to lock releases (`monitor_edit`), take FIFO named locks (`acquire_lock` for build lanes or shared devices), and reserve machine-wide RAM/GPU lanes (`preflight_activity` / `wait_for_activity`).
  - **Talk to sibling agents & sessions**: Discover active peers (`query_agents`, `awareness`), send targeted durable mail (`send_message`, with optional `expect_reply=true` and `reply_to` threading), or fan out broadcasts (`broadcast_message`, optionally scoped by `subscribe_topics`).
  - **Handle mandatory mail (`CoordinationMessageMandate`)**: While actionable unread mail — or an acknowledged `expect_reply=true` message that still owes a reply — sits in an agent's mailbox, the Enforcer deterministically blocks non-mailbox tool calls until the agent drains (`read_messages` + `ack_message`/`ack_all`) and answers (`send_message reply_to=<id>`). Informational notices (`activity.*`, `broadcast.info`) never interrupt or start idle turns.
  - **Wake reactively on events**: Released edit locks, granted named locks, freed RAM/GPU lanes, and finished monitored processes arrive as `wake.*` messages straight into the REPL (and persist in `.pending-events.json` across restarts).
- **Mandatory subagent exit gate**: Every subagent must post a structured **`progress`** report before its exit is accepted, so findings are never lost when a child finishes or compacts.
- **How you steer while it works**:
  - Press **`Ctrl+B`** (or click **Background** in Web) to detach a blocking subagent into the background while you keep chatting.
  - Type a follow-up message and press **`Enter`** while a turn is active to queue it in the Queue Pane for the next turn boundary (or press **`Up`** on a blank prompt to edit your queued draft).
  - Press **`Down`** into the Activity Pane and **`Enter`** on a running subagent or process to view its live output — or message that subagent directly.

> [!TIP]
> See **[Edit Coordinator & Message Bus](../concepts/edit-coordinator-message-bus.md)** and **[How the Chat REPL Works](../concepts/chat-repl.md)** for the full on-disk layout, retry/reply guarantees, and input/wake routing pipeline.

### 4. Edit safely (Enforcer-guarded)
- Every file modification (`edit`, `edit_batch`, `edit_patch`, `write`) passes through the **Enforcer**, which strictly requires **read-before-edit** and blocks forbidden operations (such as destructive `git reset` or writing secrets into config).
- Every applied edit is automatically recorded in **`diff_index`** so the agent (and `/diffs`) can inspect historical edits without re-reading entire files.

### 5. Verify, build & handle failures gracefully
- **Static verification**: The agent runs **`lsp action=check`** across every touched file — a fail-closed gate that requires real language-server diagnostics (`PASS` with zero `FAIL`/`NOT_CHECKED`).
- **Builds, tests & reactive monitors**: Compiles and runs tests through the **`build`** tool (validating commands and recording build provenance) or launches long-running commands via **`process action=launch`** (which automatically arms a completion monitor with host-side `timeout_minutes` and optional `monitor_message` — the Enforcer bans shell `sleep`, wait loops, and `timeout <duration> <cmd>`). For cross-session processes, blocked file locks, or busy RAM/GPU lanes, agents attach **`process_notify`**, **`edit_coordinator action=monitor_edit`** (advisory wake), or **`wait_for_activity`** instead of polling, and inspect/cancel monitors via `/process-monitors` or Web `/processes` (**Cancel wake-up**). See **[Monitors & Reactive Wake-Ups](../concepts/monitors.md)**.
- **Automatic request-boundary failover**: If your primary provider hits a rate limit, quota wall, or transient outage *before* response output begins, **`ModelFailoverController`** automatically replays that turn on the next rung of your `/model failover` ladder — without losing your conversation state.

### 6. Judge, compact & wrap up
- **The Judge** evaluates tool calls or final completion claims against actual observed evidence (catches unverified claims, skipped tests, or policy violations).
- **Auto-compaction (`/auto-compact`)**: On long multi-hour sessions, Kompile automatically compacts older turns when approaching your context ceiling so the session keeps running smoothly without hitting prompt-size errors.
- **Record & reply**: The agent posts a milestone summary via **`progress action=post`** (readable anytime via `/progress-reports`), persists durable project lessons to **`memory`** when warranted, marks its todos complete, and replies with exact file links and verification evidence.

---

## Phase 4: Continuity after the session

Every session is persisted in `~/.kompile/conversations/` as a portable source of truth:

- **Pick up right where you left off**: `kompile chat --continue`, `kompile resume`, or `kompile resume-all` (restores all recently active terminal windows after a reboot).
- **Switch surfaces freely**: Start in `kompile chat`, continue in `kompile chat --web` (or vice versa) — transcripts, memory, auth, and policies are shared.
- **Hand off across vendors**: Hit a subscription limit? Resume the exact same transcript on another CLI or API provider with `kompile resume -t <id> --agent <target>` — `CrossAgentResumeCompactor` sizes the handoff to the target model's context window automatically.
- **Share across machines**: Search transcripts and memories from another workstation via `kompile peer search` or `kompile sources search`.

---

## Quick cheat sheet: what to run at each stage

| Stage | Terminal Command | Web / In-Chat Equivalent |
|---|---|---|
| First-time machine onboarding | `kompile onboard` | `/onboard` |
| Start or reconfigure chat | `kompile chat --setup` | `/setup` or Web `/settings` |
| Configure TUI layout & presets | `kompile configure ui` | `/ui` (`classic` / `focused` / `verbose`) |
| Configure subagents & failover | `kompile configure` | `/subagent-config`, `/model failover` |
| Inspect everything configured | `kompile explain` | `/explain` |
| Check progress, todos & spend | `kompile stats`, `kompile usage cost` | `/todos`, `/progress-reports`, `/cost`, `/usage` |
| Resume one or all sessions | `kompile resume`, `kompile resume-all` | `/resume`, `/resume-all`, Web workspace sidebar |

---

## Where to go next

- [Standard Daily Workflow](./daily-workflow.md) — How to initialize a project, observe quota & costs, create skills via `skill_manager`, stage edits with `draft`, and rein in subagents
- [CLI vs. Web Harness](./cli-vs-web.md) — Choose between terminal and browser (or use both)
- [Quickstarts by Audience](./quickstarts.md) — Vendor-specific setup for Codex, Claude, Antigravity (`agy`), GitHub Copilot, OpenCode, OpenRouter, Fireworks, Together, and Local Models
- [Why Kompile Is Opinionated](../concepts/opinionated-harness.md) — Deep dive into the harness philosophy
- [The CLI Harness](../concepts/cli-harness.md), [How the Chat REPL Works](../concepts/chat-repl.md), & [The Web Harness](../concepts/web-harness.md) — UI outline, keybindings, turn/wake routing, and configuration
- [Edit Coordinator & Message Bus](../concepts/edit-coordinator-message-bus.md) — Multi-agent file locks, named FIFO locks, RAM/GPU admission lanes, durable mailboxes, and `CoordinationMessageMandate`
- [Monitors & Reactive Wake-Ups](../concepts/monitors.md) — Automatic process completion monitors, `process_notify` subscriptions, advisory `monitor_edit` lock watchers, resource waiters, and the `sleep`/`timeout` ban
- [The Enforcer](../concepts/enforcer.md), [The Judge](../concepts/judge.md), and [Subagents](../concepts/subagents.md) — How guardrails, verification, and delegation work

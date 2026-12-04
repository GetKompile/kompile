# How a Kompile Session Works

From opening a repository to getting a verified answer back, here is what you actually see — and what Kompile does for you automatically on every agent turn.

```mermaid
flowchart TD
    START["1. Open a Session"] --> NEW["New chat\nkompile chat → auth & model"]
    START --> RES["Pick up where you left off\nkompile chat --continue / kompile resume"]
    NEW --> PROMPT["2. You Send a Prompt"]
    RES --> PROMPT
    PROMPT --> CTX["3. Kompile Enriches the Turn\n• Pulls relevant memories & past incidents\n• Appends your reminders & AGENTS.md\n• Loads active skills & pending wakes"]
    CTX --> LOOP["4. Agent Works With Guarded Tools\n• Reads, searches, edits, builds & tests\n• Permissions & Enforcer guard every call\n• Steer, queue follow-ups, or background (Ctrl+B)"]
    LOOP --> DONE["5. Wrap Up & Save\n• Optional Judge check & auto-compaction\n• Transcript, diffs, cost & memories saved\n• Switch vendor mid-chat or resume anytime"]
```

---

## 1. Starting a session (or resuming one)

### First time: auth → model → chat

Open your repository and launch Kompile in the terminal (or browser):

```bash
cd /path/to/your/repo
kompile chat               # Terminal UI
# or
kompile chat --web         # Browser workspace on :8081
```

On first run, Kompile walks you through three quick choices and saves them so future launches drop you straight into the prompt:

1. **How you want to run** — **Standard Chat** (Kompile's own agent loop with any provider/model), **Passthrough** (run Claude Code, Codex, Antigravity `agy`, or OpenCode inside Kompile), or **Resume** an existing session.
2. **Sign in / pick a provider** — OAuth login (Claude, ChatGPT/Codex, Antigravity, GitHub Copilot), API key (Anthropic, OpenAI, OpenRouter, Fireworks, Together, Gemini, etc.), or a local model.
3. **Pick a model** — Choose from live models returned by your provider (plus thinking/reasoning effort where supported).

> [!TIP]
> You can also skip menus with direct flags (`kompile chat --provider openai --auth oauth --model gpt-5.6-sol`) or run `kompile onboard` once to detect installed CLIs and import existing chats.

### Returning later: resume (even on a different vendor)

You don't start from scratch when you close your terminal or switch tools:

```bash
kompile chat --continue          # Resume your most recent chat in this repo
kompile resume                   # Browse chats across Kompile, Claude, Codex, agy, OpenCode, Cursor, etc.
kompile resume-all               # Reopen all recently active chats after a reboot or crash
```

Want to continue an existing conversation on a **different vendor**?

- **At resume time**: `kompile chat --resume <id> --provider openrouter --model anthropic/claude-sonnet-4-5` or `kompile resume --session-id <id> --agent codex`.
- **Mid-conversation without exiting**: Run `/auth` (or `/provider`) in terminal chat — or `/model <vendor>:<model>` in the Web Harness — to change vendor, account, or model while keeping your conversation and background tasks intact. See **[Import, Resume & Vendor Switching](../concepts/import-and-resume.md)**.

---

## 2. What happens on a standard agent turn

Suppose you type:

> *"Fix the OAuth token refresh race condition and add a regression test."*

Before the model even generates its first token — and while it works — Kompile runs a predictable three-step turn lifecycle.

### Step 1: Context is assembled automatically

Kompile builds the turn context around your prompt so you don't have to repeat standing instructions or re-explain repo conventions:

- **Relevant memories (`<memory_context>`)**: Kompile pulls in your standing rules and top matching entries from project (`.kompile/memory/`) and global (`~/.kompile/memory/`) memory — plus warn-only notes from relevant past incidents so the agent avoids repeating known traps. See **[Persistent Memory](../concepts/memory.md)**.
- **Your reminders (`<kompile_reminders>`)**: Any standing project or user reminders you configured (for example, *"Plan before making changes"*, *"Run tests before finishing"*, or build-command rules) are attached to the turn automatically. See **[Reminders](../concepts/reminders.md)**.
- **Repo instructions & skills**: Your project's `AGENTS.md` / rules are loaded, and your saved `/skills` prompt templates are available on demand. Optional heavy tool groups (crawl, graph, delegation) stay deferred until activated so they don't bloat every prompt.
- **Pending background updates**: If a background build finished or a subagent completed while you were away, Kompile delivers that notification into the turn so the agent sees the latest state.

### Step 2: The agent explores, edits, and runs tools (with guardrails)

As the model streams its response, it works through Kompile's structured tools rather than blind shell commands:

- **Explore first**: Reads exact file ranges (`read`), searches code (`grep`, `glob`, `code_search`), and navigates symbols (`lsp`) instead of dumping whole files.
- **Plan & track**: For multi-step tasks, maintains a visible live checklist (`todowrite` / `/todos`) and can delegate parallel subtasks (`task`, `multi_task`) using cheaper worker models configured in `/subagent-config`.
- **Permissions & Enforcer**: Every tool call passes through your permission settings and deterministic **Enforcer** checks — catching common mistakes before they happen (like editing a file without reading it first, running raw `sed`/`cat` instead of structured file tools, or destructive git resets).
- **Live steering while it runs**:
  - Type a follow-up and press **`Enter`** mid-turn to queue it for the next turn (press **`↑`** on a blank prompt to edit your queued draft).
  - Press **`Ctrl+B`** to push a slow subagent or build to the background while you keep chatting.
  - Press **`↓`** below the prompt to inspect live process logs or message a running subagent directly.
- **Automatic quota failover**: If your active provider or account hits a quota wall before producing output, your configured `/model failover` ladder automatically continues the turn on the next backup account or vendor — without overwriting your preferred primary model.

### Step 3: Verification, optional Judge check, compaction & saving

Before handing control back to your prompt:

- **Verification**: The agent checks modified files (LSP diagnostics, builds via `build`, unit tests) and reports concrete results.
- **Optional Judge audit**: If enabled (`/judge`), The Judge reviews the turn for unverified claims, skipped tests, or drift from your goal and feeds corrections back before accepting completion.
- **Auto-compaction**: On long sessions, Kompile automatically summarizes older turns before hitting the model's context window (`/auto-compact`), keeping your memories and active instructions intact.
- **Saved automatically**: Your conversation transcript, file diffs (`/diffs`), token/cost breakdown (`/cost`, `/usage`), and any new memories the agent saved are persisted under `~/.kompile/conversations/` — immediately resumable from the terminal, browser (`kompile chat --web`), or another vendor.

---

## 3. Everyday commands to know

| When you want to… | Run this |
|---|---|
| Start chatting (or open browser UI) | `kompile chat` / `kompile chat --web` |
| Resume your last chat or pick any chat | `kompile chat --continue` / `kompile resume` |
| Switch vendor, account, or model mid-chat | `/auth` (or `/provider`) · `/model` |
| Set up automatic backup vendors for quota limits | `/model failover` |
| Check what the agent remembers or save a rule | `/memory` · `/recall <topic>` (or tell the agent *"remember this"*) |
| Inspect spend, quota meters, or recent file diffs | `/cost` · `/usage` · `/diffs` |
| Free context tokens or reclaim disk space | `/compact` · `/gc` |
| Adjust display layout, guardrails, or subagents | `/ui` · `/enforcer` · `/judge` · `/subagent-config` |

---

## Where to go next

- **[Standard Daily Workflow](./daily-workflow.md)** — Practical day-to-day routine: initializing a repo, watching `/cost` & `/usage`, creating `/skills`, staging with `draft`, and capping subagents.
- **[Import, Resume & Vendor Switching](../concepts/import-and-resume.md)** — Resuming across all supported vendors (`claude`, `codex`, `agy`, `opencode`, etc.) and switching vendors live mid-conversation.
- **[Persistent Memory](../concepts/memory.md)** & **[Reminders](../concepts/reminders.md)** — How `<memory_context>` and `<kompile_reminders>` keep agents aligned across turns.
- **[The Enforcer](../concepts/enforcer.md)** & **[The Judge](../concepts/judge.md)** — Pre-tool guardrails and post-turn quality/drift checks.
- **[How the Chat REPL Works](../concepts/chat-repl.md)** — Under-the-hood architecture: `SetupWizard`, session bootstrap, the six-stage agent execution loop, input routing, and crash-safe event wakes.

---
title: How the Chat REPL Works
description: Internal architecture of kompile chat — input priority pipeline, JLine/TUI scroll-region isolation, async turn ownership, message queueing, mid-turn steering, deferred modals, and crash-safe event delivery.
---

# How the Chat REPL Works

`kompile chat` is not a blocking `readLine → HTTP request → print` loop. It runs an **asynchronous, event-driven terminal REPL** that keeps your prompt responsive while tokens stream, tools execute, subagents report progress, background builds finish, and peer agents send messages over the coordination bus.

## Component architecture

`ChatRepl` is intentionally kept as a thin interactive shell that wires together six focused subsystems:

| Component | Responsibility |
| --- | --- |
| **`ChatRepl`** | Owns the JLine `Terminal` / `LineReader`, `KompileTui` layout, input line routing (`submitInteractiveLine`), status bar, activity panel, and lifecycle hooks. |
| **`ChatCommandRouter`** | Parses and dispatches all `/` slash commands (stateless commands immediately; exclusive modal/network commands deferred until turn release). |
| **`ChatMessageHandler`** | Owns turn execution under a single `turnDispatchLock`: async interactive turns, synchronous headless/crawl turns, external wake injection, `.pending-events.json`, judge/supervisor interrupting feedback, quota auto-continue, and model failover. |
| **`MessageQueueManager` + `MessageQueue`** | Disk-backed FIFO queue for user messages and bridged peer mail that arrive while the LLM is busy, with inline `Up`-to-edit, reordering, and auto-dequeue. |
| **`AgenticChatLoop`** | Multi-round model + tool-calling loop with Enforcer pre-tool gates, Judge post-turn audits, automatic context compaction, and backgroundable tool phases. |
| **`SessionLifecycleManager` & `AuxiliaryChatRepl`** | Session restore/resume, local-vs-server mode switching, and side-channel auxiliary/judge chats that can steer the main session. |

Two operational modes run through the same REPL shell:
- **Local mode** (default `cli-harness`) — direct LLM API streaming (`DirectLlmClient`) with local tool execution inside `AgenticChatLoop`.
- **Server mode** (connected to `kompile-app` via MCP SSE) — inline RAG chat, server-side agent streaming, and MCP tool execution.

## How every input line is routed (`submitInteractiveLine`)

When you press **Enter**, `ChatRepl.submitInteractiveLine` evaluates the line in strict deterministic order so interactive prompts, queue edits, and modals never collide with streaming turns:

1. **Active queued-message edit** — If you pressed `Up` (or `/queue-edit`) to edit a queued message, the entire line (even if it starts with `/`) updates that existing queue item instead of dispatching a duplicate.
2. **Pending permission prompt** — If a tool requested interactive confirmation (`PermissionService`), the line answers that approval prompt.
3. **Pending interactive question** — If a local `QuestionTool`, a tool-host `wake.question`, or a served OpenCode agent question is awaiting user input, the line routes straight back as the answer.
4. **Deferred interactive command on blank Enter** — If a modal/network slash command was deferred while a turn was running and the turn has now released, pressing Enter on a blank line opens that command on the main JLine reader thread.
5. **Mid-turn deferral of exclusive slash commands** — While a turn owns the model (`isTurnOwnerActive()`), slash commands that open nested JLine modals, wait on network logins, or rebuild session history are **never run on the reader thread** (which would wedge streaming `printAbove` behind JLine's reader lock):
   - **Deferred until turn release**: `/auth`, `/provider`, `/setup`, `/model`, `/thinking`, `/install`, `/resume`.
   - **Executed immediately mid-turn**: stateless inspection and queue commands (`/help`, `/queue`, `/queues`, `/jobs`, `/cost`, `/usage`, `/status`, `/ui`, etc.).
6. **Subagent activity view routing** — If the Activity Panel is focused on a live subagent and the input is not a `/` command, the line is sent directly as a follow-up to that subagent (if the subagent has already ended, the REPL returns cleanly to `Main` and dispatches the message there instead of dropping it).
7. **Main dispatch** — Leading `/` commands go to `ChatCommandRouter` (rendered via `tui.runCommandOutput`), and ordinary text is recorded in the transcript scroll region and handed to `ChatMessageHandler.handleChatMessage`.

## Terminal rendering without corrupting your typing

Inside `KompileTui`, the terminal is split into a scrollable transcript region, a reserved activity/inspector panel, a live status bar, and the JLine input editor at the bottom:

- **Thread-safe output above the prompt**: Background streaming tokens, tool logs, and notices are recorded into `KompileTui` and emitted through JLine's `printAbove` path (`ChatCompleter`), so async output never overwrites text you are actively typing.
- **No scroll-region corruption from autocomplete**: Slash-command completion candidates render inside the reserved activity panel rather than below the JLine prompt row, preventing tab-completion from scrolling the transcript.
- **Debounced subagent & activity refreshes**: Subagent output chunks and metadata coalesce on a `50 ms` timer and route strictly to the selected subagent's activity view — never polluting `Main`.

## Turn ownership, queueing, and steering

All turn transitions are serialized under `ChatMessageHandler.turnDispatchLock`:

### Interactive async turns vs. synchronous headless turns

- **Interactive sessions** dispatch each accepted turn on a dedicated worker thread (`standard-chat-dispatch`) while the main thread immediately returns to JLine `readLine`.
- **Headless / crawl sessions** (`--prompt`, `--force-agentic`) run synchronously on the calling thread (`synchronousTurnLock`) so one-shot callers do not exit or tear down the transcript before the requested turn finishes.

### Message queue while busy

When a turn is active and you submit another prompt (or a peer broadcast arrives via `AgentBroadcastManager`):
- The message is appended to the disk-backed `MessageQueue` and shown in the queue indicator.
- You can inspect (`/queues`), edit (`Up` or `/queue-edit <id> <text>`), reorder (`/queue-move <id> <n>`), remove (`/queue-remove <id>`), or flush (`/queue-send` / `/queue-send-all`) queued messages at any time.
- When the running turn finishes, `MessageQueueManager` automatically dequeues and dispatches the next item (unless auto-dequeue is paused or the head item is currently open for editing).

### Backgrounding a running turn (`Ctrl+B`)

Pressing `Ctrl+B` during a backgroundable phase releases the prompt into a **direct input lane** for the active turn without transferring ownership away from it. New lines can feed the running task directly, and completion wakes automatically release blocking waits so you do not have to press `Ctrl+B` manually just to receive a background build or subagent completion.

### Interrupting feedback (`handleUserFeedback`)

Judge policy violations, supervisor feedback, and side-channel `AuxiliaryChatRepl` control messages enter through `handleUserFeedback(message, interrupt)`:
- If a turn is currently running, the feedback is enqueued under `turnDispatchLock` **before** publishing cancellation (`cancel(false)` when `interrupt=true`), guaranteeing the replacement turn can never be accidentally cancelled by the previous turn's abort signal.
- User-submitted input or feedback immediately disarms any pending quota auto-continue timer and re-arms the `/continue` budget so the human always stays in control.

## External events, wakes, and crash-safe `.pending-events.json`

`kompile chat` acts as a reactive wake target for asynchronous work across both the local JVM and external MCP tool hosts:

- **Local process exit monitors** (`process action=launch monitor=true`)
- **Subagent completions & idle watchdog alerts** (`SubagentIdleWatchdog`)
- **Edit-coordinator wakes** (`AgentBroadcastManager` delivering `wake.*` for released edit locks, granted named locks, freed RAM/GPU lanes, and peer mail)

Every wake enters `ChatMessageHandler.handleExternalMessage(event)`:

1. **Crash-safe persistence first**: Before returning `true` to the caller (which allows the bridge to acknowledge the mailbox message), the handler mirrors the event into `<transcript>.pending-events.json` beside the session transcript.
2. **Busy-turn injection vs. idle wake**:
   - If the session is **idle**, the handler batches any held events and immediately dispatches a wake turn.
   - If a turn is **running**, the handler either injects the event at the next tool/model boundary or holds it for turn completion (automatically releasing blocking waits).
3. **Resume replay with staleness protection**: If the chat restarts (`/restart`), is interrupted, or crashes before a turn logs the event, `startAcceptingExternalMessages()` reloads `.pending-events.json` on the next launch and delivers the remaining events. Any event that waited longer than **1 minute** (`LATE_EVENT_AGE`) is prefixed with a `[Late delivery: this event arrived at ..., Xm ago. Check the current state before acting on it.]` header so the model verifies current state instead of acting on stale assumptions.

## Continuity, failover, and restart lifecycle

Built directly into the REPL turn loop are safeguards for long-running sessions:

- **Per-session model failover (`SessionModelLadder`)**: Loaded fresh per turn so wizard edits take effect immediately without restarting; transient provider errors or quota limits fail over down the configured ladder.
- **Usage-limit auto-continue (`UsageLimitAutoContinue`)**: Watches provider rate-limit reset windows (e.g., 5-hour quota resets) and resumes automatically once the window opens — unless the user types first, which immediately disarms it.
- **Seamless `/restart`**: Marks the session as restarting (`noteSessionRestarting()`) so cancelling the in-flight turn does not look like a user Escape, preserves the transcript and `.pending-events.json`, and hands off to `SessionRestartLauncher` to resume cleanly.

## Related docs

- **[Edit Coordinator & Message Bus](/concepts/edit-coordinator-message-bus)** — the file-based coordination bus, durable mailboxes, `HostWakeOutbox`, and `AgentBroadcastManager` that feed the REPL
- **[Monitors & Process/Subagent Browser](/concepts/monitors)** — automatic completion monitors, `process_notify`, `monitor_edit`, and the interactive Process & Subagent Browser (`↓` / `Enter` / `Delete`) below the prompt
- **[CLI Harness (TUI & Config)](/concepts/cli-harness)** — visual layout, keybindings, mouse controls, and layered configuration
- **[How a Kompile Session Works](/getting-started/how-it-works)** — user-facing walkthrough from `kompile chat` to tool turns
- **[The Web Harness](/concepts/web-harness)** — browser UI over the same session/turn model with bounded SSE reconnect
- **[The Enforcer](/concepts/enforcer)** & **[The Judge](/concepts/judge)** — pre-tool gates and post-turn audit feedback wired into the REPL

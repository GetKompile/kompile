# Harness feature parity: CLI and web chat

## Scope

This audit covers recent managed-chat harness additions, especially subagent policy,
model failover, retained child controls, and the settings that reach the running loop.
The web chat launches the CLI headless harness; separate browser controls must still
be wired explicitly. Sharing a configuration class alone does not establish parity.

## Configuration and runtime changes

- `/subagent-config` is available over web input and in the settings dialog. It uses
  `SubagentConfigCommands` and `SubagentConfig`, the same policy store as terminal chat.
  Concurrency is process-wide: `-1` is unlimited, `0` disables new children, positive
  values cap active children. Model-ban patterns retain the CLI's glob semantics.
- Main-chat `/model failover` (alias `/model ladder`) and independent child failover
  use the existing `SessionModelLadder` and `SubagentConfig` stores. Reading menus
  does not create configuration. Session changes do not rewrite project/global
  defaults; child defaults do not modify the main-chat ladder.
- Browser edits are drafts until Save. The fallback picker uses the CLI setup
  catalog's canonical provider/authentication metadata, saved credential references,
  model choices and thinking choices. It never collects a fallback API key.
- Configuration accepts only the route fields `provider`, `model`, `credentialName`,
  `label`, `thinking`, `authenticationMethod`; no token/API-key fields are accepted.
  Invalid drafts, duplicate routes, invalid indices and trailing JSON are rejected
  before persistence. Parsing errors are not echoed, to avoid reflecting pasted secrets.
- The headless runner must install the same per-turn `ModelFailoverController` used
  by terminal chat. A UI-only ladder would not enable automatic failover. Retry is
  at the existing request boundary, not by redispatching the whole user task.

### Headless command forms

```text
/subagent-config
/subagent-config max 2
/subagent-config ban vendor/blocked-*
/subagent-config unban vendor/blocked-*
/subagent-config clear-bans
/subagent-config save {"maxConcurrent":2,"bannedModels":[],"failoverEnabled":true,"failoverRungs":[]}
/model failover
/model failover save {"enabled":true,"rungs":[{"provider":"openai","model":"chosen-model","credentialName":"work","authenticationMethod":"api-key","thinking":"high"}]}
/subagent-config failover save {"enabled":true,"rungs":[]}
```

Both failover commands also support `status`, `on`, `off`, `clear`, `remove N`,
and `order FROM TO` (one-based positions). The full `save` command is atomic at
its existing store boundary. A settings change queued during a live web run applies
when dispatched; it does not silently restart an in-flight request.

## Audit matrix

| Feature | CLI / web result |
| --- | --- |
| Subagent concurrency and model bans | Same policy/admission path; browser settings added. Admission is per JVM, not across browser panes. |
| Lead and child failover configuration | Separate browser draft editors use existing CLI stores. |
| Lead failover execution | Headless request-boundary wiring added; bounded controller and safe retry reused. |
| Child failover execution | Already shared through `DirectSubagentRunner`, preserving child identity and admission lease. |
| Agent-requested task backgrounding | Web hook added through the manual detachment lifecycle; plain exec stays synchronous. |
| Retained child follow-up / cancel | Existing live web controls; bounded by the owning run. |
| Durable child resume | Settings picker lists/inspects project children and continues the same id through the existing `subagent_resume` tool, with current role/permissions, admission and writer locks. |
| Child route / usage telemetry | Existing activity UI, estimates distinguished from measured values. |
| Automatic test milestones | Shared capture/reports plus model-free web `/test-milestones`, reusing the CLI parser/formatter with project-only store containment. |

## Durable children, milestones and truthful telemetry

The settings dialog's **Saved child conversations** picker uses `/subagents saved`,
`/subagents show <exact-id>`, and an explicit `/subagents resume` JSON request with
`session_id` and `prompt`. Reading does not require provider configuration. The
browser renders at most 30 plain-text messages/64 KiB, never markup or route sidecars.
Resume executes the real shared tool once, not a prompt asking the primary model to
resume. It keeps the child id, inherits the current caller's authority, rechecks
project scope and lock ownership, and supports cancellation/timeouts. Supervised
resume requires approval as delegation does; read-only list/show remain reads.

Structured native Claude Standard Chat is supported; opaque vendor passthrough,
server/local-serving and workflow continuations fail closed. Optional route/role
resume overrides are deliberately not accepted by this picker. Harness commands
are resolved before vendor passthrough, and command-only paths retain the actual
agent, role, timeout, session identity and server flags.

Web `/test-milestones` uses the terminal's flags and formatting but only the current
project's milestone store. Global-home records and escaping store/file symlinks
are excluded. The shared parser also rejects duplicate count and conflicting
session selectors consistently across CLI and web.

Usage-only SSE events preserve token counts but omit unmeasured cost, duration,
throughput and turn count. Optional shared types and rendering distinguish missing
measurements from legitimate measured zeroes. Invalid/NaN/negative measurements
are not displayed as real readings (`INC-7e2b5bf55d82`).

## Existing shared behavior and boundaries

- Web process/activity controls already expose retained child output, targeted
  follow-up/cancellation, process logs and watcher controls. Ownership and permission
  checks remain in the CLI. See [web-chat-live-controls.md](web-chat-live-controls.md).
- Direct native children use shared admission, role/model policy and failover logic;
  opaque vendor CLI tasks and remote/server routes do not gain automatic task replay.
- Safety refusals and unsafe partial responses must not trigger failover. Credential
  selection pins references; changing provider must not inherit another account's key.
- Web controls are not terminal key-binding emulation or durable daemon recovery.
  Browser reconnect does not replay input and server shutdown does not resume work.

## Qualification

Executed 2026-10-29:

- Offline `kompile-cli-main` focused suite: **209 tests across 14 classes**, zero
  failures/errors/skips (`proc-009`). Includes real local HTTP request-boundary
  failover with a completed tool result, real `TaskTool` automatic detachment,
  synchronous opt-out, cancellation and shared CLI regressions.
- Independent combined browser settings + saved-account-only chooser specs:
  **16 passed** (`proc-007`).
- Chat development build with strict Angular templates: **passed** (`proc-006`),
  with four unrelated unused-component import warnings.
- Frontend boundary check: **648 files, zero violations** (`proc-003`).

Initial failures were corrected: class-scoped test-home state needed per-test
isolation, the old terminal-only catalog expectation changed, and the plain-exec
teardown test must retain the loop's bound ledger session identity.

Review dispositions: read-only investigation accepted; runner wiring accepted after
independent tests; browser implementation accepted with parent shared-chooser and
metadata integration; automatic backgrounding accepted with the parent fixture fix.
No live provider-backed quota-exhaustion smoke, native build, or redeploy was performed.

Focused regression coverage belongs in `WebHarnessSettingsTest`,
`HeadlessAgentRunnerFailoverTest`, `WebChatSetupTest`, and the browser settings and
route-field specs, alongside the existing failover/admission/ladder suites. Source
changes require rebuilding the CLI and web CHAT frontend/application together.
Provider-backed quota exhaustion and deployed-browser qualification are separate
from deterministic local tests; an unredeployed running JVM still uses its old code.

### Continuation qualification (closes the three audit follow-ups)

All three identified follow-ups are now implemented. Final combined validation:

- **331 CLI tests / 25 classes**, zero failures/errors/skips (`proc-020`).
- **48 web harness-adapter tests**, zero failures/errors/skips (`proc-014`).
- **50 browser tests**, including 27 token-usage cases (`proc-013`). The repaired
  token spec was removed from both historical exclusion lists; an explicit include
  alone had silently selected no tests for that file.
- Strict chat development build and boundary check: **passed**, 651 files and zero
  boundary violations (`proc-015`); the same four unrelated unused-import warnings.

The parent corrected an invented controller method reference, replaced a private
ledger fixture dependency with the public transcript-registration API, added the
supervised resume mutation guard, and preserved structured native Claude support.
The independent reviewer task produced no usable review because its required host
policy reviewer was unavailable; no unsupported review claims were accepted. Parent
source/safety review and the executed regression suites are the validation basis.

Remaining qualification boundaries: no live deployed-browser/vendor-quota smoke or
redeploy. The history reader parses the full transcript before bounding its response;
filesystem real-path checks are not descriptor-atomic against concurrent replacement.
These are not a claim of universal terminal-keybinding or hostile-filesystem sandbox parity.

## Further command-to-UI coverage

The settings dialog additionally exposes:

- **Automatic hooks:** list trusted commands, add project/global hooks, edit ordered command
  lists with individual timeouts, enable/disable and delete. Commands can be added, removed
  and reordered in a staged draft. Every mutation requires explicit confirmation, reset
  when the hook draft changes; the UI warns that global scope affects other projects.
  It reuses `HooksTool` and `HookManager` and never runs a hook while configuring it. Commands are stored as
  plain configuration, not a secret vault; prefer trusted script paths over embedded tokens.
- **Detailed tool permissions:** show default, per-chat override, role and effective levels.
  Staged allow/ask/deny edits and restore-defaults persist only to this web chat's
  workspace-stamped sidecar, not global settings. Fresh web workers and explicit host
  commands apply them through `PermissionService`; role rules remain higher priority.
  Saving a policy, including Restore defaults, disables launch-wide skip-prompts for
  that chat so it cannot silently defeat the selected policy. Chats without saved
  permission settings keep their prior launch behavior.
  A user can inspect and restore a self-imposed read denial. `ASK` requires a usable
  approval channel and never silently becomes `ALLOW`. The editor covers the shared
  core permission catalog; it is not an arbitrary dynamic-MCP permission-key editor.
  Role tool allowlists independently restrict availability, even when a permission
  level is `allow`.
- **Judge guidance:** edit/save/cancel durable feedback directly, preserve failed drafts,
  clear existing feedback, and display its state in quiet configuration snapshots.
  Live-only approvals and one-shot overrides remain intentionally separate.
- **Queued messages:** edit message contents and reorder by stable id using the existing
  `/queue-edit` and `/queue-move` handlers, with failed drafts retained.

Hook/permission changes are available only to a permitted Standard Chat operator;
restricted roles, delegated children, workflow/product contexts and opaque/remote
management are refused. Hooks use a one-call confirmation fork, never permanent
caller auto-approval. Settings stores reject escaping symlinks/foreign workspace state.
Malformed permission state blocks execution instead of silently restoring broad access.

Model-free forms use the following web adapters:

```text
/permissions
/permissions save {"overrides":{"bash":"ask"},"confirmed":true}
/hooks
/hooks apply {"action":"add","scope":"project","event":"PreToolUse","matcher":"^read$","command":"/trusted/check.sh","timeout":30,"confirmed":true}
```

Validation for this addition: **330 CLI tests / 28 classes** (`proc-027`) and
**60 browser tests** (`proc-024`) passed, with zero failures/errors/skips. The latter
also ran the strict chat build and the **653-file, zero-violation** boundary check;
the same four unrelated unused-import warnings remain. Coverage includes real host
resume with a persisted `task:deny` and skip-permissions enabled: no provider request
occurs. Initial own JSON-reader/checked-exception compile errors and an asynchronous
form-disabled assertion were corrected, not suppressed. Two concurrently modified
milestone test classes were left to their owner, not charged to these changes.
No live user settings, deployed jars or running applications were changed.

### Ordered multi-command hook editor

The browser no longer sends multi-command entries back to the terminal for structural
edits. It deep-copies every command and timeout into a Save/Cancel draft and submits the
entire ordered `hooks` array in one confirmed mutation. Blank commands, invalid timeouts
and empty lists cannot be saved. Reordering, adding, removing or changing a field clears
confirmation; a refusal retains the complete draft and requires new confirmation.

The same `hooks` field is supported by the terminal JSON command and native tool schema,
not a web-only file writer. `HookManager` validates the complete replacement before its
existing atomic write. The array cannot be mixed with scalar `command`/`timeout`, and
unsupported handler fields/types are refused. Existing scalar-command and timeout-only
edits retain their prior semantics; partial matcher edits leave the command list intact.
No execution semantics, automatic approvals or role ceilings are changed.

Continuation validation: **64 browser tests**, the **653-file, zero-violation** boundary
check and the strict chat development build passed (`proc-031`). The first CLI batch
ran 125 tests and caught a new terminal-JSON fixture/allowlist mismatch, corrected in
source. Its rerun (`proc-030`) stopped before compilation because the concurrent
structural split added an uninstalled `kompile-cli-tool-api` dependency. Final CLI
validation, including two additional saved-order/short-circuit executor cases, is
pending that owner's install-ready notice; it is not claimed as passing. No deployment
or live configuration changes were made.

## Task, progress and subagent reports (2026-11-25)

Web input now answers, between runs and from the terminal's own stores keyed by the web
session id (`WebTaskReports`): `/todos`, `/todos-ongoing`, `/todos-completed`,
`/todos-canceled`, `/progress-reports [n]`, `/progress-reports-subagents [n]`,
`/dashboard-tasks [session:ID]` (owner counts, the `todoread` page and the subagent runs
the chat launched) and `/subagent-breakdown [id|latest]`. Terminal and web share
`ProgressTool.command`, `TodoWriteTool.view` and `DashboardCommands.tasksReport`, so the
two outputs cannot diverge. The browser offers them in slash autocomplete, not as welcome chips.

`ChatCommandCatalog` was missing four router commands: `/install`, `/ui`, `/workflow`
(now `TERMINAL_REQUIRED`) and `/subagent-breakdown`. A missing builtin fell through to
skill lookup on web, so `/workflow` expanded a same-named project skill there, while
the terminal ran the team command. `WebTaskReportsTest` now fails when a completer
command is missing from the catalog; only the managed passthrough/enforcer REPL
commands are exempt.

Validation: 228 CLI tests across 11 classes and 53 browser specs passed, with zero
failures/errors/skips. Not redeployed.

### Round 2 (2026-11-25)

- **Catalog-driven slash menu.** `kompile chat --capabilities` `commands[]` rows now carry
  `description` (`ChatCompleter.description`) and `live` (`isLiveRunCommand`). `AgentService`
  keeps the rows that are `SUPPORTED` or live as `harnessCommands`. The unified chat builds its
  menu from them (live first), and falls back to the static lists only when the harness sent
  no catalog.
- **`/subagent-breakdown` is project-scoped.** A breakdown records the parent's
  `workingDirectory`, and the web lists only breakdowns that ran in the session's project
  (`SubagentBreakdown.commandForProject`). The terminal keeps its own session-scoped list.
- **`/stats`, `/dashboard` and `/dashboard-<topic>` on web.** Both surfaces go through
  `DashboardCommands.report`, so the output is identical, including the `tokens` journal
  totals and the `summary` discovery line. `/dashboard-processes` reuses the between-runs
  `/processes` resolution. `/timeline` is covered in Round 3 below.
- **Bare `/subagents` matches the terminal.** It lists the delegation targets (built-in plus
  custom agents, with model). Saved durable children moved to `/subagents saved`.
- **Structured todos and task edits.** `/todos done|cancel|reopen|start <id>` (both
  surfaces) goes through `TodoWriteTool.userEdit` → `todowrite update`. Web todo outcomes carry
  `items[id,subject,status,priority]`. The command dialog's Tasks panel (`TaskReportsComponent`)
  loads tasks, progress reports, subagent reports and `/dashboard-tasks`, and offers per-task
  Done/Cancel/Reopen.
- **Progress reports in the UI.** Available on demand from the same panel. The live notice is
  covered in Round 3 below.
- **`/plan` persists per session.** `/plan on|off` writes `planMode` to `ChatSessionStateStore`.
  `HeadlessAgentRunner` enables planning mode on the next run, except on a durable resume or
  under a product policy. Bare `/plan` reports the current state. Passthrough agents still
  refuse `/plan`.

Validation: the CLI classes passed (`WebTaskReportsTest` 16, `WebDurableSubagentsTest` 11,
`DashboardCommandsTest` 17, `ChatCompleterTest` 54, `TodoWriteToolTest` 48,
`WebCommandResolverRoleFastTest` 62, `ChatHarnessCapabilitiesTest` 4, among others), along
with 77 chat-app specs and 46 kompile-ui-shared specs, with zero failures. Not redeployed.

### Round 3 (2026-11-25)

- **Web runs write the activity journal.** A live web run (`HeadlessAgentRunner` with
  `WebHarnessControls`) opens the terminal's own recorder, `ChatRepl.TimelineLifecycle`, for
  its session and project. It records `run.started`/`run.resumed`, `turn.started`/
  `turn.finished` per turn, `tool.started`/`tool.finished`/`tool.denied`, and the run's
  processes (`BackgroundProcessManager.bindTimeline`), then `run.closed`. The headless
  `onToolDenied` keeps closing the tool card, as the interface default did. Journal failures
  warn and never fail the run.
- **`/timeline` and `/dashboard-timeline` on web.** `WebTaskReports.timeline` renders the
  terminal's `DashboardTimelineCommands` over that journal, with the same selectors,
  `inspect:ID` and `tokens`. Each web request answers one page, so `next` and `follow`/`stop`
  (which need a view that stays open) return INVALID and say why; older events come from
  `to:ISO_INSTANT`. The catalog marks `/timeline` and every dashboard topic `SUPPORTED`.
- **Live progress-report notice.** When a harness tool call posts a progress report
  (`progressReportPosted` mirrors `ProgressTool.isPost`, including `mcp__*__progress`), the
  unified chat shows a snackbar once per call. **View** puts `/progress-reports` in the input
  without sending it, so a running turn is not interrupted.
- `WebHarnessControlsTest.typedNativeChildTranscriptAndTelemetryRemainVisibleAfterCompletion`
  timed out under load (a 4 s run deadline, and a timed-out run publishes no final snapshot).
  It now has a 15 s upper bound and asserts that the run completed.

Validation: 18 CLI classes passed with zero failures, including the new
`HeadlessWebTimelineTest` (a real web run against a fake model is read back through web
`/timeline`), `WebTaskReportsTest` 17 and `WebHarnessControlsTest` 39. 81 chat-app specs
passed. Not redeployed.

### Round 4 (2026-11-25): remaining session, agent and broadcast commands

- **Session reports on web.** `WebSessionReports` answers `/diffs [n]`, `/sessions` and
  `/conversations`, `/transcript` and `/history` (the last 64 KiB; the reply names the full
  file), `/recall <query>` (`ChatMemory.search`), and `/status` (mode, route, local agent,
  role, planning mode, transcript, tools and memory status). They read the same owners the
  terminal reads. `ChatDiffsCommand` is public now, and the new `ChatListings` renders the
  conversation, tool and agent tables for both the terminal router and the web.
- **Agent listings.** `/tools` and `/local-tools` list the tools this chat's agent would get.
  MCP bundle tools join once a run starts its servers, and the reply says so. `/agents` and
  `/local-agents` list primary agents, subagents and the recorded workflow team. `/roles` opens
  the role menu (`data.menu == "role"`). `/ask` and `/agent-chat <message>` become a model turn.
- **Broadcasts.** `/message-broadcast <message>` queues durable mail for every other active
  agent. It goes through the new `CoordinationStateManager.relayBroadcast`: the web chat sends
  through a short-lived `forCli` manager, and `broadcastMessageAs` would have mailed that
  manager's own throwaway id as the "host". A manager cannot use the web session's id either,
  because its `shutdown()` deregisters that id and would remove a live run's presence.
  `/loop-broadcast` edits the session's broadcast loops in the file the terminal schedules
  from (`ScheduledLoopManager.stateFileForBroadcasts`), and `run <id>` sends one now. Web
  requests never fire loops on a schedule.
- **Answers during a live run.** `ChatCommandCatalog.DURING_RUN` (REPORTS minus `/plan` and
  `/dashboard-processes`) is answered right away instead of waiting for the run to finish.
  `/status context` answers from the live loop's context inventory; between runs it returns
  LIVE_SESSION_REQUIRED.
- **Timeline paging.** `/timeline next` resumes a cursor saved per session
  (`~/.kompile/web-session-state/<id>.timeline-cursor.json`, refused for another
  conversation). Timeline outcomes carry `data {menu:"timeline", older}`, and the Tasks panel
  has **Timeline** and **Older** buttons, with Older enabled only by `data.older` (text is
  never parsed). `follow`/`stop` stay terminal-side because the web chat already streams each
  run's activity live; the reply says so.
- Fixed while testing: `ResumeTool.permissionKey()` is null by design, which made the shared
  tool table (terminal `/local-tools` too) throw from `List.of`. It now shows `none`.

Validation: 15 CLI classes passed with zero failures (`WebSessionReportsTest` 14, including a
peer agent that receives a broadcast while the relay does not, `CoordinationMailboxTest`,
`ChatCommandRoutingTest`, `WebHarnessControlsTest`). 82 chat-app specs passed. Not redeployed.

### Round 5 (2026-11-25): timeline follow and the last unsupported commands

`ChatCommandCatalog` no longer reports any command as NOT_YET_SUPPORTED on web.

- **Timeline follow.** Replaces the Round 4 decision above: follow is now on web too. A web-json
  input with `timelineFollow:true` (and only a `sessionId`) runs
  `DashboardTimelineCommands` follow mode headlessly in `WebTimelineFollow`. It prints an NDJSON
  `{"type":"timeline","text","at"}` line each time the journal changes, then
  `{"type":"timeline_end","reason"}`. Follow ends after 30 minutes, when stdout closes, or when
  the view stops. `GET /agents/chat/timeline/stream` (web-chat, SSE) runs that one-shot CLI
  and relays the lines as `timeline` / `timeline_end` events. Each chat has one follow (a second
  replaces the first), with at most 16 in total. Closing the stream ends the CLI process. The
  Tasks panel's **Follow** toggle streams the journal, between runs as well as during them. A
  dropped stream shows "disconnected" and does not reconnect, because each connection starts a
  process. SSE fits because the stream only goes one way; Stop just closes it.
- **`/config` and `/provider`.** These show the chat route (mode, agent or provider/model/base
  URL, whether an API key is set without showing any of it, and the config file). They answer
  with `data {menu:"session-config", section:"route"}`, which opens Session configuration once
  the turn completes. Arguments are refused: changes go through the dialog.
- **`/resources`.** Runs `ResourcePolicy.command`. Changes (`set`, `rule`, `add`, `inherit`,
  monitor changes) need management permission. The interactive wizard is refused and the reply
  names the one-line `rule` form.
- **`/tool` and `/local-tool <name> [json]`.** Runs one tool directly as the chat's run
  principal (agent or role, with saved permissions). An ASK decision is denied, because no
  operator is attached to approve it, and the reply points to Session configuration →
  Permissions. Background launches (`bash background:true`, `process action=launch`) are
  refused. Standard chat permissions allow `bash.destructive` by default, so `/tool bash` can
  run `rm` unless a rule says ask or deny.
- **`/crawl`.** `status` lists runs (or shows one), and `events <run> [n]` shows its ledger.
  `pause|resume|step|approve|stop [run]` write a request to the run's `control.jsonl`.
  `CrawlRunStore` polls that file every 500 ms in the running process, applies the request
  through the run's controller, and records the applied event. The web reply waits up to 3 s for
  that event and otherwise says when the request will apply. Requests already in the file when a
  run opens are never replayed. Controls need management permission and refuse ended runs.
- **Passthrough chats** (Claude Code, Codex and other native lanes) now answer session reports
  (`ChatCommandCatalog.PASSTHROUGH_REPORTS`) and `/crawl` / `/resources`, using the default
  local agent as a read-only principal. Kompile-agent listings (`/tools`, `/agents`, `/status`,
  `/tool`) still do not apply there.
- **`/dashboard-processes`** answers during a live run from the run's own process panel.
- **`/tools` between runs** lists the configured MCP servers (`McpConfigStore`) with their
  scope, without starting them, and points to `/tool`.
- Fixed while testing: `ChatCommandRoutingTest` read the real `~/.agents/skills`; it now uses
  `@TemporaryUserHome`. `CustomSkillLoader` now logs a skill named after a built-in command
  (for example `workflow`) as a clash with that command instead of as "invalid name".

Validation: 16 CLI classes, 288 tests, zero failures (`WebSessionCommandsTest` 7,
`WebTimelineFollowTest` 2, `HeadlessPassthroughRunnerTest` 20, `WebHarnessControlsTest` 39).
web-chat `KompileCliHarnessClientTest` and `AgentChatControllerHarnessTest` passed. Karma:
84 chat-app specs and 55 shared specs (including the `followTimeline` EventSource relay) passed.
Not redeployed.

### Round 6 (2026-11-25): commands that were refused even during a live run

Twenty-six commands were labeled LIVE_SESSION_REQUIRED, but nothing on web ever ran them.
Between runs the resolver refused them as needing "a durable live-session runtime", and a live
run passed them to the same resolver, which refused them again. Each now either runs from its
durable owner or says what does the same job on web.

- **Run on web** (`WebMaintenanceCommands`, catalog set `MAINTENANCE`):
  - `/title [text]` shows the transcript title or writes it (`ChatHistory.renameSession`). A
    rename carries `data.renamed`. The runner then publishes the `title` event, and the page
    applies the rename the way it applies one typed in the chat list, so it wins over generated
    titles. Reading the title renames nothing. It also works in passthrough chats.
  - `/memory` shows status, `show`, `search <query>` and `compact [global] [apply]`. The
    on/off source toggles change a running terminal session's memory, so they say so.
  - `/auto-compact` shows and saves the compaction settings later runs use, always in the saved
    config and never in the session-overlaid route. The grammar lives in `AutoCompactSettings`,
    which the terminal router now calls too.
  - `/gc` uses the terminal's grammar (now `GcTool.parseCommand`, shared with the router) and
    runs as one gc tool call with the run's agent and approvals, like `/tool`.
  - `/mcp` lists the configured servers. Reconnecting the servers of a running Claude Code
    route stays in the terminal.
  - `/agent` and `/local-agent` show the run's agent. Switching agents belongs to the agent menu,
    and switching roles to `/role`.
  - `/mode standard|plan` is `/plan off|on`.
  - `/enforce` and `/enforcer` are `/judge`, as in the terminal.
  - Changing auto-compaction, applying gc and applying memory compaction need management
    permission. Reports and dry runs do not.
- **Terminal-bound, now TERMINAL_REQUIRED with the web counterpart:**
  - `/restart` and `/reset` point to a new chat or `/clear`. `/reset-all` has no web
    counterpart.
  - `/passthrough` and `/forward` point to the agent menu.
  - `/resume` and `/resume-all` point to the chat list and `/sessions`.
  - `/image`, `/file`, `/attach` and `/attachments` point to the attach button.
- **Bound to a running terminal conversation** (still LIVE_SESSION_REQUIRED, now with an
  accurate reply): `/compact` points to `/auto-compact`, `/auto-dequeue` to `/queue-status`,
  `/direction` and `/deflection` to `/judge`. `/rag` applies only to server-mode chats, and the
  terminal refuses it in local mode too.
- Fixed while testing: `/enforce` and `/enforcer` replied labeled `/judge`; the reply now keeps
  the name typed.

Validation: 14 CLI classes, 267 tests (`WebMaintenanceCommandsTest` 7 covers every command
above, including management refusals and the shared gc grammar). The one failure, the label
above, is fixed, and the affected classes were rerun green (`WebCommandResolverRoleFastTest` 62,
`HeadlessPassthroughRunnerTest` 20, `ChatTitleCommandTest` 1). Karma: 69 chat-app specs,
including the `/title` rename and the session-config opener. Not redeployed.

### Review of rounds 5 and 6 (2026-11-25)

Three read-only reviews covered crawl and `/tool`, maintenance commands, and timeline follow.
Each finding was checked against the code before anything was changed. The fixes:

- **`/auto-compact` save target.** A change was written into whatever config the chat ran
  with. With no config file, that was the route built from the environment, which
  `saveLoadedOrGlobal` wrote to the global config. With flag overrides (`--model`), it was a
  copy that wrote the override into the project file. Now it is shown from the route but saved
  only to a file the user saved (`WebCommandResolver.savedConfig`): the chat's pinned session
  settings, else the project or global file. With no such file it refuses and writes nothing.
- **Management fails closed.** `managementAllowed` allowed an unknown route (no config at all).
  It now needs a local standard route.
- **`/gc purge chats`** removed `chats`, the only target, and so purged every default store.
  It now refuses and points to `/gc chats`. `/gc memory apply` is case-insensitive. The
  terminal prints a failed gc title as a warning.
- **`/tool local_code_index {"action":"index"}`** started a background index job (the default)
  that outlived the request. It is refused like other background launches, unless
  `"background": false` is passed.
- **Crawl controls for a dead run.** A run whose process died without a closing event still
  counted as active. `/crawl stop` then reported "applies at the next poll", but a resumed run
  skips earlier requests. `run_started` now records the owner's pid and start time, and a run
  whose owner is gone (`BackgroundProcessManager.isProcessAlive`, the lease liveness check)
  takes no controls and reports why. Ledgers without them keep the old rule.
- **Crawl control mailbox.**
  - A truncated or replaced `control.jsonl` resets the read offset.
  - A control the controller refuses no longer drops the rest of its batch.
  - Each request starts with a newline, so a line a dead writer left unfinished cannot swallow it.
  - User info in a crawl URL is stripped before it reaches the ledger, which any chat can read.
  - `kompile crawl --resume` restores its checkpoint before the control watcher starts.
  - The offline worker's setup after `open` sits inside the try that closes the run.
- **Timeline follow.**
  - A quiet follow writes a `timeline_heartbeat` line every 15 s. The server relays it as an
    SSE comment, so a closed browser fails the send and stops the harness at once, instead of
    holding one of the 16 slots for up to 30 minutes. The CLI notices a dead server the same way.
  - The relay reads lines with a bound, and replaces an oversized page with a notice instead
    of dropping it silently.
  - Check, replace and register happen under one lock, with a closed guard after `close()`, and
    any failure after registration releases the slot.
  - The cap, a start failure, a replacement and shutdown reach the page as `timeline_end`
    reasons (EventSource cannot read a status body).
  - `timeline_end` is printed after the view closes.
  - `timelineFollow` input rejects every other field, as its contract says.

Checked and left as is:
- `/tool` approves ASK prompts when the chat skips permissions, as that chat's runs do.
- A failed `/config` still opens Session configuration, where the remedy is.
- A `/crawl` control waits up to 3 s on the request thread to report the control applied.
- An unrestricted `/gc run --yes` also applies memory dedupe. That is the gc tool's existing
  behaviour, but its help lists only chats, trash, journals, logs and temp; it needs a decision.

Validation:
- CLI: 12 classes, 219 tests, all green. New coverage: the env-only refusal and saved-file
  target of `/auto-compact`, an unknown route refused management, `/gc purge chats`, a
  `local_code_index` background refusal, a dead-owner run refusing controls, the
  truncated and partial-line mailbox with user info stripped, heartbeats with the end line
  last, and `timelineFollow` field rejection.
- web-chat: `KompileCliHarnessClientTest` 53 (heartbeat comment, oversize notice, cap reason,
  bounded line reads) and `AgentChatControllerHarnessTest` 13, all green.
- Not redeployed.

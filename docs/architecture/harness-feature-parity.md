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

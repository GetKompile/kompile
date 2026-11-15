# Resumable Subagents — Design (NOT IMPLEMENTED)

Status: design complete; **Phase 1 implemented and tested** (direct-path durability,
naming, resume service, boundary guards). Phases 2 (MCP tools) and 3 (subprocess
providers) remain design-only.
Scope: `kompile-cli/kompile-cli-main` chat subagents and the kompile MCP stdio server.

## 0. Identity boundary — subagents stay subagents (hard rule)

Resumability changes how long a subagent lives; it never changes what a subagent is.

1. Resumable subagent transcripts are **never** listed by the main kompile resume
   flow: not in `kompile resume` (TUI or CLI flags), not in
   `ChatHistory.listResumableConversations()`, not in `/resume`. The existing
   `subagent-` filename exclusion in `ChatHistory.listConversations` and
   `ResumeTool.isResumableKompileSession` is load-bearing and stays exactly as is.
2. A resumed subagent is resumed **as a subagent**: a child of the resuming caller,
   run through the same delegation machinery (`SubagentRunner`), reported through
   the same subagent lifecycle rows, subject to the same permission/supervision
   re-derivation as a fresh delegation. Resume is never a promotion into a main
   conversation, and there is deliberately no migration path from a subagent run to
   a main-chat session.
3. Resumable subagents get their own listing surface (`SubagentResumeService`, the
   `/subagents` command, the `subagent_list`/`subagent_resume` MCP tools). The main
   resume flow and the subagent resume flow never share listing code.
4. Artifacts keep the `subagent-<agent>-<uuid8>` id/prefix forever. If any future
   resume-surface forgets to filter, the prefix still excludes these files.

Guard tests for both directions are part of the plan (§12): resumable subagents must
not leak into the main listing, and non-resumable behavior must not change.

## 1. Problem

Subagent work in kompile chat is throwaway today:

- `DirectSubagentRunner` keeps child conversations in a bounded in-memory map
  (`MAX_RETAINED_SESSIONS = 16`, `trimSessions()` evicts). When the session or the
  parent chat ends, the child's conversation is gone. Nothing is written to disk on
  the direct path.
- The MCP stdio path (`DirectSubagentRunnerStdio`) already writes a prose transcript
  (`~/.kompile/conversations/subagent-*.txt`), but every resume listing deliberately
  rejects it (`ChatHistory.listResumableConversations` filename filter,
  `ResumeTool.isResumableKompileSession`). It is a record, not a resume source —
  and this design keeps it that way.
- Subprocess (CLI-agent) children keep provider-native session files, and the runner
  already records `nativeSessionId` per run — but subagent runs are not resumable
  anywhere, and they are unnamed.
- Subagents cannot be given durable names or titles; a follow-up conversation about
  "that explorer run" has no handle to attach to.

Goal: make subagent runs **opt-in resumable, named, titled, persistable across
providers, and resumable through an MCP tool** — as subagents — without making
resumability the default and without touching the main resume flow.

## 2. Product contract

1. A delegation may declare itself resumable. Everything else behaves exactly as
   today (default off).
2. A resumable subagent run has:
   - a stable **id** (existing `subagent-<agent>-<uuid8>` shape — see §5.1),
   - an optional **name**: a user-chosen unique slug (`dsp-investigation`),
   - a **title**: display string, auto-derived from the task description
     (`ChatSessionTitle.fromPrompt`) and overridable.
3. The transcript is persisted in a form that can be replayed into a live child on
   the direct path, or fed back into a provider on the subprocess path.
4. Cross-provider: a run started on provider A can be resumed on provider B, either
   via the provider's native resume mechanism (same provider) or by context replay
   from the portable ledger (different provider). The result is still a subagent of
   whoever resumed it.
5. Resumption is exposed three ways, all backed by one service:
   - the parent chat following up on its own child (existing retained-session path,
     now surviving eviction and restart),
   - a dedicated interactive command (`/subagents list|show|resume|rename|prune`) —
     separate from `/resume`,
   - MCP tools (`subagent_resume`, `subagent_list`) served by the kompile stdio
     server.
6. Non-goals: resumable-by-default; any change to `kompile resume`, `/resume`, or
   `ResumeTool`'s listings; promoting a subagent run to a main conversation;
   resumability for workflow-team participants in phase 1; a second transcript
   store; server-side (kompile-app) storage; silently resuming a child into a
   different parent's permission context; resurrecting expired raw tool-result
   caches.

## 3. Opt-in semantics ("a mode we can run and use")

Three opt-in layers, evaluated per delegation (first match wins):

1. **Per call**: `TaskTool` gains an optional `resumable` boolean parameter
   (default absent = false) and an optional `name` string. `resumable=true` with no
   `name` auto-names from the description slug; a name implies resumable.
2. **Per agent**: custom agent definitions (`.kompile/agents/`, `CustomAgentLoader`)
   gain an optional `resumable` flag, applied when a TaskTool call does not pass one.
3. **Session default**: chat config gains `subagents.resumable` (default `false`)
   and an interactive toggle (`/subagents mode on|off`) for a live session, so a
   user can "run in resumable mode" for an afternoon and turn it off again.

Non-resumable runs: no sidecar, no registry entry, unchanged transcripts, unchanged
eviction behavior. Resumable runs additionally persist (§5) but still count against
the same in-memory retention bounds — resumability is about disk durability, not
about keeping more live sessions.

What resumability does **not** imply: a cancelled run mid-turn resumes from its last
committed exchange; uncommitted pending turns were already rolled back by the
compactor and are not resurrected. Large tool outputs that were Tier-1 shrunk or
whose raw handles expired replay in their compacted form; the design does not
pretend to restore expired raw results.

## 4. Current building blocks this design composes (verified in tree)

| Primitive | Location | Role in this design |
|---|---|---|
| `CompactionService.ConversationEntry` (+ `Attachment`, `ToolOutcome`, `EntryType`) | `chat/render/CompactionService.java` | The portable ledger record: SYSTEM/USER/ASSISTANT/TOOL_CALL/TOOL_RESULT with tool ids and outcomes. Already public, already the compactor's projection unit. |
| `DirectSubagentCompactor` projection + `committedMark`, `replayCandidate` | `chat/agent/DirectSubagentCompactor.java` | Authoritative committed child history; `replayCandidate` is a protocol-correct wire replay (dangling tool calls closed with synthetic cancellation results). Resume = persist this projection, rebuild via this replay. |
| `DirectLlmClient.addToHistory` / `addReplayedToolCalls` / `addReplayedToolResults` / `clearHistory` | `chat/config/DirectLlmClient.java` | Replay sink used by `replayCandidate`; no client changes needed. |
| `ChatHistory` + `KompileTranscriptFormat` headers (title, agent, cwd, started), `writeTitleOverride`, `logSessionTitle`, `renameSession`, `readSessionTitle` | `chat/ChatHistory.java`, `cli-common/.../KompileTranscriptFormat.java` | Existing transcript store and metadata; extended, not replaced. |
| `subagent-` transcript convention and its exclusion filters | `ChatHistory.listConversations`, `ResumeTool.isResumableKompileSession` | Keeps child transcripts out of the main-chat resume listing. This design hardens the convention into a tested contract (§0, §12): resumable subagents get their own listing, the main one never changes. |
| `recordNativeSessionId` / `resolveNativeSessionId` / `normalizeNativeSessionId` | `chat/ChatHistory.java` | Per-provider native session mapping for the subprocess path. |
| `SessionHarvester` + `ResumeTool` cross-agent format conversions (openai/anthropic/markdown/jsonl) | `harness/eval/SessionHarvester.java`, `chat/tools/ResumeTool.java` | Reused only as **format-conversion utilities** for cross-provider replay preamble; `ResumeTool`'s listing/resume behavior itself is untouched. |
| `CrossAgentResumeCompactor` | `chat/tools/CrossAgentResumeCompactor.java` | Existing cross-agent resume projection helper; reused for provider-B preamble builds. |
| `ChatSessionTitle.fromPrompt` | chat utilities | Auto-titling. |
| `StdioTaskTool` / `StdioMultiTaskTool` / `StdioQuorumTaskTool` wiring in `McpStdioCommand` | `main/mcp/McpStdioCommand.java` | Registration point for the new MCP resume tools. |
| `SubagentRunner` interface (`sendMessage`, `canSendMessage`, lifecycle listener) | `chat/agent/SubagentRunner.java` | The resume service hangs off this contract; `DirectSubagentRunner` already implements follow-ups for retained sessions. |

Gap inventory (the only genuinely new code):
- the direct path writes no transcript today → add ledger persistence for resumable runs;
- no name/unique-slug concept → add name allocation + uniqueness;
- no subagent-scoped resume listing → add one (main listing untouched);
- no MCP resume tools → add two thin tools over the resume service;
- subprocess resume arg mapping per provider → add a small provider table (the
  main-chat resume flow already contains the per-provider resume knowledge to lift).

## 5. Storage design

### 5.1 Identity and file layout

Session id keeps the existing shape `subagent-<agentSlug>-<uuid8>`. This prefix is
the machine-enforced identity boundary from §0 — every existing and future
main-resume filter keys on it, so resumable runs inherit exclusion for free. No
other marker is required for exclusion; the header flag below only marks *what is
resumable*, never *where it lists*.

Resumable runs add:

```
~/.kompile/conversations/
  subagent-<agent>-<uuid8>.txt                    # prose transcript (already exists in stdio path; direct path starts writing it for resumable runs)
  subagent-<agent>-<uuid8>.ledger.jsonl           # NEW: portable committed ledger, one ConversationEntry per line
  subagent-<agent>-<uuid8>.runs.json              # NEW: run metadata (small, append-tolerant)
```

The `.ledger.jsonl` is the machine-replay source; the `.txt` remains the
human-readable record and title/cwd metadata carrier. This mirrors the existing
sidecar pattern (attachments stored beside the ledger under their digest) rather
than inventing a database. The `.runs.json` records the append-only run list:
`{runId, startedAt, provider, model, parentSessionId, nativeSessionId?, endedAt?,
exit: ok|error|cancelled|interrupted}` — a run is one parent turn against the child.

### 5.2 Ledger format

One JSON object per line, serialized from `CompactionService.ConversationEntry`:

```json
{"type":"USER","role":"user","content":"Investigate the flaky test","ts":1730000000000}
{"type":"TOOL_CALL","role":"assistant","content":"{\"pattern\":\"...\"}","toolName":"grep","toolCallId":"call_01","ts":...}
{"type":"TOOL_RESULT","role":"tool","content":"<output>","toolName":"grep","toolCallId":"call_01",
 "outcome":{"error":false,"terminal":false,"rawChars":18231,"exitCode":0},"ts":...}
```

Write policy (crash-safe by construction):

- Append on commit only. The single flush point is where the child history became
  durable: after `DirectSubagentCompactor.commitThroughPendingOutbound()` (successful
  exchange) and after a Tier-2 compaction rewrite (flush the rewritten projection in
  full — the compactor's projection is the source of truth, the ledger mirrors it).
- Tier-1 shrinks (`shrinkInPlace`) rewrite old lines in place → rewrite the ledger
  file atomically (temp file + move) using the same transform, so the ledger never
  diverges from what would actually be replayed. Rewrites are bounded (compaction
  events are rare and the projection is compacted-sized).
- On resume, lines are parsed back into `ConversationEntry`s and replayed via the
  existing `replayCandidate` logic; a dangling `TOOL_CALL` without a result gets the
  synthetic cancellation result exactly as Tier-2 does today — one code path, not two.
- `outcome.rawResultHandle` values are persisted but marked stale on replay (handles
  expire ~15 minutes); a resumed child is told raw output is summarized, never
  re-fetched.

### 5.3 Transcript header extension

`KompileTranscriptFormat` header gains optional metadata lines (all absent today =
non-resumable, back-compatible):

```
[resumable: true]
[name: dsp-investigation]
[title-override: DSP plan cache investigation]   # existing title-override mechanism
[parent-session: cli-abc123]
[ledger: subagent-<agent>-<uuid8>.ledger.jsonl]
[provider: direct|claude|codex|qwen|opencode|gemini|pi]
[model: <model id>]
```

No header field changes listing membership anywhere: `resumable: true` makes a run
visible to `SubagentResumeService` only.

## 6. Naming and titles

- **Name**: optional, user-visible slug, unique per local machine. Validation:
  `[a-z0-9][a-z0-9-_]{0,63}`, same charset rules as the agent-slug in the session id.
  Allocation checks all transcript headers (same scan `listConversations` already
  performs) and rejects duplicates with the conflicting id in the error. Renames are
  `writeTitleOverride`-style header updates on all three artifacts (or a single
  `name` header line — implementation detail, one mechanism).
- **Title**: auto-derived from the delegation description via
  `ChatSessionTitle.fromPrompt` at run start; overridable at any time by rename.
  Unnamed runs are titled but not name-addressable.
- Resolution accepts id, unique name prefix (when unambiguous), or exact name.
- A resumed child appends to the same artifacts under the same id/name. The new run
  records the adopting `parentSessionId`; previous parents remain in `.runs.json`.

## 7. Resume service

One service owns resume semantics for all callers (`SubagentResumeService`,
package `chat.agent`), so the CLI command, TaskTool follow-up, and MCP tool cannot
drift:

- `list(Path workingDirectory)` → summaries (id, name, title, agent type, provider,
  model, parent session, run count, last activity, cwd, last exit). Implemented as a
  scan of `~/.kompile/conversations` filtered to `subagent-*.txt` headers with
  `resumable: true`. This is a **new, separate listing**; it shares no code with
  `ChatHistory.listConversations`' output and cannot alter what the main resume
  surfaces show.
- `show(idOrName)` → ledger summary: turns, tool calls, providers used, last
  assistant message, run history.
- `resume(idOrName, prompt, options)` → rehydrates and continues (§8), returning a
  **live child** (a normal `DirectSession` / subprocess run) owned by the resuming
  caller — never a main-conversation import. Returns the child's final text (or
  streams via the existing lifecycle listener for the interactive path).
- `rename(idOrName, name|title)`, `prune(olderThan|idOrName)` — prune deletes the
  three artifacts and is explicit-only; nothing auto-deletes resumable runs.

Rehydration contract (the invariants that make resume safe):

1. The projection replayed is exactly the committed prefix the child would have had
   — same rule the compactor already enforces for failed requests ("rejected tail
   stays out of the checkpoint").
2. Wire validity is `replayCandidate`'s job (envelopes, tool-id pairing, synthetic
   cancellations) — reused, not reimplemented.
3. Supervision contracts, workflow bindings, permission overrides and parent context
   are **re-derived at resume time**, never restored from disk. A resumed child
   inherits the resuming caller's context — which is precisely what keeps it a
   subagent of the caller rather than a free-floating resurrected conversation.
   Workflow-participant children are refused for resume in phase 1 (the team's
   delegation graph is turn-scoped and silently re-attaching a child to a new team
   is wrong).
4. Model/provider for the resumed run may differ (§8). The ledger does not care;
   `replayCandidate` is protocol-aware per client.
5. A child being resumed while its original session is still live (retained in
   memory) is refused — resume targets persisted runs; live follow-ups keep using
   `sendMessage`. One writer per child transcript, enforced by a per-id file lock
   (`.lock` sidecar) so a parent chat and an MCP resume cannot interleave appends.

## 8. Per-provider resume paths

### 8.1 Direct-model children (`DirectSubagentRunner`)

- Persist: after each committed exchange, append ledger + prose transcript rows
  (direct path currently writes neither; resumable runs write both).
- Resume same model/provider: construct `DirectLlmClient` exactly as `runSubagent`
  does (config, model resolution, compactor `configure`, prompt-cache session id =
  child id for cache reuse), then replay the ledger through the extracted
  `replayCandidate` logic and deliver the new prompt through the normal
  conversation loop. The resumed run is a normal `DirectSession` owned by the
  resuming caller — retained-session follow-ups keep working afterwards, subagent
  status rows and lifecycle events apply as to any fresh delegation.
- Reuse detail: `replayCandidate` is private inside the compactor; the design lifts
  it into a shared package-private helper (e.g. `ConversationReplay`) used by both
  compaction and resume so Tier-2 and resume cannot diverge.

### 8.2 Subprocess (CLI-agent) children — same provider

- The child ran under a provider binary; its real conversation lives in the
  provider's own session files. `.runs.json` already records the `nativeSessionId`
  per run.
- Resume = relaunch the same binary with its resume flag and the recorded native
  session id (claude `--resume <id>`, codex `resume`, opencode/qwen/gemini
  equivalents — lifted from the existing main-chat resume flow, which already maps
  these; subagents reuse that table, they do not define a new one). The new prompt
  is delivered as the next user turn; output harvesting continues exactly as
  `SubprocessAgentRunner` does today, appending to the same kompile artifacts.
- If the provider lost its session file, resume fails with that fact; the fallback
  is explicit cross-provider-style context replay (below), never silent.

### 8.3 Cross-provider reuse

- Starting fresh on provider B from a run that lived on provider A: build a context
  preamble from the portable ledger using the existing conversion machinery
  (`KompileTranscriptFormat` migrate formats / `CrossAgentResumeCompactor` /
  `SessionHarvester`-shaped readers for foreign-native sources), then start a new
  child on B with that preamble plus the new prompt.
- The preamble is injected as a user-context block ("prior conversation, summarized
  for you; continue the task"), matching how the main Resume Tool already migrates
  conversations across agents — proven pattern, no new semantics. The result is a
  new subagent run on provider B under the resuming caller's delegation; the
  original run's artifacts stay intact and continue to be excluded from the main
  resume listing.
- Honest tiering: same-provider native resume is byte-faithful; cross-provider
  replay is context-faithful, not wire-faithful. `show` reports which kind a run
  supports (`native` / `replay` / `native+replay`).

### 8.4 What is deliberately not persisted/restored

- Raw tool outputs beyond their compaction form (handles expire; `ToolOutcome` keeps
  the *fact* of execution and size, not the bytes).
- In-memory-only state: queued follow-ups never delivered, mid-turn streaming.
- Parent permission grants: a resumed child re-asks under the resuming caller.
- Prompt-cache affinity: best-effort via the child-id prompt-cache session id, never
  relied upon for correctness.

## 9. MCP tool surface

Two tools registered in `McpStdioCommand` beside `StdioTaskTool`, plus injection
into in-chat agent tool sets alongside the task tools:

**`subagent_list`** — no required params.
```
{ "working_directory"?: string, "name_filter"?: string, "limit"?: int }
→ summaries: id, name, title, agent_type, provider, model, parent_session,
  runs, last_exit, last_activity, resume_kinds
```

**`subagent_resume`**
```
{ "id_or_name": string,           // required
  "prompt": string,               // required — the continuation task
  "agent_type"?: string,          // cross-provider retarget (§8.3)
  "model"?: string,               // request-scoped, same semantics as TaskTool
  "background"?: boolean }        // default true, same semantics as TaskTool
→ the child's final text (or completion notice when backgrounded), plus the
  child's id/name so the caller can resume again
```

- Both tools operate exclusively on the subagent registry. There is deliberately no
  parameter that could target a main conversation, and no tool variant that lists
  anything else — an agent holding these tools still cannot see main-chat resume
  data through them.
- Permission: reuse the `task` permission key — resuming **is** delegating work; a
  separate key would split the audit trail for no safety gain.
- The tool description states explicitly that resume re-derives permissions and
  supervision from the resuming caller (the child stays the caller's subagent), and
  that cancelled runs resume from the last committed exchange.
- Backgrounding reuses the existing async completion listener contract
  (`setAsyncCompletionListener`), so a backgrounded resume delivers its result as a
  system message exactly like a backgrounded `Task`.
- Explicitly out of scope: exposing this on the kompile-app server's MCP surface.
  The design is CLI-local by construction (`~/.kompile/conversations` is the store).

## 10. Interactive surface

`/subagents` — a dedicated command namespace, wired beside (never into) the
existing `/resume` command. `/resume` and `kompile resume` are not modified by this
design and continue to reject `subagent-` transcripts.

```
/subagents                     → list resumable runs (newest first)
/subagents show <id|name>      → ledger summary + run history
/subagents resume <id|name> [prompt]  → resume as a child of this chat
/subagents rename <id|name> <name|title>
/subagents prune <id|name> | --older-than <duration>
/subagents mode on|off        → session-wide resumable default (§3)
```

`resume` here rehydrates the persisted run into a subagent slot of the *current*
chat (the same slot a fresh TaskTool delegation occupies) — it does not load child
content into the main transcript, and the child's continued turns keep logging to
the child's artifacts.

TaskTool row rendering gains a `resumable` marker and, when present, the child's
name, so the parent conversation can reference children by name naturally.

## 11. Concurrency, lifecycle, and failure rules

- **One writer**: per-id file lock; a second resume attempt while live is refused
  with the lock holder named.
- **Crash safety**: ledger appends are fsynced at the commit point; partial trailing
  lines are dropped on read (JSONL tail tolerance) — the same "last committed prefix
  wins" rule the compactor already applies to failed requests.
- **Eviction**: in-memory retention bounds are unchanged. Resumed children occupy a
  normal `DirectSession` slot; oldest-eviction applies to them identically (their
  ledger is on disk, so eviction is cheap).
- **Failure of a resumed run**: same handling as any child run — status line, error
  surfaced to the caller, ledger untouched beyond the committed prefix (failed
  request rollback already excludes the rejected tail).
- **Deleted provider sessions** (§8.2): explicit failure with the native-session id
  in the message; fallback only on request.

## 12. Testing plan

- **Boundary guards (first-class)**:
  - `listResumableConversations()` (both overloads) and the `kompile resume` listing
    never contain a transcript whose id contains `subagent-`, including resumable
    ones — a resumable subagent must be invisible to the main flow in both filter
    directions.
  - `SubagentResumeService.list` never contains a non-`subagent-` transcript
    (no promotion path into the subagent registry either).
  - `ResumeTool.isResumableKompileSession` behavior unchanged — existing tests keep
    passing unmodified.
- Ledger round-trip: append/rewrite/read parity with the compactor projection,
  including Tier-1 shrink rewrite and Tier-2 rewrite rewrites.
- Replay safety: dangling tool calls closed with synthetic cancellations; mixed
  TOOL_CALL/TOOL_RESULT runs; empty/blank entries skipped (existing replay tests
  generalize).
- Naming: uniqueness rejection, rename propagation to all three artifacts,
  prefix-resolution ambiguity errors.
- Opt-in matrix: default off produces zero new artifacts; per-call flag; per-agent
  flag; session mode; precedence order.
- MCP tools: schema validation, error paths (unknown id, locked, refused workflow
  participant, missing provider session), background completion notification.
- Subprocess table: per-provider resume-arg mapping unit tests; native-session
  recording on every run.
- Cross-provider: preamble construction from ledger; format conversions via the
  existing migrate formats.

## 13. Phasing

1. **Phase 1 — direct-path durability + naming.** Ledger persistence in
   `DirectSubagentRunner` (resumable runs only), header extension, name/title
   allocation, `SubagentResumeService` with list/show/resume for direct children,
   `/subagents` command, replay-helper extraction (`ConversationReplay`), boundary
   guard tests (§12).
2. **Phase 2 — MCP tools.** `subagent_list` / `subagent_resume` in the stdio
   server + in-chat injection; background-resume wiring.
3. **Phase 3 — subprocess paths.** Native resume table per provider,
   native-session capture for subagent runs, same-provider resume; then
   cross-provider context replay.

Each phase is independently useful and none changes default behavior: with no
`resumable` flag anywhere, the system is byte-for-byte today's behavior plus unused
code paths — and the main resume flow is out of scope in every phase.

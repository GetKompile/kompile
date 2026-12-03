# CLI chat: harness-level enforcement of edit_coordinator for mutations

**Status: IMPLEMENTED (one pass, no follow-ups).** The §4 design landed as specified:
`EditEnforcement` (OFF/ADVISORY/ENFORCE, default ENFORCE) resolved once per coordinator
at construction from `HarnessConfig.editCoordinationMode` with env override
`KOMPILE_EDIT_COORDINATION`; `guardSessionEdit` in the same coordinator critical section
as `guardAgentEdit` (live foreign locks refuse, free targets auto-lock, stale/dead
holders evict, busy coordinator refuses without writing); `EditCoordinatorTool.guardEdit`
dispatches by mode+identity; `PatchTool` now carries a coordinator and guards all three
apply paths (apply_patch, single-file unified diff, header multi-file); the §7 shell gap
is closed in the same pass via `ShellEditLockGate` (redirects, tee, sed/perl/awk -i,
rm/mv/cp/dd/touch/ln/chmod, patch/git-apply targets) wired into both `bash` and
`process launch`; `WorkspaceEditApplier` refuses ENFORCE session-level acquires;
advisory post-write warnings are ADVISORY-mode-only. Post-write refusals of the old
warn-and-apply semantics are pinned per mode in `EditCoordinatorBatchTest`; the new
matrix lives in `EditEnforcementTest` (15) + `ShellEditLockGateTest` (10); all 167
touched-class tests green.

Design only — no implementation in this change.

## 1. Goal

Make multi-agent edit coordination a **harness-level correctness invariant** for every
file-mutating native tool call, instead of the current opt-in behaviour where coordination
only bites when the caller carries an explicit agent identity.

Non-goals:

- No LLM/policy judgement involved. Enforcement is deterministic.
- No change to lock file formats, ownership semantics, or lease maths.
- No enforcer-subsystem code paths (see §3).
- Shell `process`/`bash` file writes stay out of scope for the core (§7).

## 2. Current behaviour (as-is)

The guard chain, and where "optional" actually lives:

| Call path | Identity source | Today |
|---|---|---|
| `edit`, `write` | `EditCoordinatorTool.lockOwner(params, context)` — context's known subagent identity wins, else `agent_name`, else `null` | agent != null → `guardAgentEdit` renews lease + refuses CONFLICT pre-write. agent == null → **no guard at all**; after the write already landed, `conflictWarning`/`findConflictingLock` appends an advisory WARNING |
| `edit_batch`, `edit_patch` | same | same; per-file CONFLICT via `guard.conflictMessage(...)` when agent != null; advisory-only when null |
| `edit_coordinator` tool | same | register/release/renew operate under whatever identity was given; register is also how locks come to exist at all |

The decisive lines: `EditCoordinatorTool.guardEdit(...)` returns `null` when
`coordinator == null || agent == null`, and `CoordinationStateManager.guardAgentEdit`
returns `AgentEditGuard.allowed()` when `ownerAgentKey(agentName) == null`. So a plain
session-level edit — the default for every external MCP client (Claude Code, Codex, …)
that never passes `agent_name`, and for solo chat use — never refuses on a live
conflicting lock. It writes first and merely *warns afterwards*.

Coordinators are non-null at all five registry construction sites today
(`ChatRepl`, `HeadlessAgentRunner`, `EvalRunner`, `KompileNativeTaskRunner`, plus the
eval harness), so "no coordinator" is not the blocker — "no agent identity" is.

Prior art in-tree: commit `2088b8462` ("Harden CLI edit coordination…") introduced
`guardAgentEdit`, leases, and the pre-write refusals for agent-identity callers. This
design extends that same mechanism to session-level callers under a mode flag.

## 3. Why NOT the enforcer subsystem

The enforcer (`EnforcerJudge`, `EnforcerToolCallGuard`, `KeywordEnforcerEvaluator`,
`ShellMandatePolicy`, wired via `AgenticChatLoop.interceptToolCall`) is the wrong home:

1. **It is a review lane, not an invariant.** `interceptToolCall` runs only when
   `activeJudgeSnapshot.enabled()`; it can be toggled at runtime
   (`setInlineEnforcerEnabled`), fail-opens on unavailable judges, and is user-steerable
   (`/judge approve|feedback`). Lock correctness must hold when the judge is off, broken,
   or overruled.
2. **Wrong layer.** The enforcer wraps the *chat loop's* tool dispatch. Native tools are
   also reached from `DirectSubagentSupervision`, `ServerSubagentRunner`, MCP stdio
   sessions, and eval runs — a chat-loop interceptor cannot cover all of them; the shared
   guard call inside the tools (and the coordinator behind it) already does.
3. **Latency and recursion.** The enforcer judge is lazily constructed for good reasons
   (the MCP-injection stall documented on `EnforcerToolCallGuard`). A synchronous
   coordination check must cost milliseconds, never a model call.

Conclusion: enforcement belongs exactly where the existing guard lives — inside the
mutation tools via `EditCoordinatorTool.guardEdit*`, backed by
`CoordinationStateManager` — which is reachable from every host (chat, subagents, MCP,
eval) because they all share the same coordinator instance and tool classes.

## 4. Design

### 4.1 Mode knob

New enum on `CoordinationStateManager`, set at construction from `HarnessConfig`:

```
enum EditEnforcement { OFF, ADVISORY, ENFORCE }
```

- `OFF` — no coordinator activity from mutation tools at all (pure solo fast path).
- `ADVISORY` — today's behaviour, byte for byte (write applies, warning appended).
- `ENFORCE` — the new default: mutations are arbitrated by the coordinator (§4.2).

Source of truth: `HarnessConfig` field `editCoordinationMode` (string, default
`enforce`), next to the existing `editLockLeaseSeconds` in the
"Multi-agent edit coordination" block. Escape hatches:

- `~/.kompile/harness-config.json` → `"editCoordinationMode": "off" | "advisory" | "enforce"`
- env `KOMPILE_EDIT_COORDINATION=off|advisory|enforce` (wins over config) for CI and
  one-shot recovery, mirroring how other kompile knobs do env override.

Wiring: every `ToolRegistryFactory.create(...)` caller already holds a
`CoordinationStateManager`; they read the mode once (constructor arg or setter before
first use) so runtime toggling is not part of the invariant — restarting a session to
change safety mode is acceptable and avoids "the lock I checked a second ago" races.

Fail-closed rule: in `ENFORCE`, a null coordinator at registry construction is a
configuration error — log and degrade to `ADVISORY` with a loud banner (never silently
uncoordinated, never crash the REPL). Today all sites pass non-null, so this is a
guard rail, not a live path.

### 4.2 Guard semantics in ENFORCE

`CoordinationStateManager` gains a session-level counterpart to `guardAgentEdit`:

- `guardSessionEdit(Collection<String> absolutePaths)` — runs inside the **same
  coordinator `FileLock` critical section** used by `guardAgentEdit` and does, per path:
  1. If another **live** owner (other session, or sibling agent — reuse
     `heldByAnotherOwner` + `!isStale` + `holderIsDead`) holds the file → refuse with
     `EditLockEntry`-carrying CONFLICT (reuse `AgentEditGuard`'s message machinery;
     "lost" branch is n/a for session semantics).
  2. Else **auto-acquire/refresh the session-level lock** for this session (lock id
     `<sessionId>-<fileHash>`, the historical session-lock form) so the ledger reflects
     the write and *subsequent* calls — from any host — refuse.
- Session-level locks keep **no lease** (unchanged); liveness stays heartbeat/TTL +
  dead-holder eviction, as today.

`EditCoordinatorTool.guardEdit(...)` changes shape: it always consults the coordinator
when mode != OFF, dispatching to `guardAgentEdit` (identity present) or
`guardSessionEdit` (session semantics) — so all four mutation tools keep their single
call site, and the post-write advisory warnings become ADVISORY-mode-only.

Residual TOCTOU, stated honestly: between a successful guard and `Files.writeString`
there is a millisecond-scale window in which another host could acquire a lock. The
agent-identity path has the same window today and narrows it by extending the holder's
lease inside the section; a session writer cannot extend a lease it does not hold. The
guarantee ENFORCE actually gives is: **any conflicting lock live at guard time refuses
the write, and every successful write is preceded by an uncontested critical section** —
the same class of guarantee the file-lock bus gives everything else. Full exclusion
would need real file locks on target files; explicitly out of scope.

### 4.3 What each combination does (ENFORCE)

| Caller | Target lock state | Result |
|---|---|---|
| any (agent or session) | free | write proceeds; session lock auto-acquired, agent lock renewed |
| agent A | held by live agent B (sibling or other session) | **CONFLICT refused pre-write**, holder named, nothing written (today's agent path, unchanged) |
| session (no identity) | held by live other session/agent | **CONFLICT refused pre-write** (was: write + warning) |
| session (no identity) | held by *same* session (its own earlier auto-lock) | proceeds; heartbeat refreshed |
| any | held by stale/dead holder | evicted per existing rules (`isStale`, `holderIsDead`), write proceeds |
| any, coordinator busy > bounded wait | — | BUSY refusal, nothing written (agent path already does this; session path joins it) |
| NEW file via `write` | — | proceeds, lock created (registration-free; locks are auto-managed, not only via `register_edit`) |

`edit_coordinator` itself is unchanged; explicit `register_edit(s)`/`release_edit(s)`
keep working and remain the recommended contract for subagents sharing one MCP session —
auto-locking makes the *solo/external-client* path safe without teaching every client
the coordinator protocol.

### 4.4 MCP / multi-host coverage

Because enforcement lives in the coordinator and the shared tool guard, it applies
identically to: local chat REPL, native subagents (identity already set on their
`ToolContext`), external MCP clients over stdio (`KompileNativeTaskRunner` passes its
coordinator), web-headless runs, and eval. No per-host wiring.

## 5. Config & rollout

1. Land with default `ADVISORY` + tests (behaviour-preserving).
2. Flip default to `ENFORCE`; announce the env/config escape hatch. Solo workflows see
   zero functional change (no live conflicting locks exist); only genuinely contended
   edits change behaviour — from silent clobber+warning to refusal.
3. `OFF` remains for pathological cases (broken shared filesystem, perf-sensitive batch
   eval over thousands of micro-edits — the guard costs one FileLock round trip per
   mutation call, milliseconds; measure in step 2 before committing to the default).

Incident-lane note (INC-faba862d4c72 discipline): suite failures introduced by this
change are chargeable only where a stack intersects these files
(`EditCoordinatorTool`, `CoordinationStateManager`, the four mutation tools,
`HarnessConfig`, registry factory wiring). The known pre-existing
chat-reliability/KClaw/web-approval failures remain their owners'.

## 6. Tests (to write when implementing)

- ENFORCE: session-level `edit` refused with CONFLICT naming holder, file byte-identical.
- ENFORCE: session-level `write` to free file auto-creates the session lock; second
  session's write to same path refused.
- ENFORCE: same-session re-edit of own auto-locked file proceeds.
- ENFORCE: stale (lease-expired agent lock) and dead-session locks are evicted, write
  proceeds.
- ENFORCE: `edit_batch`/`edit_patch` — one contended file fails with CONFLICT while
  independent files in the same call still apply per existing per-file rules.
- ADVISORY: existing warn-after-write tests keep passing unchanged.
- OFF: no coordinator files touched by mutations.
- Null coordinator + ENFORCE degrades to ADVISORY with banner (registry factory test).
- Lease interplay: agent-identity renewals still win over session auto-locks for the
  same file (ownership contract in `CoordinationStateManager` unchanged).

## 7. Known gap: shell writes — CLOSED in the implementation

`process`/`bash` (`sed -i`, redirects, `tee`) bypass the tool guard. Closed in this same
pass: `ShellEditLockGate` statically extracts a command's write targets (redirect
`>`/`>>`/`2>`/`&>`, `tee`, in-place editors (`sed`/`perl`/`awk`/`python` + variants,
including sed's script-as-operand conservatively), destructive/attr verbs
(`rm`/`rmdir`/`shred`/`truncate`/`unlink`/`ln`/`chmod`/`chown`/`touch`), `mv` (source
AND destination — mv destroys its source), `cp`/`rsync`/`install` (destination only),
`dd of=`, and `patch`/`git`-apply targets, then refuses in ENFORCE when the coordinator
shows a live conflicting lock on any resolved target. Refusal-only by construction (no
lock ⇒ no refusal), so conservative over-extraction cannot produce false refusals;
variables and globs are skipped as statically unresolvable, which is the residual
best-effort boundary, never a false block. Wired into both `bash` (context coordinator
with edit_coordinator-registry fallback) and `process action=launch`.

## 8. Open questions — RESOLVED in the implementation

1. ~~Default flip timing~~ — landed directly on ENFORCE default; `advisory`/`off` remain
   one config/env line away. The warn-and-apply legacy path is pinned per mode in
   `EditCoordinatorBatchTest`, so both behaviours stay executable contracts.
2. ~~Auto-lock in ADVISORY/OFF~~ — no: ADVISORY stays byte-compatible with history; only
   ENFORCE auto-locks (asserted by `offDoesNoCoordinationWorkFromMutationTools`).
3. ~~UI surfacing~~ — deferred behind this note; refusals already carry the holder, lock
   id and session in the tool error, which the existing coordination panels can parse.

One mid-flight decision worth recording: the ownership contract ("a session-level lock
and an agent-scoped lock of the same session never conflict") makes a sibling agent's
lock invisible to session semantics — `heldByAnotherOwner(entry, null)` is false for
same-session holders. `guardSessionEdit` therefore arbitrates only cross-session
conflicts for identity-less callers, exactly like the historical acquire; explicit
`agent_name` remains the way siblings arbitrate against each other (unchanged contract,
unchanged tests).

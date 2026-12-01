# Session Model Failover Ladder (CLI chat)

Status: implemented for local model-managed chat and direct subagents. The numbered design below is historical background, not a claim that every proposed item shipped.
Scope: `kompile-cli/kompile-cli-main`, package `ai.kompile.cli.main.chat`.

## Configure failover

- `/model failover` (alias `/model ladder`) opens the chat fallback wizard; `/model ladder status` inspects it without opening a wizard.
- `/subagent-config failover` opens the independent child fallback wizard. The bare `/subagent-config` wizard also offers failover configuration; `/subagent-config status` includes it.
- Both editors stage add/remove/reorder/enable changes until Save. Cancel changes nothing. Each route selects provider, authentication route, an existing named credential (or native login), model and supported thinking effort. Add credentials with `/auth` first. Fallback files store references, never credential values.
- Chat uses global (`~/.kompile/model-ladder.json`) → session (`~/.kompile/conversations/<id>.model-ladder.json`) ladder precedence (with read-only fallback to a legacy project ladder only when no global ladder exists yet). Child defaults live in `~/.kompile/config/subagent-config.json`; runtime cooldowns/history are isolated under each child's durable session id.

## Continuation and safety

`ModelFailoverController` shares bounded selection, credential validation and cooldown logic. Retries occur at the rejected **request** boundary, not by redispatching the original task. Completed Kompile tool calls/results remain in the conversation once. Provider-native processes are retained where supported; a credential change may restart the process while resuming its native session. Automatic chat switches do not overwrite the chosen primary config.

Direct children keep their child id, admission lease, supervision and tools while switching. Current model bans/allowlists are checked again. Resumable children persist provider/auth/account reference/model/thinking, so `subagent_resume` continues on the saved route unless the caller explicitly selects another target.

Claude Code terminal quota/weekly-limit errors retain typed quota evidence and reset hints. A refusal never triggers failover. Cancellation, partial output or provider-native tool activity makes an uncertain failed request non-replayable: it stops rather than risking repeated side effects. Earlier completed Kompile-managed tool requests do not block continuation. Exhausted chat ladders retain the existing wait-for-reset behavior.

This does not automatically replay opaque vendor CLI subprocess tasks or remote/server-agent requests. Their existing explicit portable resume paths remain separate. Endpoint-specific credits/custom-endpoint profiles cannot be represented by the ladder's route schema and are not offered as portable fallback profiles.

## 1. Problem

A chat turn ends with a terminal provider failure whenever the selected
provider/credential is out of quota:

- `DirectLlmClient` classifies the HTTP/envelope response into
  `FailureKind.QUOTA_EXHAUSTED` (`ProviderResponseFailure.classify`, `:117`;
  consumed at `DirectLlmClient.recordKnownProviderFailure`, `:6005`).
- `DirectLlmClient`'s in-band connectivity loop only bridges **seconds-scale**
  transport failures (`streamChat`, `:584-672`); a multi-hour quota window
  always terminates the turn.
- Today the only recovery is `UsageLimitAutoContinue`: it parses a reset hint,
  **sleeps** for the window (default five hours), then re-dispatches the same
  message on the **same** model (`UsageLimitAutoContinue:119-161`, `:236-297`).
- Billing/credit exhaustion is deliberately *not* auto-continued
  (`UsageLimitAutoContinue:255-258`) because it needs human action.

So when a user has several usable models/accounts configured, an exhausted
quota still stops work for hours even though another model is one call away.

## 2. What already exists (do not rebuild)

| Mechanism | Where | Shape | Chat-path status |
|---|---|---|---|
| Judge failover: primary + backups + per-backend cooldown + swap sink | `chat/harness/ResilientJudgeBackend:48-207` | proven, working | judge/utility lane only |
| Model swap on quality score / rate limit, `swapCandidateModels`, `rateLimitFallbackEnabled`, `rateLimitCooldownMs`, `SwapEvent`, `setManualOverride` | `chat/harness/ModelRouter:61-208`, `HarnessConfig:47-53`, `PerformanceHarness:449-516` | built | **dead on the chat path** — `PerformanceHarness.onRateLimitError` has no caller |
| Wait-for-reset auto-continue | `chat/UsageLimitAutoContinue` | working | wired in `ChatMessageHandler` |
| Hot model/provider switch that keeps the conversation | `ChatRepl.updateChatConfig:4008` → `AgenticChatLoop.changeDirectSettings:1347` | working | `/model` only |
| Per-session config file | `ChatConfig.sessionConfigPath:191`, `bindSession:211`, `saveLoadedOrGlobal:1023`; bound in `ChatRepl:461` | working | yes |
| Per-provider named credentials (separate quota pools) | `ChatConfig.credentialProvider():148`, `getCredentialName():153`, `resolveRequestAuth():377`, `CredentialStore` | working | yes |
| Static model-family → provider routing | `chat/config/ModelRouting` | table | used by `resolve_model`, not a fallback chain |

The design below **extends the two proven shapes** (cooldown-ladder from
`ResilientJudgeBackend`, hot-switch from `ChatRepl.updateChatConfig`) and
**retires** the dead `ModelRouter` chat-path hook rather than adding a third
competing mechanism.

## 3. Gaps that block the feature

1. **Failure kind is destroyed before the decision point.**
   `DirectLlmClient.StreamResult` carries `failureKind` / `failureStatusCode`
   (`DirectLlmClient:6308-6389`), but `AgenticChatLoop` copies only
   `providerFailureMessage` and `contextOverflow` into its own `StreamResult`
   (`:5540-5551`, type at `:5994-6016`) and then throws
   `ProviderChatException(failure)` (`:2874-2883`, class at `:6024`).
   `ChatMessageHandler` therefore sees a `String` (`:1598-1601`, `:1941-1943`)
   and `UsageLimitAutoContinue` has to **re-derive** the category by string
   matching (`classify`, `:236`). Switching to a *different model* on the basis
   of a prose match is not acceptable.
2. **No typed reason for "this attempt never produced anything".**
   A switch is only safe when the failed attempt is replayable.
   `DirectLlmClient.StreamResult.isReplaySafe()` (`:6373`) already answers this
   precisely, and it is already used to gate login-refresh retries in the same
   loop (`:612`); it is not propagated upward.
3. **No session-level ladder.** `ChatConfig` has a single
   `provider`/`model` pair (`:61`, `:71`); nothing expresses "primary, then
   B, then C". `HarnessConfig.swapCandidateModels` is a flat model list with no
   provider and is gated behind the performance harness being enabled and
   initialized.
4. **No failover state.** Nothing records "model X is out of quota until T"
   per session, so a session would re-attempt a dead rung every turn.
5. **Volatile switch vs. user intent are conflated.** `updateChatConfig`
   persists through `saveLoadedOrGlobal()`, which writes the *session* file
   (`ChatConfig:1023-1051`). A temporary failover must not permanently rewrite
   the user's chosen primary.

### 2a. Implementation note — where the ladder config actually landed

The design below originally put the ladder on `ChatConfig`. Implementation
found `ChatConfig.java` held by another live session's edit lock, and — more
importantly — putting it there would have coupled the ladder to the
`copy()`/`saveLoadedOrGlobal()` hand-written field list, where a missed field
silently drops it.

The ladder therefore owns its own layered file (`SessionModelLadder`,
`chat/SessionModelLadder.java`), with the same precedence the chat config uses:

| Layer | Path | Purpose |
|---|---|---|
| global | `~/.kompile/model-ladder.json` | default ladder for every session |
| session | `~/.kompile/conversations/<id>.model-ladder.json` | per-session override + runtime state |

Later layers override earlier ones, and edits always land in the explicitly chosen
most specific layer (`session` inside a chat, else `global`). A legacy
`<project>/.kompile/model-ladder.json` is consulted only as a read-only fallback when
no global ladder exists yet, and is never written to. Runtime failover
state (active rung, cooldowns, swap history) lives in the same file as the
session layer and is never merged upward from a broader layer.

## 4. Design

### 4.1 Configuration (per session, additive, backward compatible)

New fields on `ChatConfig` (all `@JsonProperty`, all defaulted so existing
files load unchanged). `copy():330` is hand-written, not reflective — it uses
the `ChatConfig(provider, apiKey, model, baseUrl)` constructor (`:319`) plus
explicit field copies, so every new ladder field must be added to it or
`ChatRepl`'s `incomingConfig.copy()` at `:458` will silently drop the ladder:

```java
/** Ordered failover ladder for this session; empty = failover disabled. */
@JsonProperty private List<ModelRung> modelLadder = new ArrayList<>();
/** Master switch; false leaves only the wait-for-reset watchdog. */
@JsonProperty private boolean modelFailoverEnabled = true;
/** RATE_LIMITED is usually a per-minute throttle the in-band loop already retries. */
@JsonProperty private boolean failoverOnRateLimit = false;
/** Cap rungs tried per turn; a turn can never exceed the ladder length. */
@JsonProperty private int maxFailoverRungsPerTurn = 3;
/** After the ladder is exhausted, arm UsageLimitAutoContinue (current behaviour). */
@JsonProperty private boolean waitForResetWhenLadderExhausted = true;
/** How a healthy ladder is entered; see §4.4. */
@JsonProperty private String ladderSelection = "ordered"; // ordered | least-recently-failed

public record ModelRung(
        String provider,        // null/blank = the active provider
        String model,           // required
        String credentialName,  // null = the active credential; else another account of that provider
        String label) { }       // optional display name for notices
```

Because this lives on `ChatConfig` and `ChatRepl` calls `bindSession(sessionId)`
in its constructor (`:461`), the ladder is **what the user configured for that
session** by construction:

- `<project>/.kompile/chat-config.json` — project default ladder
- `~/.kompile/chat-config.json` — global default ladder
- `~/.kompile/conversations/<sessionId>.chat-config.json` — session override
  (written by `saveLoadedOrGlobal`; wins for that session)

`credentialName` is the load-balancing dimension that already exists:
`ChatConfig.credentialProvider():148` + `setCredentialName:157` make two
accounts of one vendor two independent quota pools on the same wire route.

### 4.2 Ladder ordering: cheapest disruption first

`AgenticChatLoop.changeDirectSettings:1347` keeps the provider's native
session/process when neither provider nor route changes, and otherwise rebuilds
the wire history. Cross-provider switching also discards prompt cache. The
ladder must therefore be **normalized** into disruption tiers before use:

| Tier | Rung shape | Cost of switching |
|---|---|---|
| 0 | same provider, same route, different **model** | keeps provider session + process (`changeDirectSettings`) |
| 1 | same provider, different **credential** | same route, keeps session; separate quota pool |
| 2 | different **provider** (family-adjacent via `ModelRouting`) | new route, history re-projected, cache cold |

The user's configured order is preserved **within** a tier; tiers only order
rungs the user listed. This is the property that makes a quota switch cheap in
the common case (Anthropic Max + Haiku/Sonnet/Opus, or two Claude accounts)
instead of immediately paying a provider migration.

### 4.3 Decision table (what may trigger a switch)

Driven by typed `FailureKind` (`DirectLlmClient:125-137`), never by message text.

| Kind | Switch? | Why |
|---|---|---|
| `QUOTA_EXHAUSTED` | **yes** — primary trigger | the ask; another rung has budget |
| `AUTHENTICATION`, `CREDENTIAL_UNAVAILABLE` | yes, but only to a rung with a **different provider or credential** | a same-credential rung fails identically |
| `PERMISSION_DENIED` | yes, same rule as above | account/org/region restriction, not transient |
| `RATE_LIMITED` | only when `failoverOnRateLimit` | per-minute throttles already bridged in-band (`streamChat:584-672`) and explicitly excluded by `UsageLimitAutoContinue:249-253` |
| `CONTEXT_OVERFLOW` | **no** | owned by compaction (`canRetryAfterContextOverflow`, `:6378`); a bigger-window rung is a separate change |
| `REFUSAL` | **never** | switching models to evade a safety refusal is circumvention, not resilience |
| `TRUNCATED`, `TEMPORARY`, `PROVIDER_ERROR`, `NONE` | no | in-band retry + connectivity policy own these |

Two hard preconditions, both already computable:

1. `DirectLlmClient.StreamResult.isReplaySafe()` — the attempt produced no text,
   no tool calls, no provider side effects. A quota rejection is replay-safe
   (it is rejected at admission), so this normally holds; when tools already
   ran, the turn must not be replayed on another model.
2. Not `cancelled`. Cancellation always wins (`streamChat:633-636`).

Headless/one-shot runs: switching is allowed (it is instant). Only *waiting* is
gated on `interactive`, as today (`UsageLimitAutoContinue:124`).

### 4.4 Selection policy

`ordered` (default): always the first healthy rung by tier. Rationale:
deterministic, prompt-cache friendly, and matches `ResilientJudgeBackend`'s
primary-then-backups shape.

`least-recently-failed`: among healthy rungs at the same tier, prefer the one
whose last failure is oldest. This is the only "load balancing" that is honest
here — turns are single-owner (`turnDispatchLock`), so there is no concurrent
stream to spread, and a live spread across models would defeat prompt cache and
make compaction budgets non-reproducible. Anything richer (latency/quality
weighting) already exists as `ModelRouter.onTurnComplete` and should stay in the
harness, not the chat path.

### 4.5 Cooldowns (shared with the existing reset-hint parser)

```
on QUOTA_EXHAUSTED for rung R:
    hint = UsageLimitAutoContinue.parseResetHint(failureDetail)   // :313
    cooldown(R, hint != null ? hint : quotaCooldownDefault /* 5h, DEFAULT_WINDOW :62 */)
on RATE_LIMITED:   cooldown(R, rateLimitCooldown /* 300s, cf. HarnessConfig:53 */)
on AUTH/PERM/DENIED: cooldown(R, longCooldownDefault /* 1h */)
```

Reusing `parseResetHint` (currently package-private, `:309/:313`) is deliberate:
one parser for reset times, already covered by `UsageLimitAutoContinueTest`.
`ResilientJudgeBackend.markCooldown:184` is the same idea with string matching —
the ladder uses the typed kind instead.

### 4.6 State: keep user intent and failover state separate

`~/.kompile/conversations/<sessionId>.model-failover.json` (new, small):

```json
{
  "activeRung": { "provider": "anthropic", "model": "claude-sonnet-4-6", "credentialName": "session-a" },
  "cooldowns": { "anthropic|claude-opus-4-1|session-a": 1770000000000 },
  "history": [ { "from": "...", "to": "...", "reason": "QUOTA_EXHAUSTED", "at": 1769999000000 } ]
}
```

- `${session}.chat-config.json` keeps the user's **primary** untouched — a
  failover never rewrites it.
- An explicit `/model` (or any `/auth` change) clears `activeRung` and the
  overrides — manual intent wins, mirroring `ModelRouter.setManualOverride:135`
  and its `modelOverrideByAgent.clear()`.
- Restart restores a still-cooldown-free `activeRung` so a session does not
  bang on a dead rung after a resume, and shows what happened via `history`.

### 4.7 Seams (small, surgical)

**(a) Propagate the typed failure — `DirectLlmClient` → `AgenticChatLoop`.**
Add to `AgenticChatLoop.StreamResult` (`:5994-6016`):
`DirectLlmClient.FailureKind failureKind`, `int failureStatusCode`,
`String failureResetHint`. Fill from `directResult` at `:5540-5551` (same block
that already copies `providerFailureMessage`).

**(b) Make the exception carry the evidence.**
`ProviderChatException` (`:6024`) gains `kind()`, `statusCode()`,
`replaySafe()`, `resetHint()`; `message` stays identical so
`UsageLimitAutoContinue`'s existing string path (and every current test) keeps
working unchanged. Thrown at `:2874-2883` with the new fields.

**(c) One decision point — `ChatMessageHandler`.**
Both failure catches (`:1593-1603`, `:1935-1946`) currently do
`usageLimitAutoContinue.onTurnFailure(failure, message, interactive, quotaTurn.get())`.
Precede that with the ladder:

```java
catch (Exception e) {
    if (cancelSignal.get()) { emitInterruptedMessage(task); }
    else {
        repl.stopGeneratingSpinner();
        emitLine(renderer.red("Error in chat: " + e.getMessage()));
        FailoverOutcome outcome = modelFailover.onTurnFailure(
                quotaTurn.get(),                                  // provider snapshot
                e,                                                // typed ProviderChatException
                message,                                         // the replayable user turn
                !repl.isForceAgentic());                          // interactive
        if (outcome.switched()) { reDispatch(outcome.message()); }
        else usageLimitAutoContinue.onTurnFailure(failure, message, interactive, quotaTurn.get());
        task.setError(e);
    }
}
```

`reDispatch` reuses the existing automatic-replay machinery rather than adding
a new dispatch path: `resumeAfterUsageLimitWindow:1958` already re-enters the
turn without counting as user input under `turnDispatchLock`, and
`AgenticChatLoop` already rebuilds direct history on a route change
(`rebuildDirectHistoryForProviderSwitch`, used at `:2875-2878`).

**(d) The switch itself — the primitive that already exists.**
A rung switch is exactly "build a candidate config and commit it":

```java
ChatConfig candidate = ChatRepl.buildModelProviderCandidateFrom(  // :4778
        chatConfig, rung.provider(), rung.model(), null);
if (rung.credentialName() != null) candidate.setCredentialName(rung.credentialName());
if (!candidate.isValid()) return FailoverOutcome.skip(...);
repl.updateChatConfig(candidate);        // :4008 — hot switch, keeps the conversation
```

Note the existing preconditions: `updateChatConfig` refuses while
`modelSelectionPending` is set and requires
`canHotSwitchLocalProvider:4046` (standard mode, not a Kompile server/local
serving route) — the ladder must report "cannot hot-switch" instead of silently
not switching.

**(e) A new collaborator.** `chat/config/SessionModelLadder`:

```java
List<ModelRung> ladderFor(ChatConfig);                       // normalized, tiered, usable-only
Optional<ModelRung> next(ChatConfig active, FailureKind kind,
                         Set<String> triedThisTurn);         // skips cooldown + tried + unusable
void markFailed(ModelRung, FailureKind, String resetHint);
void noteUserSelection();                                    // clears overrides
List<SwapEvent> history();
```

Usability filtering uses `ChatConfig.PROVIDERS.containsKey(provider)` — the
union chat itself uses, which composes `custom`, `kompile`, `kompile-local`
plus every registered provider (`ChatConfig.loadProviderDescriptions` does
`descriptions.putAll(ChatProviderRegistry.descriptions())`), and
`ChatConfig.unusableCredentialReason(provider, name):491` /
`resolveRequestAuth():377` for credentials.

> Corrected during implementation: this section originally specified
> `ChatProviderRegistry.find(provider) != null`. That was wrong — the registry
> does not describe the first-party `custom` route (a `ChatConfig` branch since
> `e6104ad9d6`), so `/model ladder add custom/<model>` was rejected with
> "Unknown provider: custom". Only the union cannot disagree with the rest of
> chat. See INC-5603e70e72ab.

### 4.8 Precedence (must be explicit or the layers fight)

1. Explicit `AgentConfig` override (`getModelOverride:85`,
   `getProviderOverride:87`) wins, but is **checked against the ladder**: if a
   rung would violate `AgentConfig.isModelAllowed:97`, the rung is skipped.
2. Session ladder (`ChatConfig.modelLadder`) — the feature.
3. `HarnessConfig.swapCandidateModels` — read **only** when the session ladder
   is empty, for backward compatibility; treated as tier-0 model-only rungs.
4. Wait-for-reset (`UsageLimitAutoContinue`) — only when the ladder is empty,
   exhausted, or `waitForResetWhenLadderExhausted` is false.
5. `ModelRouter.onRateLimitError` chat-path hook — removed/documented dead
   (§2) so there is exactly one chat-path failover mechanism.

### 4.9 User surfaces

Extend the existing local-only `/model` command
(`ChatCommandRouter.handleModelCommand:2647` → `repl.applyModelSelection:4594`):

```
/model ladder                          show tier-annotated ladder + cooldowns + last switches
/model ladder add <provider>/<model> [--credential NAME] [--label TEXT]
/model ladder remove <n>
/model ladder clear
/model ladder order <n> <n> ...        reorder within a tier
/model failover on|off
/model status                          active rung, primary, why it is not primary
```

Notices reuse `ChatCompleter.showNotice` (as `commitConfirmedModelProviderSelection:4761`
already does), one line, always reversible:

```
  ⇄ anthropic/claude-opus-4-1 exhausted (resets 18:40 JST) → switched to
    anthropic/claude-sonnet-4-6 [same account]. /model ladder to edit · /model to pick.
```

Deliberate: no prompt, never blocks the turn. The switch happens and then tells
the user.

## 5. Failure and safety rules

1. **Never switch on `REFUSAL`.** That is circumvention.
2. **Never replay a turn that is not replay-safe.** Use
   `StreamResult.isReplaySafe()`; the same predicate protects the login-refresh
   path today (`:612`).
3. **Never switch mid-stream.** Only admission-level failures
   (`responseStarted == false`) qualify; a partial answer is not replayed.
4. **Bounded.** At most `maxFailoverRungsPerTurn` and never more than
   `ladder.size()`, tracked per turn in a `triedThisTurn` set; a rung in
   cooldown is skipped, never retried in the same turn.
5. **Cancellation wins** at every step.
6. **Fail closed on config.** An unusable rung (missing credential, unknown
   provider, model disallowed for the active agent) is skipped, never
   attempted; if every rung is unusable the user gets one plain message, not a
   cascade of auth errors.
7. **User intent is never overwritten.** Failover state lives in its own file;
   any explicit selection clears it.
8. **Non-interactive runs switch but never sleep**
   (`UsageLimitAutoContinue:124` semantics preserved).
9. **No duplicate side effects across a route change**: the switch goes through
   `updateChatConfig`/`changeDirectSettings`, which is the existing,
   tested conversation-carry path — the ladder must not mutate
   `DirectLlmClient`'s `ChatConfig` behind its back (`getChatConfig:2605`).

## 6. Test plan

New unit/integration tests, placed beside their subjects:

| Test | Asserts |
|---|---|
| `SessionModelLadderTest` | tier normalization (model → credential → provider); user order preserved within a tier; cooldown skip/expiry; reset-hint-derived cooldown reuses `parseResetHint`; exhausted ladder returns empty; unregistered/useless rungs filtered; `REFUSAL`/`CONTEXT_OVERFLOW` never switch; `RATE_LIMITED` switches only when `failoverOnRateLimit` |
| `ChatConfigModelLadderTest` | JSON round-trip of `modelLadder`; `copy()` carries it; session-file precedence over project/global; old files without the field load unchanged |
| `ProviderChatFailureKindTest` (alongside the existing `DirectLlmClientFailureClassificationTest`) | `failureKind`/`statusCode`/`replaySafe` survive `DirectLlmClient.StreamResult` → `AgenticChatLoop.StreamResult` → `ProviderChatException`; `RESPONSE started` ⇒ `replaySafe == false` |
| `ChatMessageHandlerFailoverTest` | fake client: QUOTA on rung 0, success on rung 1 ⇒ exactly one re-dispatch, one notice, session primary file unchanged; ladder exhausted ⇒ `UsageLimitAutoContinue` still arms (existing behaviour) |
| `ChatMessageHandlerFailoverSafetyTest` | cancel during failover does not re-dispatch; unsafe (tools ran) failure does not switch; `maxFailoverRungsPerTurn` respected; no infinite loop when every rung fails |
| `UsageLimitAutoContinueTest` (existing) | must stay green untouched — proves the typed path did not change the prose path |

Validation (repo root; `mvn` at `/home/agibsonccc/dev-apps/mvn/bin/mvn`):

```
mvn -pl :kompile-cli-main test \
  -Dtest='SessionModelLadderTest,ChatConfigModelLadderTest,ProviderChatFailureKindTest,ChatMessageHandlerFailoverTest,ChatMessageHandlerFailoverSafetyTest,UsageLimitAutoContinueTest' \
  -Dsurefire.failIfNoSpecifiedTests=false
```

Caveat for whoever implements this: `kompile-cli-main` currently has known
pre-existing suite failures in the chat-reliability / KClaw / web-approval areas
and has had untracked parallel-session files break test-compile. Run
`git status --short` before validating, and charge failures only where a stack
intersects this diff — do not fix other owners' files in passing.

## 7. Rollout phases

1. **P1 — evidence (no behaviour change).** §4.7 (a)+(b): typed failure kind
   reaches `ChatMessageHandler`. Land with `ProviderChatFailureKindTest`.
   Independently valuable: the existing watchdog stops guessing from prose.
2. **P2 — config + engine.** `ModelRung`/`modelLadder` on `ChatConfig` +
   `SessionModelLadder` with cooldowns and tier normalization.
   `SessionModelLadderTest`, `ChatConfigModelLadderTest`. Still no wiring.
3. **P3 — wiring.** §4.7 (c)+(d)+(e): switch-then-replay in
   `ChatMessageHandler`, fall back to `UsageLimitAutoContinue` on exhaustion.
   `ChatMessageHandlerFailoverTest`, `...SafetyTest`.
4. **P4 — surfaces.** `/model ladder`, `/model status`, notices, `/model`
   clearing overrides; retire the dead `ModelRouter.onRateLimitError` hook.
5. **P5 — docs.** `docs/cli/chat.md` section; keep this file as the reference.

Each phase is independently shippable; P1 and P2 are pure additions.

## 8. Non-goals

- Concurrent request spreading across models (no parallel streams to balance;
  defeats prompt cache and makes compaction budgets non-reproducible).
- Latency- or quality-weighted model choice — `ModelRouter.onTurnComplete`
  already does that inside the performance harness; not moved into the chat path.
- Evading safety refusals by switching models (explicitly refused, §4.3).
- Bigger-context failover for `CONTEXT_OVERFLOW` — compaction owns it.
- Server/`kompile-local`/passthrough routes: `canHotSwitchLocalProvider:4046`
  excludes them; the ladder reports "cannot hot-switch" rather than pretending.
- Subagent/judge lanes: `ResilientJudgeBackend` already solves it there.

## 9. Open questions

1. Should a rung's cooldown survive process restart (it is persisted) or reset
   on resume? Persisting is safer for a five-hour window; resetting is friendlier
   after a config change.
2. Should `/model ladder` accept a whole `ChatProfile` (`ChatProfiles`) as one
   rung so users configure ladders once per vendor? Natural follow-up, not
   required for P1-P3.
3. When the ladder switches provider, should the turn's tool defs/system prompt
   be re-derived? `changeDirectSettings` already re-projects history and
   compaction for the new route; tool defs are recomputed per turn
   (`streamDirectTurn:5465`), so this should be a no-op — worth an explicit test
   in P3.

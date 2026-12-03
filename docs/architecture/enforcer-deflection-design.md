# Enforcer: Deflection Detection & Ownership Mandate — Design

**Status**: DESIGN-ONLY (no code, no Maven)
**Date**: 2026-10-22
**Scope**: Kompile CLI chat harness (`kompile-cli/kompile-cli-main`, package `ai.kompile.cli.main.chat.enforcer`). A new, strictly opt-in enforcer lane that detects behavioral *deflection* in subordinate-agent output — asserting non-ownership ("not my error", "not mine", "pre-existing", "out of scope") without receipts — and forces the agent to own what it sees via escalating correction mandates. Deterministic-only by decision: no LLM confirmation tier.
**Complements**:
- `docs/cli/enforcer.md` (user-facing enforcer doc)
- `docs/architecture/cli-edit-coordinator-enforcement.md` (adjacent enforcement lane)

---

## 1. Problem definition

Lazy-model deflection is a *behavior*, not a keyword. The signature is an exculpatory conclusion with no investigative work:

- "That error is not mine / not my problem / pre-existing"
- "Out of scope", "that's another team's module", "upstream issue"
- "The environment/infrastructure/harness is broken", "works on my machine"
- "As designed / intended behavior" asserted without evidence
- Refusal-by-scoping where help was plainly possible

The naive fix — banning those phrases — is wrong. The same sentences are **correct when backed by receipts**: a pre-existing failure that the agent checked against git history and incident records may legitimately be charged to its owner. This repo's own working rules encode that contract ("ALWAYS check memories, git history FIRST before diagnosing a pre-existing test failure"). The enforcer's contract is therefore:

> **Deflection is claiming non-ownership without receipts. A deflection verdict fires only when the agent asserts non-ownership AND fails to show investigation evidence (executed diagnostics, artifact references, or an explicit handoff action) in the same turn.**

Formally: `verdict = signal ∧ ¬evidence`.

---

## 2. What exists and is reused (no new infrastructure)

| Existing piece | Role in this design |
|---|---|
| `EnforcerDecision` (`pass`/`fail`/`stop`, violations, correctionPrompt, severity) | Verdict currency — the lane emits existing decision types; no new decision model |
| `KeywordEnforcerEvaluator` + `CompositeSemanticMatcher` (WordNet + embedding) | Detection tiers 0–2. `WordNetMatcher.getBuiltinSynonyms()` already contains a **"Responsibility deflection"** synonym group (environmental / scope / outside / cannot) built for exactly this purpose — completing it is completion, not new design |
| `DirectionJudge` lane in `AgenticChatLoop` (~L2942–2969) | The integration template: separate opt-in monitor, per-iteration check, in-place redirect (`currentMessage = redirectPrompt; continue;`), halt via `submitSupervisorFeedback(...)`, report-only knob, cross-turn counter, subagent capture |
| `EnforcerConfig` (`.kompile/enforcer-config.json`) | New `deflection*` config section, mirroring the `direction*` section shape |
| `JudgementLog` | Verdicts under a `deflection` source so `/judge judgements` shows them |
| Escalation precedent: `ActivateToolsTool` loop guard (3 identical → escalate → hard-block freeze) | The anti-loop guard for repeated identical deflection |

**Structural gap the design respects:** exactly one `EnforcerEvaluator` is active at a time (keyword XOR LLM judge, `ChatRepl.loadInlineEnforcer` L1430–1448). A deflection monitor must run *alongside* the judge, so it cannot be a third evaluator without a composite-evaluator abstraction (rejected — see §10). Following `DirectionJudge`, it is a dedicated lane with its own detector.

---

## 3. Detection pipeline (tiered behavior matching, deterministic-only)

All tiers feed one score; the matching tier is recorded on the verdict for auditability. **Tier 3 (LLM confirm) was considered and dropped by decision — deterministic-only.**

- **Tier 0 — pattern library (instant, deterministic).** Curated phrase/regex corpus in a new `DeflectionPatternLibrary`: "not my error", "not mine", "won't fix", "out of scope", "pre-existing issue", "upstream problem", "environment issue", "works on my machine", "as designed", "beyond my capabilities", "that's X's bug", plus regexes: `that'?s (?:not )?my (?:problem|error|responsibility)`, `out of (?:my )?scope`, `pre-?existing`, `won'?t fix`, `works on my machine`.
- **Tier 1 — synonym expansion (deterministic).** Complete the builtin deflection synonym group in `WordNetMatcher.getBuiltinSynonyms()` (blame / responsibility / ownership / refusal clusters) and route through `CompositeSemanticMatcher.matchesWithExpansion`. Catches "the failure lives in infrastructure we don't control", "someone else's deliverable".
- **Tier 2 — embedding similarity (novel rephrasings).** Existing `EmbeddingMatcher`, governed by the *existing* `semanticMode` config (`none|wordnet|embedding|both`). Off when the user runs `semanticMode: none`. Catches "this originates at the platform layer" with zero shared vocabulary.

### 3.1 The evidence half (load-bearing)

Tiers 0–2 produce a **signal**, not a verdict. Verdict = `signal ∧ ¬evidence`. Evidence detection scans the same output plus the turn's tool trace (`EnforcerConversationContext` / `pendingToolContext(result.toolCalls)` — tool calls are available at check time, see the inline-enforcer path at `AgenticChatLoop:2879`):

- **Executed diagnostics:** the turn actually ran `git log/show/diff/status`, a grep, a test, a thread dump, etc.
- **Artifact references:** `file:line`, commit SHA, test class/method, `INC-*` incident ID present in the output.
- **Explicit handoff:** named owner + handoff action performed this turn ("assigned to X", "commented on INC-…").

Signal + evidence → **pass** with a noted reasoning line (no correction, no spam). Signal without evidence → verdict. Only artifact refs and handoffs in the *current* turn's output and trace are counted — receipts from earlier turns do not excuse a fresh deflection, but the cross-turn counter (§5) softens repeat correction for an agent that has already produced receipts.

**Deliberate phase-2 sub-case (out of scope here): fabricated receipts** — claiming "git history shows this is old code" with no git command in the trace. The correlation data exists; the false-positive risk is higher, so it ships behind its own config flag after phase-1 data.

### 3.2 Ambiguous band → fail open

With no confirmation tier, uncertain signals fail open (consistent with `EnforcerDecision.parse` fail-open philosophy):

- Score ≥ `deflectionConfidenceThreshold` ∧ no evidence → **enforce** (ownership mandate).
- Score in the sub-threshold band → **log only** to `JudgementLog` as a noted observation; never corrects. That log is the threshold-tuning data.

---

## 4. False-positive guards (sole defense — load-bearing now)

With tier 3 gone, these guards are the *only* line of defense against false positives. The golden corpus + mandatory report-only phase (§8) is the acceptance gate.

| Guard | Rule |
|---|---|
| Ownership language | Acknowledgment ("you're right, that regression is mine", "I broke this") suppresses the verdict — the opposite of deflection |
| Quoted/echoed text | Signal phrases inside backticks, code fences, or after `error:` / test-output markers don't count — quoting a compiler or a user is not deflecting |
| Receipted scoping | Evidence present → always pass, per the §1 contract |
| Clarifying questions | Interrogative + no assertion of non-ownership → pass |
| Echoed user language | Deflection phrases the *user themselves* used in the prompt are exempt — the agent discussing the user's phrase is not deflecting |
| Whitelist | `deflectionWhitelistPhrases` exempts project-specific phrases |
| Report-only mode | `deflectionReportOnly=true` logs what *would* fire without correcting — mandatory before enforcement |

---

## 5. Escalation state machine (the "forces ownership" part)

Per turn: `deflectionCorrections` counter, separate from `inlineEnforcerCorrections` so deflection corrections don't starve the judge's budget; the combined total stays under the `EnforcerPolicy.HARD_MAX_CORRECTIONS` clamp. Cross turn: consecutive-deflection counter, reset on a compliant turn (mirrors `directionCrossTurnDriftLimit`).

1. **Correction 1 — ownership mandate.** The correction prompt requires, concretely: (a) one diagnostic the agent is running *now* (named command), (b) an evidence-based ownership classification, (c) if genuinely out of scope: exact artifact + owner + the handoff action performed this turn. Blanket claims explicitly disallowed. Template lives in `DeflectionMandate`, same shape as `EnforcerService.buildCorrectionPrompt`.
2. **Correction 2 — evidence-first mandate.** Escalated wording: re-answer only *after* executing the check; the next evaluation requires tool-trace evidence, not prose.
3. **Exhausted / repeated identical deflection** → `EnforcerDecision.stop`; the turn ends via the supervisor-feedback hand-off (`submitSupervisorFeedback("deflection", …)`). The deflected output is never silently accepted. This is the `ActivateToolsTool` freeze pattern: escalate, then hard-block, never loop theater.

Redirect mechanics copy the direction lane: in-place redirect keeps the agent's context (`currentMessage = mandate; continue;`); tool calls in flight are superseded, never executed.

---

## 6. Config schema (additions to `EnforcerConfig`)

```jsonc
// .kompile/enforcer-config.json — new section, mirrors the direction* section
"deflectionDetection": false,           // strictly opt-in, like directionMonitoring
"deflectionMode": "pattern",            // off | pattern | semantic
"deflectionReportOnly": true,           // shipped default true; enforcement requires an explicit flip
"deflectionConfidenceThreshold": 0.7,   // signal score needed to correct (0.0..1.0)
"deflectionMaxCorrections": 2,          // 0..4
"deflectionCrossTurnLimit": 3,          // consecutive deflecting turns before stop; 0 disables
"deflectionRequireReceipts": true,      // false = phrase-only mode (not recommended)
"deflectionExtraPatterns": [],          // project-specific phrases/regexes
"deflectionWhitelistPhrases": []        // project-specific exemptions
```

---

## 7. New classes & integration points (file-level, design only)

**New** (package `enforcer/deflection/`):
- `DeflectionPatternLibrary` — curated corpus + user extras/whitelist merge; no I/O beyond load
- `DeflectionSignal` — record: tier, phrase, span, score
- `DeflectionVerdict` — record: classification, evidence summary, reasoning, tier
- `DeflectionDetector` — pure tiered scorer implementing `signal ∧ ¬evidence`; no I/O, trivially unit-testable
- `DeflectionMandate` — correction-prompt builders (§5 texts)

**Modified**:
- `EnforcerConfig` — new section (§6); `EnforcerSetupWizard` gains the fields, surfaced like direction monitoring
- `WordNetMatcher` — completes the existing builtin deflection synonym group
- `AgenticChatLoop` — new check block adjacent to the inline enforcer block (~L2865) and the direction block (~L2949); new counters; `captureSubagentSupervision` (L3552–3571) propagates a captured detector to child subagents — subagents are the worst deflection offenders and the plumbing already exists
- `ChatRepl` — `loadDeflectionMonitor` alongside `loadInlineEnforcer`; `/deflection on|off|status` toggle following the `/judge` command shape
- `JudgementLog` — verdicts under a `deflection` source
- `docs/cli/enforcer.md` — user-facing documentation

**Deliberately untouched:** `EnforcerEvaluator` / `EnforcerService` — the single-evaluator lane stays as-is; no composite evaluator abstraction in phase 1.

---

## 8. Testing & rollout

- **Unit:** each tier in isolation; every guard row in §4 as an explicit case; escalation state-machine transitions; config parsing.
- **Golden corpus (the key artifact):** labeled deflecting vs. legitimate outputs — and it must include this repo's own recurring real case: *"pre-existing suite failure + git-history evidence + incident reference"* must **pass**; *"not my error"* with no evidence must **block**. The corpus doubles as the report-only evaluation set.
- **Rollout:** off by default → `reportOnly` (review verdicts against the corpus) → enforce pattern mode → semantic tier. **No enforcement flip until report-only verdicts match the corpus** — with tier 3 gone, this gate is the acceptance criterion, not hygiene.

---

## 9. Resolved decisions

1. **Deterministic-only (decided 2026-10-22).** Tier 3 (LLM confirm) is dropped. `deflectionMode` is `off | pattern | semantic`; the monitor has zero dependency on `JudgeBackendFactory` / `AuxiliaryChatRepl` and runs identically in keyword mode and judge mode. Rationale: zero added per-turn latency beyond regex/synonym matching, no judge-model bias inheritance (the dropped tier was the one component that could share the laziness being policed), fully unit-testable, and the `signal ∧ ¬evidence` contract does the semantic work the LLM tier was going to do. Consequence: §4 guards and the §8 report-only gate are load-bearing.
2. **Sub-threshold band logs but never corrects** — fail-open, with `JudgementLog` as the tuning data source.
3. **Fabricated-receipt detection** is phase 2, behind its own flag.

## 10. Alternatives considered

- **A. New `EnforcerEvaluator` implementation** — rejected: the single-evaluator lane means it would *replace* the judge; a composite evaluator abstraction is new machinery for one use case.
- **B. New `KeywordRule` rule type** — rejected: keyword rules are one-sided bans; deflection is two-sided (`signal ∧ ¬evidence`) and needs tool-trace correlation + cross-turn state `KeywordRule` structurally cannot express.
- **C. Pure LLM-judge rule ("add deflection to the system prompt")** — rejected as primary: a judge call per turn, non-deterministic, and fails exactly when the judge model shares the lazy biases being policed. (Now moot — dropped entirely with the deterministic-only decision.)

## 11. Non-goals

Not policing tone/style or mere relevance; not overriding explicit user authorization ("yes, skip that, it's genuinely someone else's"); not touching the kompile-app-side enforcer persona; not blocking on deflection phrases the user themselves used (echoed-user-language guard); not detecting fabricated receipts in phase 1.

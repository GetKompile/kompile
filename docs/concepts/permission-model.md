# Permission Model: Guardrails Instead of Prompt Fatigue

Kompile does **not** ask you to click "Allow" on every shell command or file edit, and it does **not** run a per-command task classifier trying to guess whether each tool call is safe.

Like **Pi**, Kompile starts from a **permissive local default** so autonomous coding loops, background builds, and multi-agent workflows can run smoothly without constant interruption. Instead of approval popups that train users into clicking "Yes" blindly, Kompile invests in **deterministic operational guardrails** that catch the failure modes that actually break real sessions: infinite loops, Enforcer rule violations, runaway subagent spend, resource exhaustion, and privilege escalation.

> [!IMPORTANT]
> **Guardrails are not an OS sandbox.** Kompile's permission model and guardrails protect your workflow against agent mistakes, loops, and drift. If you need hard adversarial containment (untrusted code, untrusted networks, or multi-tenant isolation), pair Kompile with an OS user, container/VM, or firewall/VPN — see **[Security & Isolation](./security-and-permissions.md)**.

---

## Why no per-command prompts or task classifiers?

| Approach | What happens in practice | Kompile's approach |
|---|---|---|
| **Ask on every command / edit** | Causes prompt fatigue (users rubber-stamp approvals), breaks 24/7 and background runs, and stalls multi-step refactors | Normal tools default to **`ALLOW`**; you stay in flow while deterministic guardrails enforce real invariants |
| **Per-command LLM task classifier** | Adds latency and cost to every tool call, produces inconsistent false positives/negatives, and still misses multi-step loops or drift | **Zero-LLM, sub-millisecond deterministic checks** handle hard rules and loop detection; optional LLM supervision ([The Judge](./judge.md)) stays decoupled and fails open |
| **Zero guardrails at all** | Agents spin in infinite tool loops, bypass structured tools with ad-hoc shell scripts, spawn unbounded subagents, or OOM the machine | Built-in loop detection, [The Enforcer](./enforcer.md), [Resource Policies](../resource-policies.md), and [Subagent](./subagents.md) budgets contain runaway behavior automatically |

---

## The guardrails that replace approval prompts

Instead of interrupting you before every action, Kompile layers five operational guardrails across the session lifecycle:

```mermaid
flowchart LR
    CALL["Agent Tool Call"] --> ENF["1. Deterministic Enforcer\nRead-before-edit, tool mandate,\nbuild/script/lane/draft rules"]
    ENF --> RES["2. Resource & Budget Gates\nMemory/build lanes,\nsubagent caps & no self-escalation"]
    RES --> EXEC["Tool Executes\n(ALLOW by default)"]
    EXEC --> LOOP["3. Live Loop & Escape Guard\nDetects repeated calls & A/B cycles\nWARN (3) → TERMINATE (5)"]
    LOOP --> AUDIT["4. Optional Supervision & Audit\nFail-open Judge, diff archive,\nLSP verification & progress logs"]
```

### 1. Infinite-loop & deadlock protection (`LoopDetector` & `EscapeDetector`)

Agents rarely need a hard step cap when they are making genuine progress — they need a circuit breaker when they get stuck spinning.

- **No arbitrary turn or time ceiling**: Progressing work runs to completion without artificial step limits.
- **Cycle detection up to 8 steps (`LoopDetector`)**: Tracks canonical fingerprints of each tool call (tool name, normalized arguments, error status, and result hash) in a bounded buffer. Detects both single-tool repeats and multi-step A/B cycles:
  - **Normal tool calls**: warns at **3** identical repeats and terminates the turn at **5** repeats.
  - **Status polling (`process status/output/stream/list`, `edit_coordinator watch`)**: gets a longer runway (**warn at 12**, **stop at 20**) while normalizing advancing `Duration:` timestamps so an unchanging poll cannot disguise itself as progress.
  - Any genuinely new input or output breaks the cycle immediately.
- **Cross-turn stuck detection (`EscapeDetector`)**: Catches repeated identical tool sequences across turns, repeated assistant outputs, circular reasoning/thinking loops, and empty or refusal responses — all in sub-millisecond heuristic checks with zero LLM calls.

### 2. Deterministic Enforcer rules ([The Enforcer](./enforcer.md))

Hard workflow invariants are enforced mechanically before execution — never left to prompt reminders alone:

- **Read-before-edit**: Blocks editing or overwriting a file that hasn't been read first.
- **Dedicated tool mandate**: Redirects raw shell substitutes (`cat`, `grep`, `find`, `sed -i`) to Kompile's bounded file and search tools so agents stay token-efficient and diff-tracked.
- **Build, script & lane enforcers**: Routes builds (`mvn`, `npm`, `cargo`, `gradle`, etc.) through provenance-tracked `build`, reusable scripts through `script_manager` / `script`, and bans ad-hoc shell `sleep` loops or private `flock` locks in favor of managed background processes.
- **Draft & temporary-file rules**: Steers multi-file staging toward isolated [Drafts](../coding/draft-workflow.md) instead of ad-hoc scratch copies.

Every Enforcer block returns a clear, actionable re-comply message so the agent self-corrects on the next tool call without interrupting you.

### 3. Resource & memory admission lanes ([Resource Policies](../resource-policies.md))

Parallel agents running heavy compiles or test suites at the same time can exhaust host RAM or crash a workstation.

- **Admission lanes (`low` / `high`)**: Project and user policies (`.kompile/resource-policy.json` and `~/.kompile/resource-policy.json` — see **[Projects](../getting-started/projects.md)**) serialize high-memory or heavy build commands automatically instead of letting concurrent agents collide.
- **Memory guards (`HighMemoryToolCallGuard`)**: Protects long-running sessions and background workers from unbounded output or memory blowups.

### 4. Subagent containment, budgets & no self-escalation ([Subagents](./subagents.md))

Delegated child agents (`task`, `multi_task`, `quorum_task`) operate under strict structural boundaries:

- **No silent credential inheritance**: Subagents never borrow the parent's Kompile-managed credentials implicitly; allowed worker models and bans are set via `/subagent-config`.
- **4-state budget machine**: Every child runs within explicit token/spend limits (`NORMAL` → `WARN` → `CHECKPOINT` → `HARD_STOP`).
- **No self-escalation (`SubagentDelegationGuard`)**: Subagents cannot modify permission files, weaken Enforcer rules, register hooks, alter peer exposure, run `gc`, or reset their own budgets.
- **Read-only role scoping**: Use `role_manager` to give research or review subagents read-only tool allowlists so they physically cannot edit files.

### 5. Optional supervision, fail-closed checks & rollback

- **Fail-closed [LSP Verification](../coding/lsp.md)**: `lsp action=check` verifies touched files through real language servers before work is considered done.
- **Fail-open [Judge](./judge.md)**: Optional compliance and goal-drift checks catch subtle behavioral drift without blocking work if a judge model is unavailable.
- **Full [Auditing & Provenance](./auditing.md)**: Diff archives, tool-call logs, build provenance, and test milestones let you inspect or roll back changes anytime.

---

## Default permission posture (`PermissionService`)

While normal work stays friction-free (`ALLOW`), Kompile still keeps an explicit three-tier permission layer (`ALLOW`, `ASK`, `DENY`) for control-plane actions and for users who *want* stricter interactive gates:

| Permission Keys | Default | Why |
|---|---|---|
| **Read & inspection** (`read`, `grep`, `glob`, `list`, `code_search`, `lsp`, `knowledge_*`, `graph_*`, `webfetch`, `websearch`, `progress`, `todoread`/`todowrite`) | **`ALLOW`** | Read-only inspection and session bookkeeping |
| **Standard editing, shell, crawls & delegation** (`edit`, `write`, `patch`, `draft`, `bash`, `build`, `task`, `crawl_*`, `ask_graph_assert`/`retract`) | **`ALLOW`** | Permissive local default — [The Enforcer](./enforcer.md), `LoopDetector`, resource lanes, and subagent budgets govern safety without prompt fatigue |
| **`hooks`** | **`ASK`** | Registers automatic shell commands that fire on every matching tool call |
| **`judge_control`** | **`ASK`** | Modifies live supervision and judge settings (an operator decision, not a routine coding action) |

### Resolution order (highest priority first)

1. **Session decisions** (explicit per-session grants/denials)
2. **Agent / Role allowlists** (`role_manager` / `enabledTools`)
3. **User & Web overrides** (`/permissions` in chat, or per-web-session `~/.kompile/conversations/<session>.web-permissions.json`, which fails closed on malformed or foreign files)
4. **Built-in defaults** (table above)

### Want stricter interactive prompts anyway?

You can opt in to `ASK` or `DENY` for any individual permission key at any time — for example, requiring confirmation on destructive shell commands (`bash.destructive`), writes outside the repository (`external_directory`), or file edits (`write`, `edit`) — via `/permissions` in terminal chat or the Web Harness permissions editor.

---

## Related pages

- **[Security & Isolation](./security-and-permissions.md)** — OS/container containment, network exposure for `:8080`/`:8081`/`:8082`/`:8083`, owner-only secret storage, and pinned-TLS peers
- **[Why Kompile Is Opinionated](./opinionated-harness.md)** — How deterministic enforcement, fail-open judging, and durable accounting fit together
- **[The Enforcer](./enforcer.md)** & **[The Judge](./judge.md)** — Configuring rules, workflow modes, and supervision
- **[Subagents](./subagents.md)** & **[Resource Policies](../resource-policies.md)** — Budget caps, role allowlists, and concurrency lanes
- **[Projects](../getting-started/projects.md)** — Where `~/.kompile/` global settings and `<project>/.kompile/` per-repo policies live

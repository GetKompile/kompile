# Weighted resource admission: named lanes and capacity budgets

Status: implemented in the tree, phases 1-5 (2026-11-25), not yet deployed. Deviations from the
text below:
- Lease and kill-notice RAM is recorded in MB.
- A record's lanes distinguish `null` (pre-lanes record: the exclusive `*`) from `[]` (a
  weights-only job holding no lane).
- A job declaring more than the whole budget runs alone instead of being refused forever.
- `reserveAfterSeconds` is a constant (600 s), not a policy field.
- A cancelled or expired last watch now gives up the host's place in line (it used to persist
  until the 120 s waiter TTL and passed its position to the host's next request).

Original status: proposed (2026-11-25). Scope: the `high` admission path of the CLI harness, the policy file
format, and how they interact with the background-process RAM watchdog.

## 1. Problem

Admission today has two classes. `low` is not admitted at all. `high` takes **one exclusive lane
for the whole OS user**, checks host capacity, and queues behind a single FIFO line.

- `ResourcePolicy.checkClass` accepts only `low` and `high` (`ResourcePolicy.java:206-208`).
  `Decision` carries nothing but the class and a reason (`ResourcePolicy.java:21-23`).
- `SystemActivityCoordinator.reserve` refuses whenever **any** activity is active
  (`SystemActivityCoordinator.java:149-153`, "another high-memory activity already owns the system
  lane"). It also refuses any session that has earlier waiters ahead of it
  (`SystemActivityCoordinator.java:155-161`). The state is user-wide, under
  `~/.kompile/coordination/system` (`SystemActivityCoordinator.java:130-140`).
- Before reserving, `HighMemoryToolCallGuard.executeAdmission` also refuses while any running
  background process classifies `high` (`HighMemoryToolCallGuard.java:252-255`, `393-401`).
- The capacity probe runs only after the lane is won (`HighMemoryToolCallGuard.java:267-275`). It
  is a yes/no sample of host RAM/GPU (`HighMemoryToolCallGuard.java:552-566`,
  `LocalSubprocessWatchdog.java:442-516`). It takes no account of what the admitted job will
  consume.
- The RAM watchdog kills "the largest background command tree" of any session
  (`BackgroundProcessManager.java:1436`, `SystemPressureConfig.java:16`).

**Observed cost (deeplearning4j, 2026-11-25).** The host had 32 cores, 125 GB of RAM, an RTX 4090
(24 GB) and an RTX 3070 Ti (8 GB). Seven agent sessions shared one checkout.

- A CUDA native rebuild held the lane for over 30 minutes.
- Four CPU test batches and a one-minute Java test compile from four other sessions queued behind
  it. None of them shared an artifact with the build. Each native backend has its own build
  directory and installed jar, and the build script already serializes same-backend builds with a
  per-build-directory `flock`.
- The only real coupling was host capacity.
- The project's stopgap was to reclassify those jobs `low`, plus a per-script process-table guard
  (deeplearning4j `tools/agent-workflow/workflow_guard.sh`, exit 75 on a live artifact conflict).
  That removed every capacity check for them. With swap already full, they now rely on the RAM
  watchdog alone, and the watchdog's victim is the 30-minute build, because it is the largest tree.

The binary model cannot express "these two jobs may run together if they fit". So users must
choose between needless serialization (`high`) and no protection (`low`).

## 2. Goals and non-goals

Goals:

- Jobs that do not conflict, and whose declared cost fits the host, run at the same time.
- Jobs that do conflict on a named resource (a build directory, a shared artifact) never overlap.
- A small job is not stuck behind a big job that cannot start yet, and a big job is not starved.
- Existing policy files keep their exact meaning.
- Every queue decision can be explained (who holds what, and why a waiter waits).

Non-goals: containment, which stays the job of cgroups or the OS; and remote hosts, whose commands
stay unclassified as today.

## 3. Design

### 3.1 Two new concepts on a rule: lanes and weights

A rule that matches may now carry two fields:

| Field | Type | Meaning |
|---|---|---|
| `lanes` | array of strings | Named mutexes the job holds while it runs. Two jobs that share any lane name never overlap. A name may interpolate a captured token, e.g. `"build:${argv[0]}"` (the first argument of the matched executable). |
| `weights` | object | Declared cost while running: `cores` (number), `ramGb` (number), `gpu` (object: `{"device": "<index or uuid or any>", "memGb": n}` or `{"device": "...", "exclusive": true}`). |

The class keeps its meaning:

- `low`: no admission. Lanes and weights are ignored, but recorded for observability.
- `high`: admission. If the rule has no `lanes` and no `weights`, it behaves exactly as today. It
  takes the implicit lane `*`, which conflicts with every other job, and the full budget. Every
  existing policy file is therefore unchanged in behavior.
- `weighted` (new): admission by lanes and weights only. It takes no implicit `*` lane.

The `lanes` value `"*"` (the implicit lane of a weightless `high` rule) conflicts with every
admitted job. A rule may still name it explicitly for jobs that must run alone, such as a release
assembly or an `nd4j-api` install that changes every backend's classpath.

### 3.2 Host budget

A new top-level policy field holds the budget:

```json
"budget": { "cores": 28, "ramGb": 96, "gpus": [ { "device": "0", "memGb": 22 }, { "device": "1", "memGb": 7 } ] }
```

- **Default when absent:** cores = online CPUs minus 4, ramGb = 80% of MemTotal, and each NVIDIA
  GPU at 90% of its memory. The defaults come from the same `LocalSubprocessWatchdog` hardware
  snapshot (`LocalSubprocessWatchdog.java:169`).
- **The budget lives in user scope** (`~/.kompile/resource-policy.json`), because it describes the
  machine. Project files may lower it but not raise it. The lane state is already user-wide.

**Admission rule.** A `weighted` job is admitted when all of these hold:

1. None of its lanes is held.
2. The sum of the admitted jobs' declared weights plus its own fits the budget, per dimension.
3. The **measured** probe still agrees: MemAvailable minus the not-yet-materialized part of the
   admitted jobs' declared RAM ≥ its `ramGb`. The second term is each job's declared RAM minus its
   current tree RSS, floored at 0.

Rule 3 keeps the probe meaningful while jobs ramp up. Rule 2 stops ten jobs from all passing the
probe in the same second.

### 3.3 Reservation records

`CoordinationActivity` gains `lanes: [..]` and `weights: {..}`. `SystemActivityCoordinator.reserve`
keeps its single OS file lock (`SystemActivityCoordinator.java:535-575`). Inside the lock, it
replaces "any active ⇒ refuse" with:

1. Compute held lanes and used weights from the active records.
2. Run the admission test for the candidate.
3. Apply queue fairness (3.4).
4. On success, write the record with its lanes and weights.

Records keep their TTL, owner-pid and attached-process liveness (`SystemActivityCoordinator.java:497-520`).

### 3.4 Queue semantics

Today one FIFO line gates everything (`SystemActivityCoordinator.java:155-161`, `196-217`). The
replacement rules:

- **Waiters record what they want.** A `Waiter` gains `lanes`, `weights` and `queuedAt`.
- **No head-of-line blocking between unrelated jobs.** A candidate is refused because of an earlier
  waiter only if that waiter **could start now** and would conflict with the candidate: it shares
  a lane, or both together would not fit. A big job waiting for RAM does not hold back a small job
  that fits beside the running work.
- **No starvation.**
  - A waiter queued longer than `reserveAfterSeconds` (default 600) becomes a *reservation*.
  - From then on, new candidates are admitted only if they fit **together with the reservation's
    weights**, and only if they don't take a lane the reservation needs.
  - The big job then gets capacity as running jobs finish, instead of being overtaken forever.
  - At most one reservation per lane, and one for the budget as a whole: the oldest waiter.
- **Waking.** When capacity frees, the coordinator wakes every waiter the new state admits, in
  `queuedAt` order. It no longer wakes "first only". Each woken waiter retries within
  `WAITER_TTL_SECONDS` (`SystemActivityCoordinator.java:75`), as today.

### 3.5 The watchdog: fewer kills, better victims

With declared weights, the RAM watchdog (`BackgroundProcessManager.java:~1430`) can:

1. **Reach for a kill less often.** Admission no longer over-commits RAM: the declared sum stays
   within 80% of MemTotal by default, below the 85% kill threshold.
2. **Choose the victim by overrun before size.** The first victim is the tree whose RSS most
   exceeds its declared `ramGb`, because that job broke its declaration. Next come undeclared
   (`low`) trees, then the most recently admitted tree, and only last the largest. A build that is
   30 minutes in and within its declaration is the last resort, not the first.
3. **Report the declaration in the kill notice**, e.g. "declared 8 GB, used 19 GB", so the policy
   author can fix the rule.

### 3.6 Observability

`edit_coordinator action=query_activities` and `/resources show`:

- **Holders:** activity id, session, project, lanes, declared weights, measured tree RSS, and age.
- **Budget line:** e.g. `cores 16/28, ram 53/96 GB, gpu0 0/22 GB, gpu1 0/7 GB`.
- **Waiters:** each with a single reason:
  - `lane build:cuda held by <session> since <t>`;
  - `ram: needs 45 GB, 31 GB free under budget`;
  - `blocked by reservation of <session> (queued 14 min)`.

`ToolResult` metadata for a blocked launch carries the same structured reason, so agents can tell
"wait for the lane" from "wait for RAM".

## 4. Example: deeplearning4j policy

```json
{
  "defaultClass": "low",
  "unknownShellClass": "low",
  "rules": [
    { "id": "native-build", "tool": "process", "class": "weighted",
      "lanes": ["build:${argv[0]}"], "weights": { "cores": 12, "ramGb": 45 },
      "all": [ { "path": "/shell/executable", "op": "eq", "value": "native_build.sh" } ] },
    { "id": "java-install", "tool": "process", "class": "weighted",
      "lanes": ["*"], "weights": { "cores": 4, "ramGb": 6 },
      "all": [ { "path": "/shell/executable", "op": "eq", "value": "java_install.sh" } ] },
    { "id": "pt-compile", "tool": "process", "class": "weighted",
      "lanes": ["pt-classes"], "weights": { "cores": 4, "ramGb": 6 },
      "all": [ { "path": "/shell/executable", "op": "eq", "value": "pt_test_compile.sh" } ] },
    { "id": "batch-gate", "tool": "process", "class": "weighted",
      "lanes": ["gate:${argv[0]}"], "weights": { "cores": 8, "ramGb": 24 },
      "all": [ { "path": "/shell/executable", "op": "eq", "value": "run_test_batch.sh" },
               { "path": "/shell/argv", "op": "contains", "value": "--gate" } ] },
    { "id": "batch-cpu", "tool": "process", "class": "weighted",
      "weights": { "cores": 4, "ramGb": 8 },
      "all": [ { "path": "/shell/executable", "op": "eq", "value": "run_test_batch.sh" },
               { "path": "/shell/argv", "op": "prefix", "value": ["cpu"] } ] },
    { "id": "batch-gpu", "tool": "process", "class": "weighted",
      "weights": { "cores": 4, "ramGb": 12, "gpu": { "device": "any", "memGb": 12 } },
      "all": [ { "path": "/shell/executable", "op": "eq", "value": "run_test_batch.sh" } ] }
  ]
}
```

Each rule needs a matching `bash` twin, as today, unless phase 3 lands (`tool: "*"`).

- **Lanes** encode only true artifact conflicts. Native builds of different chips run together.
- **`pt-classes`** stops two test compiles from overlapping. A test compile beside running test
  batches is still prevented by the project's own guard script: the shared `platform-tests/target`
  is a project fact, which the scripts know better than the harness. A rule *could* also give
  batches a shared lane `pt-classes:read` with reader/writer semantics; that is left for phase 4.
- **Weights** make a CPU build and a CUDA build overlap only when 90 GB of RAM is in budget. On the
  2026-11-25 host they would serialize on RAM alone, while every CPU batch still fits beside one
  build.

## 5. Implementation plan

| Phase | Change | Files | Tests |
|---|---|---|---|
| 1 (smallest: removes cross-backend serialization) | Add `weighted` class + `lanes` (literal names and `${argv[N]}`); `reserve` refuses on lane overlap or `*`, not on any activity; `Waiter` records lanes; the earlier-waiter check considers only waiters with a conflicting lane; `conflictingProcesses` considers only processes whose retained decision shares a lane or is `*` | `ResourcePolicy.java` (validate, `Decision` gains `lanes`), `SystemActivityCoordinator.java` (`reserve`, `awaitTurn`, `Waiter`), `CoordinationActivity`, `HighMemoryToolCallGuard.java` (`conflictingProcesses`, metadata), `ProcessCoordEntry` (retain lanes) | Two `build:cpu`/`build:cuda` reservations both admitted; `build:cuda` twice refused; a weightless `high` refuses everything and is refused by everything; a `${argv[0]}` capture; backward-compat fixtures for every existing policy file in the repo |
| 2 | `weights` + `budget`; admission rule 2 and 3; budget defaults from the hardware snapshot | `ResourcePolicy.java`, `SystemActivityCoordinator.java`, `LocalSubprocessWatchdog.java` (expose the snapshot for defaults) | Sum-fits/does-not-fit per dimension; measured-probe interaction with a ramping job (fake RSS); GPU `any` picks a device that fits |
| 3 | Fairness: reservation after `reserveAfterSeconds`, wake-all-admissible; `tool: "*"` rules | `SystemActivityCoordinator.java` | Small job overtakes blocked big job; big job gets its reservation after the deadline; no wakeup storm (each woken waiter admissible) |
| 4 | Watchdog victim order + declaration in kill notice; reader/writer lanes | `BackgroundProcessManager.java`, `SystemPressureConfig.java` | Over-declaration tree chosen over a larger in-budget tree; notice text |
| 5 | Observability in `query_activities`, `/resources show`, blocked-launch metadata | `EditCoordinatorTool.java`, the `/resources` command | Snapshot tests of the text and the JSON |

Phase 1 is roughly a day of work. On its own it would have let the 2026-11-25 CPU batches and test
compile start beside the CUDA build under a `weighted` class, with the lanes the policy names,
instead of falling back to unprotected `low`.

## 6. Alternatives considered

- **cgroups v2 / `systemd-run --scope -p MemoryMax=`.** These give real containment and accounting,
  and would be a good complement for enforcing a declaration: launch each admitted job in a scope
  with `MemoryHigh` at its declared RAM. But they are not an admission policy, they are Linux-only,
  and they need user-session systemd. The recommendation is to add them as an optional enforcement
  backend after phase 2.
- **A separate scheduler daemon.** It could keep queues in memory, but adds a process to supervise,
  and the file-lock design already handles crashes through owner-pid and TTL. Not needed.
- **More `high`/`low` rules per project** (the status quo). Rejected: this is what produced the
  serialization-or-no-protection choice.
- **Kill-on-pressure only** (all `low`, rely on the watchdog). Rejected: it kills the most valuable
  job (the long build) and wastes the work done so far.

## 7. Risks

- **Wrong declarations.** Too low over-commits; too high serializes. Mitigation: `/resources show`
  displays measured peak RSS per rule id over the last N runs, plus the phase-4 overrun victim
  rule.
- **Lane-name typos** silently fail to exclude. Mitigation: `/resources check` lists the lanes a
  command would take; the validator warns about lane names used by only one rule.
- **Mixed versions during rollout.** An older CLI that sees a `weighted` record must treat it as
  `high`, which is safe. Make that true by adding the field before any policy uses it: phase 1
  ships the reader first.

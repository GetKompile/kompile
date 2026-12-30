# 24/7 Software Factories: Serving a Team With Federated Agents

Running a single coding agent interactively on a laptop is straightforward. Running a **wide variety of agents across machines 24/7 to serve an engineering team** — without broken builds, conflicting file edits, runaway token bills, or unreviewable diffs — requires a runtime designed for control, code review, and continuous operation.

Kompile acts as a **federated agent runtime** for software factories: you connect developer machines, build servers, GPU workstations, team storage, and multiple AI providers under one governed execution layer so your team ships faster with verifiable quality.

---

## How a federated software factory fits together

Instead of locking your team to one AI vendor or one machine, Kompile lets each role run on the right model and machine while sharing memory, skills, rules, and review trails:

```mermaid
flowchart LR
    TEAM["Engineering Team\n(Terminal CLI • Web Harness :8081 • Editors via ACP)"] --> CTRL["Kompile Federated Runtime\nEnforcer • Edit Locks • Resource Lanes • Judge"]
    CTRL --> FLEET["Mixed Agent Fleet\nClaude • Codex • Antigravity (agy)\nCopilot • OpenCode • Open-Weight APIs • Local Models"]
    CTRL --> REVIEW["Built-In Code Review & Verification\nStaged Drafts • Diff Index • Fail-Closed LSP\nQuorum Reviews • Automatic Test Milestones"]
    CTRL <--> FED["Cross-Machine Federation\nEncrypted Peers (kompile peer)\nTeam Blob Stores & Shared Sources (/sources)"]
    FED --> MACHINES["Remote Build Boxes & GPU Workstations\nShared Memories • Skills • Transcripts • Local Models"]
```

Every repository gets its own isolated workspace folder (`<repo>/.kompile/`, created automatically) for project rules, code indexes, staged drafts, and logs, while personal sign-ins and global defaults live in your Kompile home folder (`~/.kompile/`). See **[Projects](./projects.md)** for the full folder layout.

---

## 1. Run a wide variety of agents across systems

Different engineering tasks call for different models and machines:

- **Mix frontier leads with economical workers:** Run a frontier reasoning model on your lead coordination thread while delegating broad file exploration, refactors, test generation, and documentation passes to fast open-weight APIs (OpenRouter, Fireworks, Together), subscription workers, or self-hosted local models. See **[Quickstarts by Audience](./quickstarts.md)** for per-vendor setup and recommended worker tiers.
- **Orchestrate existing coding CLIs without lock-in:** Wrap or connect Claude Code, Codex, Antigravity (`agy`), GitHub Copilot, and OpenCode through **[MCP Integration](/mcp/)** (Model Context Protocol — the standard tool interface Kompile exposes to external agents) or passthrough mode so every vendor obeys the same guardrails and shares the same project memory.
- **Federate across machines:** Pair laptops, CI/build hosts, and GPU workstations over direct encrypted connections (**[Peers & Sources](../concepts/peers-and-sources.md)** — `kompile peer` and `/sources`). Agents can search memories, transcripts, and skills across machines without copying files manually, and even call local models hosted on a team GPU box.
- **Share team playbooks once:** Store team-approved [Skills](../concepts/skill-manager.md), agent roles (`/roles`), and standing rules (`AGENTS.md`) in a shared folder or object store (`/sources`) — or bundle them into a portable **[Kompile Spin](../cli/spins.md)** so every teammate and build agent starts with the exact same conventions.

---

## 2. Keep 24/7 workflows running without babysitting

Autonomous loops break down when sessions hit context limits, providers rate-limit, or background builds finish while nobody is watching. Kompile builds continuous operation into the core loop:

| 24/7 Capability | How it keeps workflows moving | Learn more |
|---|---|---|
| **Event-driven wake-ups (no polling loops)** | Background builds, test suites, and long jobs run asynchronously and wake the agent automatically when they complete or fail. | **[Monitors & Reactive Wake-Ups](../concepts/monitors.md)** |
| **Model-aware auto-compaction** | Long sessions compact older turns automatically before hitting context limits while reloading active memories and skills so constraints are never forgotten. | **[Context Compaction](../concepts/compaction.md)** |
| **Automatic model failover** | Configure fallback ladders (`/model failover` and `/subagent-config failover`) so rate limits, outages, or quota ceilings seamlessly route to the next approved model. | **[Import, Resume & Failover](../concepts/import-and-resume.md)** |
| **Crash & reboot recovery** | Reopen every active session after a restart with `kompile resume-all`, or switch providers mid-conversation without losing history. | **[How a Session Works](./how-it-works.md)** |
| **Multi-project team supervision** | Monitor up to 64 concurrent chat panes across repositories side by side in the browser (`kompile chat --web`) with live streaming, subagent controls, embedded terminals, cost dashboards, and storage management. | **[The Web Harness](../concepts/web-harness.md)** |

---

## 3. Built-in tools to control agents mechanically

In a 24/7 factory serving a team, prompt instructions alone are not a safety boundary. Kompile separates hard mechanical rules from probabilistic supervision:

- **[The Enforcer](../concepts/enforcer.md) (deterministic pre-tool guardrails):** Blocks violations before they run — requiring read-before-edit, routing file/search/build operations through managed tools instead of raw shell workarounds, and enforcing project-specific rules with zero LLM overhead.
- **[Edit Coordinator & Message Bus](../concepts/edit-coordinator-message-bus.md):** Coordinates file-level locks (`edit_coordinator`) so parallel agents working across the same repository never overwrite each other's changes.
- **[Resource Policies](/resource-policies):** Serializes or bounds heavy build and test commands into named lanes so parallel agents cannot starve a shared workstation or CI box.
- **[Subagent Governance](../concepts/subagents.md):** Strips uncontrolled vendor-native child-spawning tools, enforces hard concurrency, token, USD, and runtime caps via `/subagent-config`, bans expensive frontier models from worker pools, and requires every worker to file a structured `progress` report before exiting.
- **[Workflow Teams & Approval Gates](../cli/workflows.md):** Define named multi-agent teams (`/workflow create`) with explicit delegation edges, per-role models, and human-in-the-loop approval gates (`/workflow approve`) before sensitive actions land.
- **[The Judge](../concepts/judge.md):** Runs fail-open compliance and goal-drift checks across turns, with automatic diff-archive snapshots so drifting changes can be rolled back cleanly.

---

## 4. Built-in tools to review code and ship faster

Speed only helps a team if reviewers can trust and verify what agents produce. Kompile's **[Coding Tools](/coding/)** are designed so agents navigate cheaply, stage clean diffs, and prove their work before handing it to a human:

1. **Navigate without context bloat:** **[Local Code Index](../coding/code-index.md)** (`code_search`, `code_graph`, impact/blast-radius analysis) and **[File Context](../coding/file-context.md)** let agents orient across large repositories without dumping entire files into prompts.
2. **Stage reviewable changes with [Draft Workflow](../coding/draft-workflow.md):** Agents can write changes into an isolated staging branch (`.kompile/drafts.git`) using `draft` / `draft_batch`, rebase cleanly onto upstream edits, show a reviewable patch, and apply or revert atomically without polluting the main working tree during builds.
3. **Verify before declaring done with fail-closed [LSP Checks](../coding/lsp.md):** Run `lsp action=check` across touched files using real language servers (~45 languages) to catch compile and type errors deterministically before handing work back.
4. **Cross-check tricky changes with `quorum_task`:** Dispatch independent reviewer agents across different model families to inspect a patch and surface disagreements before merge. See **[Hands-On Guide to Subagents](./subagent-walkthrough.md)**.
5. **Inspect exact edit provenance with [Diff Index](../coding/diff-index.md):** Query `/diffs` or `diff_index` to filter every file change by agent, model, session, or time window — including untracked files and draft applies.
6. **Verify real test runs with [Automatic Test Milestones](../coding/test-milestones.md):** Kompile automatically records pass/fail test executions stamped with the exact Git commit (`HEAD`) and originating agent/subagent, preventing unverified "tests pass" claims.

---

## 5. Quick recipe: stand up a team software factory

```bash
# 1. Install Kompile on each developer laptop, build box, or workstation
curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash
kompile onboard

# 2. Initialize project rules and code index inside a shared repository
cd /path/to/your-repo
kompile configure init
kompile code-index

# 3. Pair machines and attach a shared team source (e.g., S3/R2 or shared folder)
kompile peer pair
kompile sources add team-store type=blob-store ref=team-archive components=memories,skills,roles,transcripts

# 4. Launch the multi-project Web Harness (or terminal chat) and configure guardrails interactively
kompile chat --web
```

Inside chat, run the interactive numbered wizards — or just ask your agent to configure them with dry-run previews:

- `/enforcer` — enable deterministic pre-tool rules and draft staging
- `/subagent-config` — cap worker concurrency, ban frontier models from worker lanes, and set failover ladders
- `/resources setup` — protect shared build/test lanes from contention
- `/workflow create` — wire up a multi-agent team (planner, implementer, reviewer) with approval gates

---

## Where to go next

- **[Worked Examples: 24/7 Federated Software Factory](./worked-examples.md#example-3-24-7-federated-software-factory)** — concrete two-machine run with `multi_task`, `draft`, fail-closed `lsp`, `quorum_task`, and `/diffs`
- **[Hands-On Guide to Subagents](./subagent-walkthrough.md)** — run parallel `multi_task` workers and `quorum_task` code reviews
- **[Connecting Channels (Telegram, Slack, Discord, WhatsApp, Email)](./channel-walkthroughs.md)** — steer agents and receive allowlisted build/review notifications directly from team messaging apps
- **[Connecting Peers & Remote Storage](./peer-walkthroughs.md)** — pair workstations, share team memories/skills, and offload work across machines
- **[Coding Tools Overview](/coding/)** — dive into Local Code Index, LSP checks, Draft Workflow, Diff Index, and Test Milestones
- **[Customizing the Harness With an Agent](./customize-harness-with-agent.md)** — tailor Enforcer, Judge, hooks, and resource policies interactively
- **[Standard Daily Workflow](./daily-workflow.md)** — turn day-to-day runs into a compounding, cost-controlled engineering loop

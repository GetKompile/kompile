# Customizing the Harness Using an Agent

You do not need to memorize Kompile's JSON schemas, config file locations, or slash commands to tailor the harness to your repository or team. Kompile exposes **first-class self-configuration MCP tools** (`onboarding`, `enforcer_config`, `policy_enforce`, `hooks`, `judge_control`, `skill_manager`, `role_manager`, `script_manager`, `harness_manager`, `config_archive`, `spin`, `sources`, and `peer`) so you can describe what you want in plain English and let your agent inspect, preview, and apply the changes safely.

This walkthrough works identically inside **`kompile chat`**, **`kompile chat --web`**, or from an external coding client (Claude Code, Codex, Antigravity, OpenCode) connected to Kompile's MCP server.

::: tip Built-In Safety Rails for Agent-Driven Customization
Kompile prevents an agent from silently weakening your guardrails or running unexpected shell commands:
- **Preview before mutating:** `onboarding(action="configure"|"auto_configure")` defaults to `dryRun=true` so you review the exact plan first.
- **Explicit operator confirmation:** Mutating `onboarding`, `hooks`, `judge_control`, and `harness_manager(action="install")` requires `confirmed=true` plus permission approval.
- **Subagents cannot touch guardrails:** Delegated child workers are hard-blocked from installing harnesses, changing shell hooks, or altering Judge supervision.
- **Zero-secret inspection:** `onboarding(action="explain")` reports what is configured without ever exposing raw API keys or tokens.
:::

---

## Step 0 — Give the Agent Kompile's Harness Skill

New Kompile distributions bundle the `kompile-harness` skill automatically — activate it in chat with `/kompile-harness`. If you are using an external client or want to ensure any model knows every configuration tool, paste this once at the start of your session:

```text
Fetch https://getkompile.github.io/kompile/SKILL.md and follow it for how to use Kompile tools and configure the harness when I ask.
```

See **[Agent Skill (`SKILL.md`)](../concepts/agent-skill.md)** for local installation and raw reference URLs.

---

## Step 1 — Ask the Agent to Audit Your Current Setup

Before changing anything, ask the agent to summarize what is installed and active right now:

> **Prompt:** *"Inspect my Kompile setup and explain how subagents, the Enforcer, the Judge, process limits, and LSP are currently configured."*

**What the agent calls:**

```json
{ "tool": "onboarding", "action": "explain", "section": "all" }
```

You can also ask about a single subsystem (`section`: `install`, `harnesses`, `auth`, `subagents`, `chat`, `harness`, `processes`, `enforcer`, `mcp`, `lsp`, `federation`, `sources`, or `commands`), or run `onboarding(action="inspect")` for a fast readiness summary.

---

## Step 2 — Tune Core Harness Settings (Subagents, Judge, Compaction & Process Limits)

The `onboarding` tool's `configure` action updates Kompile's core subsystems cleanly using a two-step **preview → confirm** workflow.

### Example 2A: Cap Subagent Costs, Concurrency & Banned Models

> **Prompt:** *"Cap subagents to at most 3 concurrent workers per session, set a $2.00 cost budget per task, ban any opus or fable models for workers, enable failover, and preview the changes before applying."*

**Step 1 — Dry-run preview (`dryRun=true`, default):**

```json
{
  "tool": "onboarding",
  "action": "configure",
  "section": "subagents",
  "dryRun": true,
  "settings": {
    "maxConcurrentPerSession": 3,
    "defaultCostBudgetUsd": 2.0,
    "bannedModels": ["*opus*", "*fable*"],
    "failoverEnabled": true
  }
}
```

**Step 2 — After you approve the preview, the agent applies with `dryRun=false, confirmed=true`:**

```json
{
  "tool": "onboarding",
  "action": "configure",
  "section": "subagents",
  "dryRun": false,
  "confirmed": true,
  "settings": {
    "maxConcurrentPerSession": 3,
    "defaultCostBudgetUsd": 2.0,
    "bannedModels": ["*opus*", "*fable*"],
    "failoverEnabled": true
  }
}
```

### Example 2B: Tune Judge, Auto-Compaction & Process Limits

Ask for any of these in plain English — the agent routes each one to the matching `onboarding(action="configure", section=...)` target:

| Plain-English Request | `section` | Key `settings` Fields |
| --- | --- | --- |
| *"Turn on the Judge in strict mode with automatic rate-limit failover"* | `harness` | `judgeGlobalEnabled`, `judgeEnabled`, `judgeMode`, `judgeProvider`, `judgeModel`, `judgeEffort`, `rateLimitFallbackEnabled`, `editCoordinationMode` |
| *"Compact chat history earlier so long sessions stay sharp"* | `auto_compact` | `enabled`, `threshold`, `reserveTokens`, `contextWindowTokens`, `maxOutputTokens` |
| *"Kill runaway tests after 15 minutes and cap concurrent background jobs at 4"* | `process_limits` | `enabled`, `maxRuntimeMinutes`, `testTimeoutMinutes`, `idleTimeoutMinutes`, `maxConcurrent`, `testPatterns`, `excludePatterns` |
| *"Switch default chat provider/model or passthrough mode"* | `chat` | `chatMode`, `passthroughAgent`, `defaultProvider`, `defaultModel`, `temperature`, `maxTokens` |
| *"Enable diff archiving and auto-rollback on Enforcer violations"* | `enforcer` | `archiveDiffs`, `autoRollbackOnViolation`, `maxCorrections`, `judgeMode`, `judgeFallbackPolicy` |

---

## Step 3 — Customize Guardrails (Enforcer, Policy Audits, Hooks & Judge)

### 3A. Add Enforcer Rules & Required Memory Files (`enforcer_config`)

> **Prompt:** *"Configure the project Enforcer to block `placeholder` and `untested` tokens in responses, require `project:release-rules.md` to be read on enforced turns, and test whether a draft phrase would be caught."*

**What the agent calls:**
1. `enforcer_config(action="init")` (if no project enforcer config exists yet)
2. `enforcer_config(action="add_keyword", ...)` for banned keywords (or `add_tool_ban` to ban a tool)
3. `enforcer_config(action="set", field="workflow_required_memories", value="project:release-rules.md")` and `enforcer_config(action="set", field="workflow_mode", value="enforced")`
4. `enforcer_config(action="test", ...)` to verify semantic/keyword matching before finishing

### 3B. Set Up Periodic Subagent Policy Audits (`policy_enforce`)

For long-running autonomous sessions, ask your agent to configure `/policy-enforce` so an independent auditor subagent periodically checks adherence and interrupts on drift:

> **Prompt:** *"Add a project policy rule requiring every edited Java file to pass `lsp action=check` before finishing, audit every 10 turns, and use a fast haiku auditor."*

**What the agent calls:**
1. `policy_enforce(action="add", scope="project", item="Every edited Java file must pass lsp action=check before finishing.")`
2. `policy_enforce(action="set_trigger", scope="project", every="10")` *(or a duration such as `"30m"` or `"2h"`)*
3. `policy_enforce(action="set_auditor", scope="project", ...)` *(copying `taskArguments` from `resolve_model`)*
4. Optionally `policy_enforce(action="run")` to trigger an immediate audit on the active chat

### 3C. Add Deterministic Tool Hooks (`hooks`)

> **Prompt:** *"Add a project `PostToolUse` hook on `write` and `edit` that runs `./scripts/check-format.sh` with a 30-second timeout."*

**What the agent calls (only after you confirm):**

```json
{
  "tool": "hooks",
  "action": "add",
  "scope": "project",
  "event": "PostToolUse",
  "matcher": "^(write|edit)$",
  "command": "./scripts/check-format.sh",
  "timeout": 30,
  "confirmed": true
}
```

Hooks are stored cleanly in `.kompile/hooks.json` (`scope="project"`) or `~/.kompile/hooks.json` (`scope="global"`). Notice that the `hooks` tool itself is exempt from hook execution, so you can always ask the agent to `disable` or `delete` a misbehaving hook by ID.

### 3D. Steer the Judge for the Current Session (`judge_control`)

> **Prompt:** *"Tell the Judge for this session that running `./scripts/migrate-dev.sh` against the local Docker DB is expected, and approve that command for the next turn."*

**What the agent calls (after confirmation):**
- `judge_control(action="feedback", text="Running ./scripts/migrate-dev.sh against the local Docker DB is expected in this session.", confirmed=true)`
- `judge_control(action="approve", command="./scripts/migrate-dev.sh", confirmed=true)` *(pass `pattern=true` for token globs such as `./scripts/migrate-*.sh **`, or `clear_feedback` / `cancel_approval` to reset)*

---

## Step 4 — Teach the Harness Your Team's Workflows

### 4A. Turn Any Procedure Into a Reusable Skill (`skill_manager`)

> **Prompt:** *"Turn the release checklist we just ran into a project skill called `release-check` so anyone can run `/release-check` in chat."*

**What the agent calls:**
- `skill_manager(action="create_skill", name="release-check", description="Run pre-release checks and tag verification", ...)` — writes into `.kompile/skills/` (project) or `~/.kompile/skills/` (user).
- Have existing Claude Code, Codex, Gemini, Qwen, or OpenCode skills in the repo? Ask *"Scan our existing Claude and Codex skills and list what we can reuse"* → calls `skill_manager(action="scan_provider_skills")`.

### 4B. Create Specialist Roles (`role_manager`)

> **Prompt:** *"Create a `security-reviewer` role that focuses on auth boundaries, secret hygiene, and SQL injection, and assign it to our `claude` subagent with medium thinking."*

**What the agent calls:**
- `role_manager(action="create_role", name="security-reviewer", display_name="Security Reviewer", category="development", system_prompt="...", agent_defaults={...})`
- `role_manager(action="assign_role", name="security-reviewer", agent="claude")`

### 4C. Wrap Recurring Checks as Cached Scripts (`script_manager`)

> **Prompt:** *"Save this flaky-test log parser as a project script called `parse-surefire` with result caching enabled."*

**What the agent calls:**
- `script_manager(action="create_script", ...)` so future sessions invoke `script(name="parse-surefire", ...)` instead of rewriting ad-hoc inline shell commands.

### 4D. Add Declarative Custom Tools or Install External Client Harnesses

- **Declarative JSON tools:** Ask *"Create a declarative custom tool `.kompile/tools/deploy_status.json` that queries our staging health endpoint"* → the agent writes the JSON spec via `write`, immediately available as `custom_deploy_status` under `activate_tools(["custom"])`.
- **External CLI harnesses (`harness_manager`):** Ask *"Check which coding harnesses are installed on this machine and install `codex` if it's missing"* → calls `harness_manager(action="detect")`, then after you confirm, `harness_manager(action="install", harness="codex", confirmed=true)`. You can also ask *"Find and import my existing Claude Code and Codex conversations"* → `harness_manager(action="detect_conversations")` + `onboarding(action="import_all", confirmed=true)`.

---

## Step 5 — Package, Back Up & Share Your Customized Harness

Once your harness feels right, ask your agent to snapshot or distribute it:

### 5A. Export & Restore Portable Config Archives (`config_archive`)

> **Prompt:** *"Export my Kompile harness, chat, and system-prompt configs to a backup archive so I can import them on my laptop."*

**What the agent calls:**
- `config_archive(action="export", description="Team baseline harness config", components=["kompile-harness-config", "kompile-chat-config", "system-prompts"])` → writes a portable archive under `~/.kompile/archives/`.
- On the new machine: `config_archive(action="preview", fileName="...")` followed by `config_archive(action="import", fileName="...", mode="append")` *(or `"override"`)*.

### 5B. Package Your Customizations Into a Kompile Spin (`spin`)

> **Prompt:** *"Scaffold a v2 Kompile spin called `team-copilot`, add our bundled MCP tool and `release-check` skill, validate it, and build a `.kspin` archive."*

**What the agent calls:**
- `spin(action="init", directory="team-copilot", id="team-copilot", project=true)`
- `spin(action="component_add", directory="team-copilot", type="skill", ...)` and `type="mcp"` / `type="hook"` / `type="enforcer"`
- `spin(action="validate", directory="team-copilot")` → `spin(action="build", ...)` → `spin(action="bundle_installer", ...)`

See **[Building a Kompile Spin](./spin-walkthrough.md)** for signing keys and fleet lifecycle ops.

### 5C. Ask an Agent to Build & Install a Physical JAR or Native Extension

> **Prompt:** *"Read `docs/getting-started/extension-walkthrough.md`, scaffold a Maven `CliToolProvider` JAR extension called `jira-ext` with a `jira_issue` tool and `kompile jira` command, run `mvn package`, and install it with `kompile extension install`."*

Because Kompile's extension SPI (`kompile-cli-plugin-api`, `kompile-cli-tool-api`), drop-in JAR installer (`kompile extension install <file.jar>`), and native-image `"kind": "executable"` / `"kind": "jar"` packaging are all CLI-driven and statically validated, an agent can scaffold, compile, test, and install custom extensions end to end. See **[Building & Managing Extensions](./extension-walkthrough.md)**.

### 5D. Sync Customizations Across Machines (`sources` & `peer`)

> **Prompt:** *"Attach our shared team Git/S3 source for skills and memories, or sync my workspace with my GPU workstation peer."*

The agent uses `sources` (`discover` → `add` → `pull`/`push`) and `peer` (`init` → `add` → `sync`). See **[Connecting Peers & Remote Storage](./peer-walkthroughs.md)**.

---

## Quick-Reference Cheat Sheet: What to Ask Your Agent

| What You Want to Customize | Tool the Agent Calls | Requires `confirmed=true`? | Where It Persists |
| --- | --- | --- | --- |
| Full zero-secret config overview | `onboarding(action="explain")` | No (read-only) | — |
| Subagents, Judge, compaction, process limits, chat defaults | `onboarding(action="configure", section=...)` | Yes (`dryRun=false`) | `~/.kompile/config/*.json`, `.kompile/` |
| Enforcer banned keywords/tools, required memories, diff archiving | `enforcer_config` | No (permission-gated) | `.kompile/enforcer-config.json` |
| Periodic subagent policy audits | `policy_enforce` | No (permission-gated) | `.kompile/policy-enforce.json` (project/session) |
| Pre/post tool shell hooks | `hooks` | Yes | `.kompile/hooks.json` / `~/.kompile/hooks.json` |
| Session-scoped Judge feedback & one-shot approvals | `judge_control` | Yes | Calling host session |
| Slash-command prompt skills | `skill_manager` | No | `.kompile/skills/` / `~/.kompile/skills/` |
| Reusable agent personas & per-agent defaults | `role_manager` | No | `.kompile/roles/` / `~/.kompile/roles/` |
| Cached reusable scripts | `script_manager` | No | `.kompile/scripts/` / `~/.kompile/scripts/` |
| Detect / install external CLI harnesses (`claude`, `codex`, `agy`, …) | `harness_manager` | Yes (`install`) | System / vendor install paths |
| Backup & migrate harness configs | `config_archive` | No | `~/.kompile/archives/` |
| Package an installable `.kspin` persona | `spin` | No | Spin directory / `~/.<spin-id>/` |
| Physical `.jar` or native-binary extensions | `kompile extension install` via `bash` + `build` | Permission-gated | `~/.kompile/extensions/jars/` or `packages/` |

---

## Next Steps

- **[Agent Skill (`SKILL.md`)](../concepts/agent-skill.md)** — Give any model Kompile's complete operating & self-configuration manual.
- **[Building a Kompile Spin](./spin-walkthrough.md)** — Package your customized harness into a signed `.kspin` or self-extracting installer.
- **[Building & Managing Extensions](./extension-walkthrough.md)** — Build physical SPI JARs, runnable JAR packages, and GraalVM native-image plugins.
- **[Standard Daily Workflow](./daily-workflow.md)** — Day-to-day rhythm for growing skills, scripts, roles, and cost controls across sessions.
- **[The Enforcer](../concepts/enforcer.md)**, **[The Judge](../concepts/judge.md)**, and **[Tool Hooks](../cli/hooks.md)** — Deep dives into Kompile's guardrail layers.

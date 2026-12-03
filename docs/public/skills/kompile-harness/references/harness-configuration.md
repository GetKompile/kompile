# Kompile Harness Configuration Reference

Load this reference when inspecting, onboarding, or tuning a Kompile installation or project.

## 1. Read-Only Inspection (Start Here)

- **MCP**: `onboarding(action="explain", section="all")` (or a single section: `install|harnesses|auth|subagents|chat|harness|processes|enforcer|mcp|lsp|federation|commands`).
- **CLI / Chat**: `kompile explain` / `/explain` (add `--probe-peers` for live TLS peer checks, `--json` for machine output).
- **Diagnostics**: `kompile doctor` (environment and distribution health).

## 2. Programmatic Configuration via `onboarding` MCP Tool

Always preview with `dryRun=true` before applying with `dryRun=false, confirmed=true`:

- `onboarding(action="configure", section="subagents", settings={...})` — routes, model bans, concurrency, budgets, auto-resume, preloaded tools.
- `onboarding(action="configure", section="harness", settings={...})` — judge backend defaults and multi-agent edit locks.
- `onboarding(action="configure", section="auto_compact", settings={...})` — auto-compaction thresholds.
- `onboarding(action="configure", section="process_limits", settings={...})` — background process and test timeouts.
- `onboarding(action="configure", section="chat", settings={...})` — chat mode/provider defaults.
- `onboarding(action="configure", section="enforcer", settings={...})` — project enforcer rules.
- `onboarding(action="auto_configure", ...)` — bootstrap a fresh/minimal install in one pass.

## 3. Subagent Cost & Failover Controls (`/subagent-config`, `/model failover`)

Recommended baseline to prevent frontier spend from multiplying across parallel workers:

```text
/subagent-config ban *opus*
/subagent-config ban *fable*
/subagent-config ban *astra*
/subagent-config ban *neon*
/subagent-config route <provider>/<fast-worker-model> auth=<method> credential=<name>
/subagent-config per-session 4
/subagent-config budget 500000
/subagent-config cost-budget 2.00
/subagent-config preload-tools read,grep,glob,edit,write,bash
```

- **Main chat failover ladder**: `/model failover` (`status|on|off|clear|remove N|order FROM TO|save {...}`).
- **Subagent failover ladder**: `/subagent-config failover` (independent of main chat).
- **Never** embed raw API keys or tokens in route JSON — reference saved credential names only.
- **Inspect spend first**: `/usage` (vendor account quotas), `/cost` (session ledger), `/subagent-breakdown [id|latest]`, `/dashboard-tokens`, `/dashboard-tools`.

## 4. Terminal Display & CLI Wizards (`/ui`, `kompile configure`)

- Interactive wizards: `kompile onboard`, `kompile configure [init|chat|ui|passthrough|enforcer|judge|code-index|agent-defaults|mcp|gateway|app]`.
- In-chat display presets: `/ui preset classic|focused|verbose`, `/ui layout inline|split|auto`, `/ui save global|project|session`.
- Presentation files (never secrets): `~/.kompile/chat-ui-config.json` → `<repo>/.kompile/chat-ui-config.json` → `~/.kompile/conversations/<id>.chat-ui-config.json`.

## 5. Codifying Skills, Scripts & Roles

- **Skills (`skill_manager`)**: `create_skill` with `project_scope=true` (`.kompile/skills/`) or `false` (`~/.kompile/skills/`), `layout=flat` (`<name>.md`) or `layout=package` (`<name>/SKILL.md` + `references/`). Use `scan_provider_skills` to inspect existing `.claude/` / `.codex/` / `.opencode/` repo skills.
- **Scripts (`script_manager`)**: `create_script` with `project_scope=true`, supported interpreter, and `cache_results=true` for pure deterministic verification scripts. Run by name via `script`.
- **Roles (`role_manager`)**: create specialized personas with explicit `tools` allowlists (e.g., read-only reviewer roles) and model hints.

## 6. Automatic Test Milestones (`.kompile/test-milestones/config.json`)

Automatic capture runs with zero configuration across 20+ runners (`mvn`, `gradle`, `pytest`, `jest`/`vitest`/`mocha`/`playwright`, `cargo`, `go`, `ctest`/`gtest`/`catch2`, `dotnet`, `swift`, `dart`/`flutter`, `rspec`, `bats`, etc.). Customize per project via `autoCapture`:

- `enabled`, `fallbackEnabled`, `disabledFrameworks`, `includeCommands`, `excludeCommands`, `reportPaths`
- `customRules`: `[{ "commandRegex": "...", "summaryRegex": "...(?<total>\\d+)...(?<passed>\\d+)...(?<failed>\\d+)..." }]`

## 7. Multi-Machine Sources & Peers (`sources`, `peer`)

- **Unified sources (`sources` / `/sources`)**: attach `peer`, `blob-store` (S3/R2/MinIO/FS/`kompile-http`), `github-releases`, `local-dir`, or `external-harness` (`~/.kompile/config/sources.json`, zero secrets). Never exposes credentials or machine-bound GPU configs.
- **Encrypted CLI peers (`peer` / `kompile peer`)**: pinned TLS (`:7337`, non-secret UDP LAN discovery `:7338`) for zero-copy federated search (`include_peers=true`), dry-run-first state sync, runtime artifact sync (`--allow-artifacts`), shared GPU model serving (`--allow-models`), agent mailboxes, and advisory judging (`--allow-judge`).
- **Delegated subagent boundary**: subagents may run read-only `sources`/`peer` queries and poll/ack their own inbox, never alter peer exposure, mutate profiles, or authorize remote judge spend.

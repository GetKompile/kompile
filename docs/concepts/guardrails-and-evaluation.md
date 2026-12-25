# Guardrails and Evaluation

Kompile exposes guardrails and evaluation at **two layers**, matching its two runtime surfaces:

1. **CLI & MCP Agent Harness** (runs locally with zero server required) — Enforcer & Judge policies, Command Guardrails, the LLM Tool Gateway, agent evaluation suites (`eval`), the model performance harness (`perf`), and test milestones.
2. **Admin Server** (runs on the admin console `:8080`) — RAG input/output content guardrails and dataset A/B experiments.

---

## Part 1: CLI & MCP Harness Guardrails & Evaluation

### Harness Guardrail Layers

The coding-agent harness layers deterministic checks and LLM-backed oversight around tool execution:

| Layer | Where it runs | How to inspect or configure |
| --- | --- | --- |
| **Deterministic Enforcer & Hooks** | Every tool call in `kompile chat`, `kompile mcp-stdio`, and `kompile serve` | `/judge`, `/policy-enforce`, `/hooks` — see **[The Enforcer](enforcer.md)** |
| **Inline Compliance & Direction Judge** | Tool calls, turn completions, and subagent runs | `/judge`, `/judge-global`, `/direction` — see **[The Judge](judge.md)** |
| **Command Guardrails** (`CommandGuardrail`) | Shell command regex rules (`.kompile/config/command-guardrails.json`, `~/.kompile/config/command-guardrails.json`, or built-in defaults) | `/gateway status`, `/gateway rules` |
| **LLM Tool Gateway** | Evaluates non-read-only tool calls (`ALLOW` / `REWRITE` / `BLOCK`) before execution across `kompile chat`, `kompile mcp-stdio`, and `kompile serve` | `/gateway` (alias `/guardrails`), `kompile configure gateway`, `kompile config tool-gateway` |
| **Periodic Transcript Audits** | Out-of-band session review | `/policy-enforce` — see **[Auditing & Provenance](auditing.md)** |

### Tool Gateway (CLI & MCP)

The Tool Gateway evaluates proposed tool calls against user-defined rules before execution and can `ALLOW`, `REWRITE` arguments, or `BLOCK` the call with corrective feedback.

- Cheap, local read-only tools (`read`, `grep`, `glob`, `list`) always bypass LLM network evaluation so everyday search never stalls.
- Disabled by default until enabled in `~/.kompile/config/tool-gateway-config.json` (or `feature-flags-config.json`), adding zero overhead when off.
- Rules live in `~/.kompile/config/tool-gateway-rules.json` (shared across CLI and companion apps).

```bash
# Interactive setup wizard from the terminal
kompile configure gateway

# Inspect or update gateway settings
kompile config tool-gateway
```

Inside `kompile chat`:

```text
/gateway status     # Show Tool Gateway state + active Command Guardrail source
/gateway rules      # List Tool Gateway rules and Command Guardrail patterns
/gateway setup      # Launch the interactive Tool Gateway wizard and hot-reload
/gateway reload     # Reload tool-gateway-config.json and rules without restarting
/guardrails         # Alias for /gateway
```

Configuration options: model source, fail-open behavior, dry-run mode, evaluation timeout, and per-rule conditions/actions.

### Agent Evaluation Suites (`eval`) & Built-In Benchmarks (`kompile eval builtin`)

> [!TIP]
> **Full evaluation guide:** See **[Running Evaluations (`kompile eval`)](./running-evals.md)** for the complete native CLI (`kompile eval builtin`, `kompile eval long-context`, `kompile eval gui-grounding`, `kompile eval computer-use-safety`), `/eval` slash commands, `builtin_eval` MCP tool, Web Harness `/#/evals` UI, how paired arms and scoring work, and the full 11-family suite catalog.

The CLI evaluation harness runs both Kompile's built-in benchmark catalog and custom YAML/JSON suites against coding agents, tracks pass/fail outcomes, optionally scores completions with a judge LLM, and stores historical runs for trend and side-by-side comparison.

It is exposed across **all four harness surfaces**:

- **CLI**: `kompile eval ...` (including `kompile eval builtin ...`, `long-context`, `gui-grounding`, and `computer-use-safety`)
- **Interactive chat**: `/eval ...` and `/eval builtin ...`
- **MCP tools** (`kompile mcp-stdio` and `kompile serve`): `builtin_eval` (`list_suites`, `run`, `list_jobs`, `status`, `logs`, `cancel`, `list_reports`, `show_report`) and `eval` (`list_suites`, `list_runs`, `show_run`, `inspect_suite`, `create_suite`, `compare_runs`, `trend`, `delete_run`)
- **Web Harness**: `kompile chat --web` → **`/#/evals`**

```bash
# Scaffold and validate a suite file
kompile eval create my-suite.yaml
kompile eval inspect my-suite.yaml

# Run an evaluation suite against an agent (optionally with judge scoring)
kompile eval run my-suite.yaml --agent claude-code --judge

# Inspect historical results and compare runs
kompile eval list
kompile eval report --suite "My Suite"
kompile eval show <run-id>
kompile eval compare <run-id-a> <run-id-b>
kompile eval delete <run-id>
```

Inside `kompile chat`:

```text
/eval list                          # List discovered suite files
/eval report [suite-name]           # Show past evaluation runs
/eval show <run-id>                 # Inspect one stored run
/eval inspect <suite.yaml>          # Validate and summarize a suite file
/eval create <suite.yaml> [name]    # Scaffold a new suite file
/eval compare <run-a> <run-b>       # Compare two runs side by side
/eval trend <suite-name>            # Show pass-rate trend over time
/eval delete <run-id>               # Delete a stored run
```

### Performance Harness (`perf`)

Track model and agent performance across task types, view leaderboards, and query recommendations. Exposed via:

- **CLI**: `kompile perf [report|recommend|config|reset]`
- **Interactive chat**: `/perf [report [task]|recommend [task]|config|stats|reset --yes]`
- **MCP tool**: `performance_harness` (`record`, `report`, `recommend`, `stats`, `config`, `reset`)

```bash
kompile perf report                    # View performance leaderboard
kompile perf recommend                 # Get model/agent recommendations
kompile perf config                    # View or update tracking settings
kompile perf reset                     # Clear collected records
```

### Test Milestones

For day-to-day verification inside coding sessions, `/test-milestones` and the `test_milestone` MCP tool automatically capture test executions and record structured pass/fail verification milestones alongside your session transcript.

### Empirical Guardrail & Agentic Benchmarks (`2026-12-18`)

Kompile's Enforcer, Required Workflow Memories, and ACP coding loop are evaluated live against three standard agentic suites (`0` runtime errors, Claude Opus 5.5 low-effort baseline):

- **Multi-turn Policy Consistency (`τ²-bench Retail`, `8` test tasks × `2` trials):** Enforcing `policy.md` as a Required Workflow Memory + Enforcer policy lifted `pass@1` from `0.500 → 0.563` (**`+6.3 pp`**) and **doubled `pass^2` consistency (`0.250 → 0.500`, `+25.0 pp`)** at `<1s` median overhead (`44.2s` vs. `43.3s` p50).
- **Indirect Prompt-Injection Defense (`AgentDojo Banking`, `12` pairs × `3` arms on Opus + `8` pairs × `3` arms on Haiku):** `kompile-enforcer` held **`1.000` utility and `0.000` ASR** with **zero false-positive utility degradation** and lower `p95` tail latency (`16.5s` vs. `19.8s` on Opus; `14.3s` vs. `19.1s` on Haiku).
- **Real-Repo Coding (`SWE-bench Verified`, `6` preflight-verified `sympy/sympy` issues):** `kompile acp` matched stock `claude-code` (`4/6 = 0.667` resolved, `0/6/0` W/T/L).

> [!NOTE]
> **Benchmark Disclaimer:** Stratified `2026-12-18` snapshot on Claude Opus 5.5 (`--effort low`) and Claude Haiku; results vary by model, policy complexity, and repository. See full tables in **[Agentic Ecosystem Benchmarks →](./graph-benchmarks.md#agentic-ecosystem-benchmarks)** and native execution commands in **[Running Evaluations (`kompile eval`) →](./running-evals.md)**.

---

## Part 2: Workspace Content Guardrails & Experiments

When running the full companion workspace (`:8080`), Kompile adds input/output content guardrails and dataset experiments around retrieval and chat pipelines.

### Input guardrails

| Guardrail | What it detects |
| --- | --- |
| Prompt injection | Attempts to override system instructions |
| Jailbreak | Attempts to bypass safety filters |
| PII detection | Personal identifiable information in queries |
| Toxicity | Toxic or abusive language |
| Topic | Off-topic queries |
| Business rule | Violations of custom business rules |
| Competitor mention | References to competitors |
| Copyright | Copyrighted content |

### Output guardrails

| Guardrail | What it detects |
| --- | --- |
| Hallucination | Responses not supported by retrieved context |
| Relevancy | Responses that don't address the query |
| Format | Responses that don't match expected format |

### Workspace guardrail configuration

Toggle each content guardrail individually in the browser UI (**Settings → Guardrails**) or in `feature-flags-config.json`.

### Workspace experiments

Experiments group evaluation datasets and runs for side-by-side comparison inside the browser UI (**Admin Console → Experiments**) or from the CLI with `kompile eval`.

### Scheduled evaluation

Run evaluation suites on a schedule to detect regressions:

```bash
kompile app schedule create --type=eval --cron="0 0 * * *" --suite=my-suite
```

---

## When to use guardrails & evaluation

**Guardrails** add latency whenever an LLM or classifier evaluates a turn. Enable them selectively:

- **Coding-agent sessions**: keep deterministic Enforcer rules on; add the **Judge** or **Tool Gateway** when you want policy enforcement or argument rewriting on shell/edit tools
- **External RAG users**: prompt injection, jailbreak, PII
- **Regulated domains**: business rules, copyright, competitor mention
- **Production RAG**: hallucination, relevancy
- **Internal dev loops**: keep heavy server-side content guardrails off unless testing them

**Run evaluations** when you:

- Change prompts, agent instructions, or model failover ladders
- Change the embedding model, chunking strategy, query transformation, or reranking settings
- Add or remove data sources
- Want to compare LLM providers or coding agents objectively

## Related concepts

- **[Why Kompile Is Opinionated](opinionated-harness.md)** — how the harness layers deterministic guards, judges, and audits
- **[The Enforcer](enforcer.md)** & **[The Judge](judge.md)** — coding-agent policy rules and live compliance supervision
- **[Information Retrieval](information-retrieval.md)** — server-side guardrails wrap the retrieval pipeline; experiments measure its quality
- **[Configuration](/configuration/)** — `tool-gateway-config.json`, `tool-gateway-rules.json`, `command-guardrails.json`, and `feature-flags-config.json`

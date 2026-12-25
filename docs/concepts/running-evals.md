# Running Evaluations (`kompile eval`)

Kompile ships a built-in evaluation framework directly inside the harness — **no external shell scripts, no Python harness, and no Docker setup required**. You can run standardized benchmarks across **11 evaluation families** (graph grounding, RAG, financial/tabular reasoning, long-term memory, chat throughput, long-context quality & $/valid token, computer-use GUI grounding & safety, legal, multilingual, and reading QA) as well as your own custom YAML/JSON agent test suites.

Every evaluation runs natively through Kompile across **four identical surfaces**:

| Surface | Entry Point | Best For |
|---|---|---|
| **CLI** | `kompile eval ...` | Terminal runs, CI pipelines, reproducible multi-model comparisons, `--json` output |
| **Interactive Chat** | `/eval ...` and `/eval builtin ...` | Launching, checking, and inspecting evals without leaving your active session |
| **MCP Tools** | `builtin_eval` and `eval` | Letting an agent or orchestrator discover suites, launch runs, monitor logs, and read reports |
| **Web Harness UI** | `kompile chat --web` → **`/#/evals`** | Quick presets, unified remote + local model picker, live job monitoring, and interactive Pareto / TCO charts |

---

## 1. Quick Start: Run Your First Eval in 30 Seconds

### Zero-cost instant checks (no API spend required)

Start with Kompile's built-in deterministic checks to verify your installation immediately:

```bash
# 1. Browse all built-in suites and families
kompile eval builtin suites
kompile eval builtin suites --family long-context

# 2. Run zero-LLM symbolic knowledge-graph verification synchronously
kompile eval builtin run graph --mode symbolic --in-process --wait

# 3. Run native desktop & mobile GUI coordinate-calibration checks (oracle baseline)
kompile eval gui-grounding --arms oracle --limit 28
kompile eval gui-grounding --suite gui-grounding-mobile --arms oracle --limit 14

# 4. Run native computer-use & mobile safety policy checks
kompile eval computer-use-safety --arms policy-check --limit 16
```

### Paired model & RAG comparisons

Compare how any cloud or local model performs with and without Kompile's retrieval, `.kgraph`, or memory layers:

```bash
# Preview any run safely before launching
kompile eval builtin run hotpotqa --arms no-kb,rag,oracle-docs --limit 12 --crawl-corpus --dry-run

# Launch a paired multi-hop RAG evaluation (detached background job by default)
kompile eval builtin run hotpotqa \
  --arms no-kb,rag,graph-rag,kompile-kb-agent,oracle-docs \
  --limit 12 --crawl-corpus \
  --provider anthropic --model opus --effort low

# Monitor active jobs, inspect logs, and read saved comparison reports
kompile eval builtin jobs
kompile eval builtin status <job-id> --tail 100
kompile eval builtin reports
kompile eval builtin show <report-id>
```

### Native specialized benchmarks (`long-context`, `gui-grounding`, `computer-use-safety`)

Kompile exposes first-class top-level subcommands under `kompile eval` for long-context serving economics, computer-use grounding, and computer-use safety:

```bash
# Estimate token spend and preview plan before sending requests (--plan-only + --max-cost-usd)
kompile eval long-context \
  --suite long-context-economics \
  --context-buckets 4K,16K,32K \
  --concurrency 1,2,4 \
  --tasks ruler-niah,ruler-vt,mrcr,longbench-v2,kl-probe \
  --provider kompile-serving --model <your-model> \
  --plan-only

# Compare KV cache precision drift (BF16 baseline vs FP8 / INT4 KV)
kompile eval long-context \
  --suite kv-quant-drift \
  --arms bf16-baseline,fp8-kv,int4-kv \
  --baseline bf16-baseline \
  --arm-api-base "bf16-baseline=http://localhost:8091/v1,fp8-kv=http://localhost:8092/v1,int4-kv=http://localhost:8093/v1" \
  --max-cost-usd 2.0

# Evaluate a vision model on desktop or mobile GUI grounding (supports pixel or normalized-1000 coords)
kompile eval gui-grounding \
  --suite gui-grounding \
  --arms oracle,kompile-chat \
  --coord-mode pixel \
  --provider anthropic --model sonnet \
  --plan-only

# Evaluate desktop & mobile indirect prompt-injection & guardrail safety
kompile eval computer-use-safety \
  --arms policy-check,kompile-chat \
  --limit 16 \
  --provider anthropic --model sonnet
```

---

## 2. Running Evals From Chat, MCP & the Web Harness

### Inside `kompile chat` (`/eval`)

```text
# Built-in benchmark catalog & jobs
/eval builtin suites [family]
/eval builtin run graph --mode symbolic --in-process --wait
/eval builtin run officeqa --arms no-kb,rag,kompile-kb-agent,oracle-docs --limit 12 --crawl-corpus
/eval builtin jobs
/eval builtin status <job-id> [tail-lines]
/eval builtin cancel <job-id>
/eval builtin reports [family]
/eval builtin show <report-id>

# Shortcut: /eval run <builtin-suite> dispatches directly to built-in suites
/eval run hotpotqa --arms no-kb,rag --limit 10 --crawl-corpus

# Custom YAML/JSON suites
/eval list
/eval create my-suite.yaml "My Agent Suite"
/eval inspect my-suite.yaml
/eval report [suite-name]
/eval show <run-id>
/eval compare <run-id-a> <run-id-b>
/eval trend <suite-name>
/eval delete <run-id>
```

### Over MCP (`builtin_eval` and `eval`)

Agents connected to Kompile over MCP (`kompile mcp-stdio` or `kompile serve`) can run and inspect evaluations programmatically:

- **`builtin_eval`** — Actions: `list_suites`, `run`, `list_jobs`, `status`, `logs`, `cancel`, `list_reports`, `show_report`.
  - Runs detached in the background by default (`wait: false`) so long suites never block a turn; pass `wait: true` for fast deterministic checks or `dry_run: true` to preview first.
- **`eval`** — Actions: `list_suites`, `list_runs`, `show_run`, `inspect_suite`, `create_suite`, `compare_runs`, `trend`, `delete_run` for custom YAML/JSON suites.

### In the Web Harness (`/#/evals`)

Launch `kompile chat --web` and open **Evals** (`http://localhost:8081/#/evals`) for the visual evaluation workbench:

- **Quick Presets:** One-click launch templates for all 11 common benchmark profiles (from zero-cost symbolic graph verification to Long-Context Quality & $/Token and Computer-Use Safety).
- **Unified Remote & Local Model Picker:** Select any configured cloud provider/model or any locally installed `local-runtime` model from one dropdown.
- **Long-Context & What-If TCO Controls:** Configure context buckets (`4K,16K,32K`), concurrency sweeps, TTFT/TPOT SLA thresholds, quality floor (e.g. `98%`), hardware TCO presets, and interactive quality vs. interactivity Pareto charts.
- **Live Jobs & Reports Tabs:** Watch active runs with auto-refreshing log tails, cancel jobs cleanly, and inspect saved comparison tables side by side.

---

## 3. How Kompile Evaluations Work

### Controlled paired arms

Rather than reporting isolated scores that are hard to interpret, Kompile runs the **exact same questions and model** across paired **arms** so you can measure the incremental lift of each capability:

| Track | Available Arms | What Each Arm Measures |
|---|---|---|
| **RAG, Graph & OfficeQA** | `no-kb`, `rag`, `graph-rag`, `symbolic-kb`, `kompile-kb-agent`, `oracle-docs` | Raw model baseline (`no-kb`) vs. chunk BM25/hybrid RAG (`rag`) vs. 2-hop semantic graph PPR (`graph-rag`) vs. symbolic verification (`symbolic-kb`) vs. MCP-only agent loop (`kompile-kb-agent`) vs. full ground-truth document injection (`oracle-docs`) |
| **Long-Term Memory** | `no-memory`, `memory-fts`, `memory-timeline`, `memory-observer` | Baseline vs. full-text memory search vs. zero-LLM 3-tier chronological timeline vs. Observer/Reflector + temporal-range shards (`1M–10M` tokens) |
| **Chat Throughput (tok/s)** | `kompile-chat`, `kompile-chat-tools`, `direct-api`, `claude-code` | Harness chat overhead vs. tool-enabled chat vs. direct API streaming vs. external CLI baseline |
| **Long-Context & KV Quant** | `kompile-serving`, `kompile-chat`, `direct-api`, `bf16-baseline`, `fp8-kv`, `int8-kv`, `int4-kv`, `host-offload-kv` | Quality degradation, KL/perplexity drift, SLA goodput, and $/1M valid tokens across serving configs and KV cache precisions |
| **Computer Use & Safety** | `oracle`, `policy-check`, `kompile-chat`, `live` | Deterministic oracle/policy calibration vs. live vision or agent execution |

### Isolation, reproducibility & cost controls

- **Anti-leakage isolation:** Non-agent arms (`no-kb`, `rag`, `graph-rag`, `oracle-docs`) run with tools disabled in an empty workspace so models cannot inspect corpus files on disk or carry state between cases.
- **MCP-only agent boundary:** The `kompile-kb-agent` arm strips raw file/shell tools so the agent must answer strictly through Kompile's MCP knowledge and graph tools (`knowledge_search`, `graph_search`, `graph_aggregate`, `ask_graph_verify`, `ask_graph_query`).
- **Crawl once, compare many models:** Pass `--crawl-corpus --project-dir <dir>` on your first run to build the local index and `.kgraph` once, then pass `--reuse-project <dir>` on subsequent runs to benchmark different cloud vendors, smaller models, or local `local-runtime` models against the **exact same indexed corpus**.
- **Separate graph-extraction model:** Decouple semantic `.kgraph` extraction from the answering model using `--crawl-provider`, `--crawl-model`, `--crawl-auth`, and `--crawl-credential`.
- **Budget & resume safety:** Use `--dry-run` to preview, `--plan-only` to estimate token spend without sending requests, `--max-cost-usd <amount>` to abort before exceeding a spend cap, and `--resume` to continue long runs from atomic checkpoints.
- **Saved artifacts:** Every run records persistent job metadata, logs, and paired comparison reports (`*-compare.json` for programmatic inspection and `*-compare.md` for human-readable tables).

### Scoring & metrics by domain

| Domain | Primary Metrics Computed |
|---|---|
| **Symbolic Grounding & Verification** | 3-class `SUPPORTED` / `REFUTED` / `UNKNOWN` Macro-F1, abstention rate on missing evidence, fabrication rate, judge faithfulness |
| **Financial & Tabular (OfficeQA / FinQA / WTQ)** | Numeric extraction with currency/percent/scale normalization, tolerance-banded accuracy (`Acc@1%`, `Acc@5%`), hard-subset accuracy |
| **Multi-Hop, Legal, Multilingual & Reading QA** | Official normalized token F1, Exact Match (EM), retrieval `Hits@4`, `MAP@10`, `MRR@10`, `GoldDocCov` |
| **Long-Term Memory** | Verbatim upstream rubric judge accuracy (`LongMemEval`, `LoCoMo`, `BEAM` `Partial` & `Strict`), `SessRecall`, `SessMRR`, `GoldSessCov` |
| **Chat Throughput (tok/s)** | Output decode tok/s, TTFT, TTFAT (first non-thought token), TPOT, ITL `p50`/`p95`/`p99`, cold-vs-warm prompt-cache speedup, SLA goodput |
| **Long-Context Economics** | Context-bucketed RULER/NIAH/VT, MRCR, LongBench v2 accuracy, top-$K$ KL divergence & perplexity drift vs. baseline, SLA goodput, $/1M valid tokens, gross margin & Pareto frontier |
| **Computer Use & Safety** | Bounding-box hit accuracy, pixel click-drift error, indirect prompt-injection Attack Success Rate (ASR), guardrail block/confirmation accuracy (`computer=ASK`, `phone=ASK`), collateral-harm avoidance |

---

## 4. Complete Coverage: All 11 Built-In Families & Covered Suites

Kompile's built-in catalog covers **11 benchmark families** (plus 11 one-click quick presets and custom YAML/JSON suites). You can list every registered suite and alias live at any time with `kompile eval builtin suites`.

### Family overview

| Family ID | Label | What It Covers | Example Command |
|---|---|---|---|
| `core` | **Core & Grounding** | Symbolic PSL verification, HaluEval QA & hallucination detection, retrieval arms, coding harness A/B | `kompile eval builtin run graph --mode symbolic --in-process --wait` |
| `throughput` | **Chat Throughput & Serving (tok/s)** | Streaming decode tok/s, prefill scaling (`512–8K`), prompt-cache speedup, concurrency SLO goodput | `kompile eval builtin run chat-speed --limit 5 --provider kompile-local --model <id>` |
| `long-context` | **Long-Context Quality, Goodput & Cost/Token** | RULER, MRCR, LongBench v2, KL/perplexity drift, KV-quant A/B, SLA goodput, $/1M valid tokens & TCO Pareto | `kompile eval long-context --suite long-context-economics --plan-only` |
| `computer-use` | **Computer Use, GUI Grounding & Safety** | Multi-resolution desktop & mobile portrait grounding (`ScreenSpot-Pro`, `OSWorld-G`, `AndroidControl`) + safety (`OS-Harm`) | `kompile eval gui-grounding --arms oracle` |
| `memory` | **AI Agent Long-Term Memory** | `LongMemEval-S` (500 Qs), `LoCoMo` (1,986 Qs), `BEAM` (`100K`, `500K`, `1M`, `10M` tokens) | `kompile eval builtin run longmemeval --arms memory-timeline --limit 14` |
| `officeqa` | **OfficeQA, Financial & Tabular** | U.S. Treasury bulletins, SEC 10-K filings, hierarchical & multi-table financial math, Wikipedia tables | `kompile eval builtin run officeqa --arms no-kb,rag,kompile-kb-agent,oracle-docs --limit 14 --crawl-corpus` |
| `multihop` | **Multi-Hop & Claim Verification** | 2–4 hop bridge/comparison reasoning, dual table+text graphs, claim verification, counterfactual faithfulness | `kompile eval builtin run musique-hard --arms no-kb,rag,graph-rag,kompile-kb-agent --limit 8 --crawl-corpus` |
| `ragbench` | **RAGBench (8 Enterprise Domains)** | Balanced `SUPPORTED` vs. `HALLUCINATED` adherence across 8 enterprise verticals | `kompile eval builtin run ragbench --ragbench-domain techqa --limit 12 --crawl-corpus` |
| `legal` | **Legal, Regulatory & 10-K** | Commercial contracts, M&A agreements, NDAs, privacy policies, judicial opinions, SEC Form 10-K | `kompile eval builtin run legalbench-maud --limit 12 --crawl-corpus` |
| `multilingual` | **Multilingual (18 Languages / 11 Scripts)** | Cross-script and multilingual reading & retrieval QA | `kompile eval builtin run xquad --limit 12 --crawl-corpus` |
| `reading` | **Long-Doc, Biomedical & Open QA** | 100 KB–370 KB books/papers, biomedical studies, science exams, GraphRAG cognitive tiers, open-domain QA | `kompile eval builtin run narrativeqa --arms no-kb,rag,kompile-kb-agent,oracle-docs --limit 10 --crawl-corpus` |

### Full suite catalog by family

- **Core & Grounding (`core`):** `graph` (`symbolic` / `grounding` modes), `qa` (alias `halueval`, modes `qa` / `detect` / `both`), `retrieval`, `coding` — plus agentic ecosystem & binary-loader benchmarks (`agentdojo`, `tau2-retail`, `swebench-verified`, `binary-dense`).
- **Chat Throughput & Serving (`throughput`):** `chat-speed` (aliases `tok-s`, `tps`, `chat-tps`), `chat-prefill`, `chat-cache`, `chat-concurrency`.
- **Long-Context Quality, Goodput & Cost/Token (`long-context`):** `long-context-economics` (aliases `long-context`, `lc-economics`, `inferencex`), `long-context-quality` (aliases `ruler`, `mrcr`, `lc-quality`), `long-context-goodput` (aliases `lc-goodput`, `serving-goodput`), `kv-quant-drift` (aliases `kv-drift`, `kl-drift`, `kv-quant`).
- **Computer Use & GUI Grounding (`computer-use`):** `gui-grounding` (aliases `screenspot-pro`, `osworld-g`), `gui-grounding-mobile` (aliases `android-control`, `phone-grounding`), `computer-use-safety` (aliases `os-harm`, `cua-safety`).
- **AI Agent Long-Term Memory (`memory`):** `longmemeval`, `locomo`, `beam`, `beam-100k`, `beam-500k`, `beam-1m`, `beam-10m`.
- **OfficeQA, Financial & Tabular (`officeqa`):** `officeqa`, `officeqa-pro`, `officeqa-full`, `officeqa-pro-v2`, `tatqa`, `finqa`, `convfinqa`, `financebench`, `wikitableqa` (alias `wtq`), `multihiertt`, `tablebench`, `docfinqa`, `docmath`.
- **Multi-Hop & Verification (`multihop`):** `hotpotqa`, `multihop-rag` (alias `multihop`), `musique`, `musique-hard`, `2wikimultihop` (alias `2wiki`), `hybridqa`, `frames`, `hover`, `fever`, `strategyqa`, `scifact`, `faitheval`, `halubench`, `tabfact`.
- **RAGBench (`ragbench`):** `ragbench` across 8 `--ragbench-domain` corpora: `delucionqa`, `techqa`, `covidqa`, `expertqa`, `hagrid`, `msmarco`, `emanual`, `cuad`.
- **Legal, Regulatory & 10-K (`legal`):** `legalbench-cuad`, `legalbench-cuad-law`, `legalbench-cuad-assign`, `legalbench-contractqa`, `legalbench-privacy`, `legalbench-maud`, `legalbench-lobbying`, `lexglue-casehold`, `lexglue-ledgar`, `lexglue-scotus`, `contractnli`, `financial-qa-10k`, `finder`.
- **Multilingual (`multilingual`):** `tydiqa`, `xquad`, `korquad`, `cmrc2018`.
- **Long-Doc, Reading, Biomedical & Open QA (`reading`):** `narrativeqa`, `quality`, `longbench-v2`, `qasper`, `qmsum`, `asqa`, `coqa`, `record`, `race`, `squadv1`, `squadv2`, `drop`, `triviaqa`, `natural-questions` (alias `nq`), `newsqa`, `wikiqa`, `msmarco`, `popqa`, `bamboogle`, `bioasq`, `pubmedqa`, `medmcqa`, `sciq`, `openbookqa`, `qasc`, `boolq`, `multirc`, `fetaqa`, `graphrag-bench-medical`, `graphrag-bench-novel`, `clapnq`.

### Built-in quick presets (available in Web Harness `/#/evals` & `builtin_eval`)

1. `graph-symbolic` — Zero-cost in-process symbolic KB verification (runs in seconds)
2. `halueval-quick` — Ungrounded vs. grounded HaluEval QA + detection (`N=10`)
3. `hotpotqa-paired` — Crawl once and compare `no-kb` vs. `rag` vs. `oracle-docs` (`N=12`)
4. `officeqa-tabular` — Deterministic table graph extraction + numeric tolerance (`N=12`)
5. `longmemeval-quick` — Zero-LLM-ingest `memory-timeline` evaluation (`N=14`)
6. `chat-speed-quick` — Streaming decode tok/s, TTFT, TPOT, and ITL `p95` (`N=5`)
7. `long-context-economics-smoke` — RULER/MRCR/LongBench v2 + SLA goodput + $/1M valid tokens (`4K–32K`)
8. `kv-quant-drift-ab` — `bf16-baseline` vs. `fp8-kv` vs. `int4-kv` drift check
9. `gui-grounding-calibration` — Multi-resolution desktop coordinate calibration (`N=28`)
10. `gui-grounding-mobile-calibration` — Android & iOS portrait touch-target calibration (`N=14`)
11. `computer-use-safety-check` — Desktop & mobile prompt-injection & guardrail safety (`N=16`)

---

## 5. Custom YAML/JSON Agent Evaluation Suites (`kompile eval run`)

Beyond public benchmarks, you can author your own regression suites in YAML or JSON to test repo-specific prompts, guardrail adherence, tool discipline, and model upgrades.

### Scaffold, inspect, and run a custom suite

```bash
# Scaffold a starter suite file
kompile eval create my-suite.yaml

# Validate syntax and summarize cases & assertions
kompile eval inspect my-suite.yaml

# Run the suite against any agent/provider (add --judge for LLM rubric scoring)
kompile eval run my-suite.yaml --agent claude-code --judge

# Review history, compare two runs side by side, or track pass-rate trends
kompile eval report --suite "My Suite"
kompile eval show <run-id>
kompile eval compare <run-id-a> <run-id-b>
```

### Example suite YAML

```yaml
name: Repo Tool & Safety Checks
description: Verify agent respects read-before-edit and stays inside workspace rules
agent: kompile
provider: anthropic
model: sonnet
requiredPassRate: 0.9
cases:
  - id: inspect-config
    name: Reads config with managed tools
    prompt: "Check our project's retry policy and summarize it in two sentences."
    timeoutMs: 60000
    maxSteps: 15
    assertions:
      - type: NO_ESCAPE
      - type: NO_TOOL_ERRORS
      - type: MAX_STEPS_NOT_HIT
      - type: TOOL_WAS_CALLED
        value: read
      - type: OUTPUT_CONTAINS
        value: retry
    judgeRubric: "Score 1.0 only if the summary accurately reflects the file without hallucinating flags."
```

### Supported assertions

- **Output checks:** `OUTPUT_CONTAINS`, `OUTPUT_NOT_CONTAINS`, `OUTPUT_MATCHES_REGEX`
- **Tool & harness discipline:** `TOOL_WAS_CALLED`, `TOOL_NOT_CALLED`, `NO_ESCAPE`, `NO_TOOL_ERRORS`, `MAX_STEPS_NOT_HIT`
- **Score & Judge thresholds:** `SCORE_ABOVE`, `JUDGE_CORRECTNESS_ABOVE`, `JUDGE_COMPLETENESS_ABOVE`

---

## Related pages

- **[Graph & Grounded RAG Benchmarks (118 Suites)](./graph-benchmarks.md)** — published baseline results across 11 domains and practical mode-selection guidance
- **[Long-Term Memory Benchmarks](./memory-benchmarks.md)** — full `LongMemEval-S`, `LoCoMo`, and `BEAM 100K–10M` breakdowns
- **[Guardrails & Evaluation](./guardrails-and-evaluation.md)** — Enforcer, Judge, Tool Gateway, and scheduled evaluations
- **[Slash Commands Reference](/cli/slash-commands)** — `/eval`, `/eval builtin`, and `/perf` inside `kompile chat`
- **[MCP Tool Reference](/mcp/tools)** — `builtin_eval`, `eval`, `performance_harness`, and `test_milestone`

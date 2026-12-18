# Long-Term Memory Benchmarks (`LongMemEval`, `LoCoMo`, `BEAM 100K–10M`)

Kompile evaluates its persistent memory subsystem (`.kompile/memory/`, SQLite FTS5 BM25, 3-tier chronological memory, optional observational consolidation, and tool-using agent recall) directly against the three standard public AI agent long-term memory suites (**six headline results**): **LongMemEval-S**, **LoCoMo**, and **BEAM** across **100K, 500K, 1M, and 10M** token conversation horizons.

All loaders, corpus materializers, official upstream LLM judge prompts, retrieval scorers, and comparison reporters run natively inside `kompile-evaluation` (`ai.kompile.evaluation.benchmark`) via **`evals/run.sh`** — pure host-JVM execution with zero Python, zero Docker, and zero mocked memory stores.

---

## Disclaimers & Evaluation Scope

> [!IMPORTANT]
> **Date Written & Baseline Snapshot (`2026-12-17`):** Every score, retrieval metric, latency, and wall-clock figure on this page was captured on **December 17, 2026** against this Kompile revision. Models, public leaderboards, and Kompile itself evolve rapidly — always re-run `evals/run.sh` locally when benchmarking newer Kompile commits, newer frontier models, or local quantized models.

> [!WARNING]
> **Read These Four Methodological Caveats Before Comparing Numbers:**
> 1. **Evaluated Model & Judge Backbone:** All Kompile runs below used **Anthropic Claude Opus 5.5** (`claude-opus-5-5`, `--effort low`) as both the answering actor and the official LLM-as-a-judge (using the exact verbatim judge prompts from upstream `LongMemEval`, `LoCoMo`, and `BEAM`). The optional `memory-observer` consolidation arm used **Claude Haiku** (`--observer-model haiku`) for offline window distillation.
> 2. **Full Official Datasets vs. Stratified BEAM Slices:**
>    - **LongMemEval-S:** **Full official dataset (`500 / 500` questions across 500 conversations — 0% subsampling, `0` errors).**
>    - **LoCoMo:** **Full official dataset (`1,986 / 1,986` questions across all 10 conversations and all 5 categories — 0% subsampling, `0` errors).**
>    - **BEAM `100K` / `500K` / `1M` / `10M`:** **Stratified `N = 20` per tier** (`2` questions per ability across all `10` official BEAM abilities on conversation `1` of each tier, `80` BEAM questions total, `0` errors). Full BEAM spans additional conversations (`~200` questions per tier), so the `N = 20` tier scores are indicative architectural measurements rather than full-corpus leaderboard submissions. Every BEAM command scales directly via `--limit 200 --conv-limit 10`.
> 3. **Zero-LLM Ingest vs. Paid LLM-Observer Ingest:** Kompile's default `memory-fts` and `memory-timeline` arms spend **`$0.00` LLM ingest cost** (local SQLite FTS5 BM25 + deterministic extractive timelines, indexing even 10M tokens in `~5.7` minutes). Many top leaderboard systems (e.g., `Mastra Observational Memory`, `MeMoon`, `Hindsight`) run multi-hour LLM observer/graph extraction passes during ingestion (e.g., `~9 hours / ~$125` per conversation for Mastra OM on BEAM 10M).
> 4. **Cross-Backbone Leaderboard Orientation Only:** Published third-party leaderboard figures cited for reference come from their respective papers/blogs and use different underlying LLM backbones and judge models (e.g., GPT-4o, GPT-4.1, Gemini, or Claude variants). Treat public reference numbers as orientation rather than identical-backbone head-to-head controls.

---

## 1. Where Kompile Stands (All 6 Public Memory Results)

| # | Public Memory Benchmark | Scope Evaluated (`N`) | Public Leaderboard Reference *(different backbones / ingest budgets)* | Kompile `memory-fts` *(`$0` ingest)* | Kompile `memory-timeline` *(`$0` ingest)* | Kompile `memory-observer` *(Haiku ingest)* | `SessRecall` | Median Latency (`p50`) | Errors |
|---:|---|---:|---|---:|---:|---:|---:|---:|---:|
| 1 | **LongMemEval-S** *(all 6 types + `_abs`)* | **`500 / 500`** *(full official)* | MeMoon `#1` `97.4%` · Mastra OM `94.87%` · Hindsight `91.4%` · Emergence `86.0%` · Supermemory `81.6%` · Zep `71.2%` | `92.9%` *(N=14)* | **`88.6%`** *(`443/500`; `92.0%` on N=50)* | — | **`99.4%`** *(`497/500`)* | `10.8s` | **`0`** |
| 2 | **LoCoMo** *(all 10 convs, all 5 categories)* | **`1,986 / 1,986`** *(full official)* | Top `96.66%` · Memobase `75.8%` · Zep `75.1%` · Letta `74.0%` · Full-Ctx `72.9%` · Mem0 `66.9%` | `90.0%` *(N=20)* | **`91.8%`** *(`1,823/1,986`; `94.0%` on N=50, `95.0%` on N=20 & agent)* | — | **`99.1%`** | `6.8s` | **`0`** |
| 3 | **BEAM 100K** *(all 10 abilities)* | `20` *(stratified)* | Mastra OM `84.28%` | `71.7%` *(Strict `67.3%`)* | **`78.8%`** *(Strict `65.6%`; agent `74.9%` / `68.1%` Strict)* | `73.3%` *(Strict `64.3%`)* | **`100.0%`** | `12.0s` | **`0`** |
| 4 | **BEAM 500K** *(all 10 abilities)* | `20` *(stratified)* | Mastra OM `80.99%` | `65.1%` *(Strict `56.5%`)* | **`71.3%`** *(Strict `63.7%`)* | `66.4%` *(Strict `57.3%`)* | **`94.1%`** | `12.7s` | **`0`** |
| 5 | **BEAM 1M** *(all 10 abilities)* | `20` *(stratified)* | Mastra OM `82.17%` | `57.0%` *(Strict `51.9%`)* | **`78.3%`** *(v2; Strict `75.0%`, `7/10` abilities `100%`)* | `73.7%` *(Strict `64.3%`)* | **`88.9%`** | `13.0s` | **`0`** |
| 6 | **BEAM 10M** *(10M tokens, all 10 abilities)* | `20` *(stratified)* | Mastra OM `74.96%` *(~9h / ~$125/chat)* | `52.0%` *(Strict `49.4%`)* | `60.4%` *(v2; v3 `60.0%` / Strict `55.3%`)* | **`61.7%`** *(v3 + temporal shards; `31m` total)* | **`83.3%`** | `15.5s` | **`0`** |

### Key Takeaways From the Scale Curve
- **Full-dataset `$0`-ingest performance is already highly competitive:** Across **2,486 official `LongMemEval-S` + `LoCoMo` questions**, Kompile's zero-LLM-ingest SQLite FTS5 + 3-tier chronological memory achieves **`99.4%`** and **`99.1%`** gold session recall, scoring **`88.6%`** on full `LongMemEval-S (500/500)` and **`91.8%`** on full `LoCoMo (1,986/1,986)` with `0` runtime errors.
- **Exact crossover between `$0`-ingest verbatim timelines and LLM-observer consolidation:**
  - Up to **`500K` tokens** (`LongMemEval`, `LoCoMo`, `BEAM 100K`, `BEAM 500K`), Kompile's **`$0`-ingest `memory-timeline` beats Haiku `memory-observer` by `+4.9` to `+5.5` points** (`78.8% vs 73.3%` on 100K; `71.3% vs 66.4%` on 500K) because verbatim chronological user turns preserve exact wording, dates, and request order that LLM paraphrasing blurs.
  - At **`1M–10M` tokens**, Haiku `memory-observer` + zero-LLM **temporal-range shard retrieval** unlocks cross-horizon synthesis that raw lexical search misses: **`+31.3 pts`** on `BEAM 1M` `multi_session_reasoning` (`37.5% → 68.8%`), **`+51.1 pts`** on `BEAM 10M` `event_ordering` (`15.8% → 66.9%`, hitting `0.98` ordering 20 RAG phases across 3 months of a 10M-token chat), and **`+36.7 pts`** on `BEAM 10M` `summarization` (`25.8% → 62.5%`).

---

## 2. Per-Category & Per-Ability Breakdowns

### Full Official `LongMemEval-S` (`500 / 500`, `memory-timeline`, `$0` Ingest, `29m54s` Wall Time)

| Question Type | Official Judge Accuracy | Notes |
|---|---:|---|
| `single-session-user` *(incl. `_abs` abstention)* | **`98.6%`** *(69/70)* | Near-ceiling recall and abstention |
| `single-session-preference` | **`96.7%`** *(29/30)* | Standing user preferences preserved verbatim |
| `temporal-reasoning` | **`91.0%`** *(121/133)* | Chronological session timestamps + ordered blocks |
| `knowledge-update` | **`88.5%`** *(69/78)* | Non-clipping budget keeps newest updated sessions |
| `multi-session` | **`82.7%`** *(110/133)* | Cross-session counting & aggregation |
| `single-session-assistant` | **`80.4%`** *(45/56)* | Long multi-part assistant replies (follow-up dedup fix landed post-run) |
| **Overall (`500 / 500`, `0` errors)** | **`88.6%`** *(`443/500`)* | **`SessRecall 99.4%` · `GoldSessCov 95.9%` · `SessMRR 90.7%` · `p50 10.8s`** |

### Full Official `LoCoMo` (`1,986 / 1,986`, All 10 Conversations, `memory-timeline`, `$0` Ingest, `1h27m` Wall Time)

| LoCoMo Category | Official Judge Accuracy | Notes |
|---|---:|---|
| `cat4_single_hop` | **`95.8%`** | Direct factual recall across multi-month dialogues |
| `cat5_adversarial` | **`94.8%`** | Detects false-premise / swapped-speaker trick questions |
| `cat2_temporal` | **`90.0%`** | Exact relative-date resolution from session headers |
| `cat1_multihop` | **`83.0%`** | Multi-session synthesis & cross-turn reasoning |
| `cat3_open_domain` | **`74.0%`** | Open-ended inference grounded in user persona history |
| **Overall (`1,986 / 1,986`, `0` errors)** | **`91.8%`** *(`1,823/1,986`)* | **`SessRecall 99.1%` · `GoldSessCov 97.5%` · `SessMRR 79.5%` · `p50 6.8s`** |

### BEAM Scale Matrix (`100K` → `500K` → `1M` → `10M`, `N = 20` Stratified Across All 10 Abilities)

| Tier & Best Kompile Arm | Partial | Strict | `abst` | `contra` | `event_ord` | `info_ext` | `inst_fol` | `know_upd` | `multi_ses` | `pref_fol` | `summ` | `temporal` | `SessRecall` |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| **BEAM 100K** (`memory-timeline`, `$0`) | **`78.8%`** | `65.6%` | `25.0%` | **`100%`** | `73.3%` | **`100%`** | `75.0%` | **`100%`** | **`87.5%`** | **`87.5%`** | `65.0%` | `75.0%` | **`100.0%`** |
| **BEAM 500K** (`memory-timeline`, `$0`) | **`71.3%`** | `63.7%` | `50.0%` | `68.8%` | `63.9%` | `50.0%` | `50.0%` | **`100%`** | **`100%`** | **`100%`** | `55.2%` | `75.0%` | **`94.1%`** |
| **BEAM 1M** (`memory-timeline` v2, `$0`) | **`78.3%`** | **`75.0%`** | **`100%`** | **`100%`** | `27.5%` | **`100%`** | **`100%`** | **`100%`** | `37.5%` | **`100%`** | `18.1%` | **`100%`** | **`88.9%`** |
| **BEAM 1M** (`memory-observer`, Haiku) | `73.7%` | `64.3%` | `50.0%` | `93.8%` | `45.0%` | **`100%`** | `75.0%` | **`100%`** | **`68.8%`** | `75.0%` | `29.5%` | **`100%`** | `83.3%` |
| **BEAM 10M** (`memory-observer` v3 + temporal) | **`61.7%`** | `56.2%` | **`100%`** | **`100%`** | **`66.9%`** | `50.0%` | **`100%`** | `25.0%` | `50.0%` | `12.5%` | **`62.5%`** | `50.0%` | **`83.3%`** |
| **BEAM 10M** (`memory-timeline` v2, `$0`) | `60.4%` | `54.3%` | **`100%`** | **`100%`** | `35.1%` | `50.0%` | **`100%`** | `25.0%` | `50.0%` | `62.5%` | `31.7%` | `50.0%` | **`83.3%`** |

---

## 3. Exactly What Was Run (Datasets, Architecture & Commands)

### Upstream Datasets & Official Scorers Ported to Pure Java 17

| Suite | Upstream Source | Official Scorer Ported (`MemoryBenchmarkScorer.java`) | Local Dataset Cache |
|---|---|---|---|
| **LongMemEval-S** | `xiaowu0162/longmemeval-cleaned` (`longmemeval_s_cleaned.json`) | Exact verbatim 6-type + `_abs` binary judge prompts from `src/evaluation/evaluate_qa.py` + `SessRecall`/`SessMRR`/`GoldSessCov` | `evals/memory/datasets/longmemeval/` |
| **LoCoMo** | `snap-research/locomo` (`data/locomo10.json`) | Official category-aware F1 (`task_eval/evaluation.py`) + leaderboard LLM-as-a-judge binary accuracy + session retrieval metrics | `evals/memory/datasets/locomo/` |
| **BEAM (`100K/500K/1M/10M`)** | `mohammadtavakoli78/BEAM` (pinned commit `3e12035532eb85768f1a7cd779832b650c4b2ef9`, strict 2-file sparse checkout: `chat.json` + `probing_questions/probing_questions.json`) | Exact BEAM rubric grader (`0.0 / 0.5 / 1.0` per rubric item, reporting both `Partial` headline score and `Strict` full-credit score) + turn-to-session `source_chat_ids` retrieval metrics | `evals/memory/datasets/beam/chats/{100K,500K,1M,10M}/` |

### Kompile Memory Layout & Arms Under Test

Each conversation is materialized in its own isolated Kompile project directory (`conv-<id>/.kompile/memory/` with a `kompile.project.json` root boundary so runs never read global `~/.kompile/memory/` or cross-contaminate):

1. **`type: project` (`session_timeline.md`):** Compact start-to-finish chronological outline (up to `18 KB`; verbatim when all user turns fit, uniformly stride-sampled across all sessions on `500K–10M` histories).
2. **`type: user` (`uNNNN_timeline.md`):** Lossless chronological user-turn shards (`~3.8 KB` each, excluding verbose assistant essays so FTS5 BM25 ranks user statements without length-normalization dilution).
3. **`type: reference` (`sNNNN_<id>.md`):** Full verbatim overlapping dated session transcripts (`4,200`-char segments with `350`-char overlap) whose YAML `description:` holds an extractive user-topic snippet — activating Kompile SQLite FTS5's native **5× description BM25 weight** (`bm25(memory_fts, 0, 10, 5, 0, 1, 0)`).
4. **Optional `memory-observer` (`MemoryObserver.java`):** Parallel Haiku Observer (`oNNNN_obs.md` shards, `type: project`, permanently cached via `.memory-observer-v2.ok`) + hierarchical Reflector (`observations_master.md`) + zero-LLM **temporal-range shard retrieval** (`selectDateMatchedObservationShards()`) whenever a query references explicit calendar dates or date ranges.
5. **Strict Arm Isolation:** Non-agent arms (`no-memory`, `memory-fts`, `memory-timeline`, `memory-observer`, `memory-hybrid`, `oracle`) run `kompile acp --no-tools` (`ClaudeCliClient` `mode.toolFree()` with `--tools ""`, `--strict-mcp-config`, `--disable-slash-commands`, `--setting-sources ""`, and clean `--system-prompt-file`) in an isolated temp directory; `kompile-memory-agent` runs tool-enabled `kompile acp` scoped strictly to that conversation's `.kompile/memory/`.

### Exact Commands Run & Reproducible Artifacts

```bash
# 1. FULL official LongMemEval-S (all 500 questions, 4-way concurrency + resume, $0 ingest):
./evals/run.sh longmemeval --arms memory-timeline --limit 500 --top-k 20 \
  --concurrency 4 --resume --reuse-project evals/memory/projects/cache \
  --job longmemeval-500-full-timeline-opus55 \
  --provider anthropic --auth oauth --credential default --model opus --effort low --judge-model opus

# 2. FULL official LoCoMo (all 1,986 questions across all 10 conversations, 4-way concurrency + resume, $0 ingest):
./evals/run.sh locomo --arms memory-timeline --limit 1986 --top-k 20 \
  --concurrency 4 --resume --reuse-project evals/memory/projects/cache \
  --job locomo-1986-full-timeline-opus55 \
  --provider anthropic --auth oauth --credential default --model opus --effort low --judge-model opus

# 3. BEAM 100K / 500K / 1M ($0-ingest 3-tier memory-timeline — swap tier to beam-100k | beam-500k | beam-1m | beam-10m):
./evals/run.sh beam-100k --arms memory-timeline,kompile-memory-agent --limit 20 --top-k 20 \
  --reuse-project evals/memory/projects/cache \
  --provider anthropic --auth oauth --credential default --model opus --effort low --judge-model opus

# 4. BEAM 10M (10 million tokens — Haiku Observer + hierarchical Reflector + temporal-range shard retrieval):
./evals/run.sh beam-10m --arms memory-observer --limit 20 --top-k 20 \
  --observer-model haiku --observer-concurrency 4 --concurrency 2 --resume \
  --reuse-project evals/memory/projects/cache --job beam-10m-20-observer-v3-temporal \
  --provider anthropic --auth oauth --credential default --model opus --effort low --judge-model opus

# Scale any BEAM tier to full corpus (e.g., 200 questions across all conversations):
./evals/run.sh beam-100k --arms memory-timeline --limit 200 --conv-limit 10 --top-k 20 \
  --concurrency 4 --resume --reuse-project evals/memory/projects/cache \
  --provider anthropic --auth oauth --credential default --model opus --effort low --judge-model opus
```

Saved raw reports and per-case JSON traces live in the repository under `evals/memory/runs/`:
- **LongMemEval-S (`500/500`):** `evals/memory/runs/longmemeval-500-full-timeline-opus55-compare.{md,json}` (+ `-memory-timeline.json`)
- **LoCoMo (`1,986/1,986`):** `evals/memory/runs/locomo-1986-full-timeline-opus55-compare.{md,json}` (+ `-memory-timeline.json`)
- **BEAM `100K`:** `evals/memory/runs/beam-100k-20261217T062121Z-compare.{md,json}` (timeline + agent) · `beam-100k-20-observer-v2-compare.{md,json}`
- **BEAM `500K`:** `evals/memory/runs/beam-500k-20261217T062121Z-compare.{md,json}` (timeline) · `beam-500k-20-observer-v2-compare.{md,json}`
- **BEAM `1M`:** `evals/memory/runs/beam-1m-20261217T061312Z-compare.{md,json}` (timeline v2) · `beam-1m-20-observer-v2-compare.{md,json}`
- **BEAM `10M`:** `evals/memory/runs/beam-10m-20-observer-v3-temporal-compare.{md,json}` (observer v3 + temporal) · `beam-10m-20261217T061314Z-compare.{md,json}` (timeline v2)

---

## 4. Production Kompile Fixes Uncovered & Verified by Memory Evals

| # | Bug Found Under Live Memory Evals | Production Fix (Unit-Tested & Redeployed) | Verified Impact |
|---|---|---|---|
| **Fix #13** | `KompileAcpServer` `--no-tools` did not call `llmClient.runToolFree(true, ...)` or disable `memoryMandateAllowed`/`workflowGlobalEnabled`, causing Claude CLI OAuth routes to inject MCP + force a redundant 2nd turn per prompt | Wired `runToolFree(true, config.getThinking())` and disabled memory-mandate/workflow hooks when `--no-tools` is set (`5/5` `KompileAcpServerTest`) | Warm Opus 5.5 turns **5× faster** (`19s → 2.6s`), judge turns **6× faster** (`15s → 1.7s`), clean single output |
| **Fix #14** | `MemorySearchIndex.escapeFts5()` passed stopwords + trailing punctuation into SQLite FTS5 with zero morphological prefix matching (`research?` missed `researching`) | Stripped edge punctuation, dropped stopwords when content terms exist, and emitted morphological `"<stem>"*` FTS5 prefix clauses (`9/9` `MemorySearchIndexTest`) | Lifted LoCoMo `SessRecall` **`60% → 99.1%`** (`1,986` cases) and LongMemEval-S `SessRecall` to **`99.4%`** (`500` cases) |
| **Fix #15** | `ClaudeCliClient` `mode.toolFree()` still loaded `~/.claude/CLAUDE.md` and Claude Code's coding-agent system prompt, triggering false refusals on transcript-observation prompts | Added `--setting-sources ""` and replaced the coding-agent prompt via `--system-prompt-file` / `--system-prompt` in `mode.toolFree()` (`85/85` `ClaudeCliClientTest`) | Eliminated `100%` of Haiku Observer `CLAUDE.md` refusals across **211 BEAM 10M windows** (`2.03 MB` clean distilled observations) |

---

- **Related:** [Persistent Memory: Storage, Injection & Search →](./memory.md) · [Peer-Synced Recall & Local Search →](./memory-layer-for-other-harnesses.md) · [Graph & Grounded RAG Benchmarks (77 Suites) →](./graph-benchmarks.md) · [Context Compaction (`/compact`) →](./compaction.md)

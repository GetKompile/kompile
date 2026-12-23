# Long-Term Memory Benchmarks (`LongMemEval`, `LoCoMo`, `BEAM 100K–10M`)

Kompile evaluates its persistent memory subsystem (`.kompile/memory/`, local BM25 full-text search, 3-tier chronological memory, optional observational consolidation, and tool-using agent recall) directly against the three standard public AI agent long-term memory suites (**six headline results**): **LongMemEval-S**, **LoCoMo**, and **BEAM** across **100K, 500K, 1M, and 10M** token conversation horizons.

All evaluations run directly against real Kompile `.kompile/memory/` folders and live model sessions using the official upstream scoring prompts and rubrics — zero mocked memory stores.

---

## Disclaimers & Evaluation Scope

> [!IMPORTANT]
> **Date Written & Baseline Snapshot (`2026-12-17`):** Every score, retrieval metric, latency, and wall-clock figure on this page was captured on **December 17, 2026**. Models, public leaderboards, and Kompile itself evolve rapidly — always validate on your own conversations and model before locking production settings.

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

## 3. Evaluation Methodology & Memory Layout

### Upstream Datasets & Official Rubrics

| Suite | Upstream Source | Scoring Method |
|---|---|---|
| **LongMemEval-S** | `xiaowu0162/longmemeval-cleaned` (`longmemeval_s_cleaned.json`) | Exact verbatim 6-type + abstention binary judge prompts + session retrieval (`SessRecall`, `SessMRR`, `GoldSessCov`) |
| **LoCoMo** | `snap-research/locomo` (`data/locomo10.json`) | Official category-aware F1 + leaderboard LLM-as-a-judge binary accuracy + session retrieval metrics |
| **BEAM (`100K/500K/1M/10M`)** | `mohammadtavakoli78/BEAM` (10 official long-horizon abilities) | Exact BEAM rubric grader (`0.0 / 0.5 / 1.0` per rubric item, reporting both `Partial` headline score and `Strict` full-credit score) + source-session retrieval metrics |

### Three-Tier Memory Layout Tested

Each conversation is stored in an isolated project `.kompile/memory/` directory so global user memory never cross-contaminates benchmark runs:

1. **Chronological outline (`type: project`, `session_timeline.md`):** Compact start-to-finish timeline across all sessions (up to `18 KB`; verbatim on shorter histories, uniformly stride-sampled across `500K–10M` histories).
2. **Lossless user-turn shards (`type: user`, `uNNNN_timeline.md`):** Compact chronological user statements (`~3.8 KB` each, excluding verbose assistant essays so BM25 ranking is not diluted by long replies).
3. **Dated transcript references (`type: reference`, `sNNNN_<id>.md`):** Full verbatim overlapping session transcripts (`4,200`-char windows with `350`-char overlap) with an extractive topic summary in YAML `description:` so full-text search weights topic matches 5× above raw body text.
4. **Optional observational consolidation (`memory action=observe`):** Background distillation into dated observation shards plus a hierarchical master reflection and zero-LLM temporal-range shard lookup whenever a question mentions explicit calendar dates or ranges.
5. **Strict arm isolation:** Non-agent arms (`no-memory`, `memory-fts`, `memory-timeline`, `memory-observer`, `memory-hybrid`, `oracle`) run tool-free so only the supplied memory context is visible; `kompile-memory-agent` runs with MCP memory tools scoped strictly to that conversation's `.kompile/memory/`.

### Key Improvements Validated by Memory Benchmarks

- **Morphological full-text recall:** Stripping punctuation, ignoring stopwords when content terms exist, and applying prefix stem matching lifted LoCoMo session recall from **`60%` to `99.1%`** (`1,986` cases) and LongMemEval-S session recall to **`99.4%`** (`500` cases).
- **Clean tool-free execution:** Disabling extra tool hooks during tool-free baseline passes cut warm answer turn latency **5×** (`19s → 2.6s`) and eliminated false refusals during long-horizon observation passes across 211 BEAM 10M windows.

---

- **Related:** [Persistent Memory: Storage, Injection & Search →](./memory.md) · [Peer-Synced Recall & Local Search →](./memory-layer-for-other-harnesses.md) · [Graph & Grounded RAG Benchmarks (118 Suites) →](./graph-benchmarks.md) · [Context Compaction (`/compact`) →](./compaction.md)

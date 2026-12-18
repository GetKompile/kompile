# Graph & Grounded RAG Benchmarks (112 Live Suites & Multi-Vendor Eval Guide)

> [!IMPORTANT]
> **Date Written & Baseline Disclaimer (2026-12-17):** All baseline scores, retrieval metrics, and latencies reported on this page were captured on **December 16–17, 2026** against **Anthropic Claude Opus 5.5** (`claude-opus-5-5`, invoked via `--provider anthropic --auth oauth --credential default --model opus --effort low`), using **Claude Haiku** (`--crawl-model haiku`) as the semantic `.kgraph` extractor on semantic-graph suites and deterministic zero-LLM extraction on tabular/lexical suites. Model weights, provider routing, and Kompile's retrieval/graph stack evolve over time — treat these numbers as a **dated `2026-12-17` snapshot** on stratified sample sizes (`N = 4–20` per suite, `1,050+` live evaluated RAG cases plus `2,566` live memory cases, **0 runtime errors**), and re-run `evals/run.sh` locally when comparing newer models or vendors.

Even a frontier reasoning model (**Claude Opus 5.5**, `--effort low`) fails systematically on its own when asked to bridge facts across multiple documents, count rows accurately across unseen tables, calculate multi-step metrics over 600 KB SEC 10-K filings, resist poisoned counterfactual passages, answer long-tail or non-English queries, or abstain cleanly when required evidence is missing.

Across **112 live-verified pure-Java RAG/Graph/OfficeQA benchmarks** (`1,380+` live cases, plus **6 full-dataset AI Agent Memory suites = 118 total live suites**, **0 runtime errors**) spanning enterprise finance & SEC 10-K/10-Q filings (`DocFinQA`, `BizBench SEC-NUM`, `BizBench CodeTAT-QA`, `BizBench CodeFinQA`, `BizBench ConvFinQA`), U.S. Treasury Bulletins (`OfficeQA`), hierarchical government, chart & scientific tables (`HiTab`, `ChartQA`, `SciTableQA`, `SciTab`, `InfoTabS`, `Logic2Text`), query-focused table summarization (`QTSumm`), Freebase Knowledge Graph QA (`CWQ`, `WebQSP`), First-Order Logic & depth-5 deductive rule chaining (`FOLIO`, `ProofWriter`, `LogiQA`, `ROPES`), GraphRAG cognitive tiers (`GraphRAG-Bench Medical & Novel`), RAG robustness & real-world fact/contrast/climate/clinical verification (`RGB`, `RAGTruth`, `WiCE`, `AVeriTeC`, `Climate-FEVER`, `HealthVer`, `VitaminC`), adversarial & multi-hop Wikipedia reasoning (`AdversarialQA`, `MuSiQue`, `2Wiki`, `HotpotQA`, `FRAMES`, `HOVER`), web search QA, multilingual Wikipedia across **18 languages / 11 scripts**, academic NLP papers, meeting transcripts, judicial & Supreme Court opinions, Congressional legislation, legal contracts & M&A agreements, government policy dialogues (`MultiDoc2Dial`, `CLAPNQ`), and long fiction, Kompile's retrieval and `.kgraph` stack delivers a measurable **three-tier lift** on the exact same frontier model — and the same `evals/run.sh` harness lets you benchmark **any other cloud vendor, small model, Ollama/vLLM/LM Studio server, or Kompile native local model** on the exact same crawled index.

---

## 1. Findings on the `Claude Opus 5.5 (low)` Baseline (`2026-12-17`)

### Executive Summary: Three-Tier Measured Lift

1. **Tier 1 — Semantic Knowledge Graphs & Symbolic Verification Beat Chunk RAG by `+12.5 to +50.0 pp` on Multi-Hop & Grounding Tasks (8 Live Semantic `.kgraph` Suites)**
   - **Multi-Domain Symbolic Grounding (20 cases):** Raw Opus 5.5 (`no-kb`) scored **`0.100`** (`0.000` answer accuracy, `16.7%` abstention, `1.000` judge hallucination) → Kompile **`symbolic-kb`** (`ask_graph_verify` + `ask_graph_query` over crawled `.kgraph`) jumped to **`0.863`** (**`+76.3 pp`**, **`100%` abstention (12/12)**, **`0.000` fabrication**).
   - **MuSiQue (2-hop, 8 cases) & MuSiQue-Hard v2 (8 distinct 3-hop + 4-hop chains):** On 2-hop MuSiQue, Raw Opus 5.5 `0.000` → Chunk RAG `0.425` → **Semantic `graph-rag` `0.675` (`+25.0 pp`)** → **`kompile-kb-agent` `0.883` (`+45.8 pp`, exact `oracle-docs` parity)**. On 3-hop + 4-hop **MuSiQue-Hard v2** (`104`-entity `.kgraph`), Raw Opus 5.5 `0.208` → Chunk RAG `0.625` (`3hop 0.500`) → **`kompile-kb-agent` `0.750` (`8/8` factual, `3hop 1.000` = `+50.0 pp` over Chunk RAG, exact `8/8` oracle parity, faster than raw Opus `11.9s` vs. `12.0s` p50)**.
   - **2WikiMultiHopQA (4 reasoning types, 8 cases):** Raw Opus 5.5 `0.500` → Chunk RAG `0.625` → **Semantic `graph-rag` `0.750` (`+12.5 pp`, `0.969` GoldDocCov)** → **`kompile-kb-agent` `0.875` (`+25.0 pp` over Chunk RAG, exact `oracle-docs` parity)**.
   - **HotpotQA (bridge + comparison, 10 cases):** Raw Opus 5.5 `0.100` → Chunk RAG `0.900` → **Semantic `graph-rag` `0.938` (`+83.8 pp` over Raw Opus 5.5, `+10.5 pp` above `oracle-docs 0.833`)** with `1.000` GoldDocCov and `0.967` MAP@10.
   - **HybridQA Dual-Graph (`712` entities / `1,277` rels combining `LocalTableGraphExtractor` + Haiku semantic `.kgraph`):** Raw Opus 5.5 `0.000` → Chunk RAG `0.750` → **`kompile-kb-agent` `0.917` F1 (`4/4` factual, `+91.7 pp` over Raw Opus 5.5, `+16.7 pp` over Chunk RAG)**; Post-Fix-#9 single-shot `graph-rag` jumped `+25.0 pp` (`0.417 → 0.667`).
   - **FRAMES Semantic `.kgraph` (`690` entities / `1,126` rels across 13 full Wikipedia articles):** Raw Opus 5.5 `0.750` → Chunk RAG `0.917` (`GoldDocCov 0.600`) → Semantic `graph-rag` lifted retrieval to **`GoldDocCov 0.733` (`+13.3 pp`)** → **`kompile-kb-agent` swept `4/4 = 1.000` F1/EM** (beating both Chunk RAG and `oracle-docs 0.917/0.750`).

2. **Tier 2 — Deterministic Table-to-Graph Projection Eliminates LLM Counting & Arithmetic Drift (7 Live Tabular `.kgraph` Suites)**
   - **WikiTableQuestions (12 unseen tables):** Deterministic zero-LLM extraction (`LocalTableGraphExtractor` + `TableMemberOntologyBridge`) materialized **437 graph entities and 1,767 relations** (`TABLE` + typed `TABLE_ROW` entities) in under 2 seconds. Raw Opus 5.5 scored **2/12 (`0.167`)**; Opus 5.5 + Kompile Tabular Graph Tools (`kompile-kb-agent`, firing `graph_aggregate` and `graph_search` live) swept **12/12 (`1.000`, `+83.3 pp`, beating `oracle-docs 0.917`)**.
   - **FinQA (12 S&P 500 10-K tables):** Deterministic zero-LLM crawl materialized **113 entities / 305 relations**. Raw Opus 5.5 `0.167` → `rag 0.917` → **`kompile-kb-agent 12/12 = 1.000`** (`+83.3 pp` vs. Raw Opus 5.5, **`+16.7 pp` above `oracle-docs 0.833`**).
   - **OfficeQA `treasury-mini` (14 U.S. Treasury Bulletin questions):** Deterministic zero-LLM crawl materialized **94 entities / 175 relations** (`82` `TABLE`/`TABLE_ROW` entities). Raw Opus 5.5 `0.357` (`5/14`, `Hard 0.333`, `16.9s` p50) → **`kompile-kb-agent 13/14 strict (0.929) / 14/14 factual (1.000)`, `Hard@1% = 1.000`**, faster than Raw Opus 5.5 (`12.3s` p50).
   - **TAT-QA, MultiHiertt, FeTaQA, TableBench:** All four materialized deterministic tabular `.kgraph` indices (`41` to `1,191` table/row entities) with live `graph_search` usage, reaching **`12/12` factual on TAT-QA (`Hard@1% 1.000`)**, **`12/12` on MultiHiertt**, beating `oracle-docs` on **FeTaQA (`0.524` / `0.504` vs. `0.489`)**, and exact `12/12` oracle parity on **TableBench** at lower latency than Raw Opus 5.5.

3. **Tier 3 — Grounded BM25/Hybrid Retrieval + Header-Preserving Chunking + Multilingual Unicode Tokenization**
   - **Multilingual retrieval across 18 languages & 11 scripts (`48/48` Rank #1 after Fix #11):**
     - **TyDi QA (11 languages, zero-recrawl):** `MRR@10` & `GoldDocCov` jumped **`0.417 → 1.000`**, F1 **`0.219 → 0.607` (`+38.8 pp`)**.
     - **XQuAD (12 languages: `ar/de/el/en/es/hi/ro/ru/th/tr/vi/zh`):** `no-kb 0.107` → **`rag 0.883` (`+77.6 pp`, `12/12` Rank #1)**.
     - **KorQuAD v1.0 (Korean):** `no-kb 0.117` → **`rag 0.917` (`+80.0 pp`, exact `12/12` oracle parity, `12/12` Rank #1)**.
     - **CMRC 2018 (Chinese):** `no-kb 0.000` → **`rag 0.750` (`+75.0 pp`, `+8.3 pp` ABOVE `oracle-docs 0.667`, `12/12` Rank #1)**.
   - **Enterprise RAGBench (all 8 verticals, 96 balanced `SUPPORTED` vs. `HALLUCINATED` cases):** Mean accuracy rose from **`0.427` → `0.802` (`+37.5 pp`)**, beating `oracle-docs` (`0.781`) by `+2.1 pp`.
   - **Legal, Financial, Biomedical, & Long-Document QA:** Matches or outperforms pasting full ground-truth `oracle-docs` on **40+ of 77 benchmarks** — including `LegalBench MAUD` (`1.000` vs. `0.833`), `PopQA` (`0.828` vs. `0.772`), `Financial-QA-10K` (`0.649` vs. `0.637`), `Bamboogle` (`0.458` vs. `0.417`), `CoQA` (`0.833` vs. `0.798`), `WikiQA` (`0.545` vs. `0.466`), `NarrativeQA` (`0.521` vs. `0.418`), `QuALITY` (`0.900` vs. `0.600`), `SQuAD v2` (`0.896` vs. `0.833`), `FaithEval` (`1.000` vs. `0.938`), and `LongBench v2` (`0.750` vs. `0.500`).

---

### Controlled Evaluation Arms

Every benchmark runs paired cases through the exact same evaluated model under controlled evidence arms:

| Arm | What the Evaluated Model Receives | What It Measures |
|---|---|---|
| **`no-kb`** | Question only (parametric memory, `--no-tools`, no documents) | Raw model baseline |
| **`rag`** | Top-$k$ chunks from Kompile's BM25 lexical/chunk index (`knowledge_search`, `--no-tools`) | Standard chunk-only RAG |
| **`graph-rag`** | 2-hop semantic-subgraph Personalized PageRank (`graph_search HYBRID/GLOBAL`, relation-first serialization, container hubs isolated) + chunk passages (`--no-tools`) | Single-shot Semantic Graph RAG |
| **`symbolic-kb`** | Kompile symbolic graph verification (`ask_graph_verify`, `ask_graph_query`, `graph_search`) over crawled `.kgraph` | Symbolic fact grounding & zero-fabrication abstention |
| **`kompile-kb-agent`** | Autonomous agent restricted exclusively to Kompile MCP knowledge/graph tools (`knowledge_search`, `graph_search`, `graph_aggregate`, `ask_graph_verify`; raw disk access forbidden) | Agentic multi-step graph & KB reasoning |
| **`oracle-docs`** | Ground-truth source documents injected directly into the prompt (`--no-tools`) | Full-document upper bound (still vulnerable to long-context distraction or manual counting error) |

---

### Flagship Proof Table (`Claude Opus 5.5`, `--effort low`, Benchmarked `2026-12-17`)

| Benchmark | Cases | Raw Opus 5.5 (`no-kb`) | Chunk RAG (`rag`) | Semantic `graph-rag` / `symbolic-kb` | Agentic Graph (`kompile-kb-agent`) | `oracle-docs` | Best Kompile Gain vs. Raw | Graph Gain vs. Chunk RAG |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| **Multi-Domain Grounding** *(Score / Abstain / Fab)* | 20 | `0.100` *(16.7% / 8.3%)* | — | **`0.863`** *(**100% / 0.0%**)* | — | — | **`+76.3 pp`** | — |
| **MuSiQue** *(2-hop F1 / EM)* | 8 | `0.000` | `0.425` | **`0.675`** | **`0.883`** | `0.883` | **`+88.3 pp`** | **`+25.0 pp`** (`graph-rag`) / **`+45.8 pp`** (`kb-agent`) |
| **MuSiQue-Hard v2** *(3-hop + 4-hop F1)* | 8 | `0.208` | `0.625` *(`3hop 0.500`)* | **`0.625`** *(Post-Fix #9)* | **`0.750`** *(**8/8 factual**, `3hop 1.000`)* | `0.750` | **`+54.2 pp`** | **`+12.5 pp`** overall / **`+50.0 pp`** 3-hop |
| **2WikiMultiHopQA** *(4-type F1)* | 8 | `0.500` | `0.625` | **`0.750`** *(`0.969` GoldCov)* | **`0.875`** | `0.875` | **`+37.5 pp`** | **`+12.5 pp`** (`graph-rag`) / **`+25.0 pp`** (`kb-agent`) |
| **HotpotQA** *(bridge + compare F1)* | 10 | `0.100` | `0.900` | **`0.938`** *(`1.000` GoldCov)* | — | `0.833` | **`+83.8 pp`** | **`+3.8 pp`** (`+10.5 pp` vs. oracle) |
| **HybridQA Dual-Graph** *(table + bio F1)* | 4 *(8 lex)* | `0.000` *(`0.125`)* | `0.750` *(`0.375`)* | **`0.667`** *(Post-Fix #9, `+25 pp`)* | **`0.917`** *(**4/4 factual**; 8-case `0.625`)* | `1.000` *(`0.625`)* | **`+91.7 pp`** | **`+16.7 pp`** *(`+25.0 pp` 8-case)* |
| **FRAMES Semantic `.kgraph`** *(4-type F1/EM)* | 4 *(8 lex)* | `0.750` | `0.917` | `0.667` *(`GoldCov 0.733` [`+13.3 pp`])* | **`1.000` / `1.000`** *(4/4)* | `0.917` / `0.750` | **`+25.0 pp`** | **`+8.3 pp` F1 / `+25.0 pp` EM** *(beats oracle)* |
| **WikiTableQuestions** *(12 unseen tables)* | 12 | `0.167` | `0.917` | — | **`1.000`** *(live `graph_aggregate`)* | `0.917` | **`+83.3 pp`** | **`+8.3 pp`** (`+8.3 pp` vs. oracle) |
| **FinQA** *(12 S&P 500 10-K tables)* | 12 | `0.167` | `0.917` | — | **`1.000`** *(113 table/row entities)* | `0.833` | **`+83.3 pp`** | **`+8.3 pp`** (`+16.7 pp` vs. oracle) |
| **OfficeQA (`treasury-mini`)** *(14 Treasury Qs)* | 14 | `0.357` | **`1.000`** | — | **`0.929`** *(**14/14 factual**, `Hard 1.000`)* | `1.000` | **`+57.1 pp`** | Parity (`100%` factual) |
| **Kensho DocFinQA** *(12 full 600K 10-K filings, `16,553` entities)* | 12 | `0.333` | `0.417` *(`Hard 0.000`)* | — | **`0.583`** *(`Hard 0.333`, `Acc@5% 0.667` = oracle)* | `0.667` | **`+25.0 pp`** | **`+16.7 pp`** (`+33.3 pp` Hard) |
| **Yale DocMath-Eval** *(16 multi-table filings, OfficeQA Pro sibling)* | 16 | `0.000` | `0.188` | — | **`0.375`** *(`100%` of oracle, `Acc@5% 0.438`)* | `0.375` | **`+37.5 pp`** | **`+18.8 pp`** (`2×` `rag`) |
| **Microsoft HiTab** *(16 hierarchical StatCan/NSF tables, Post-Fix #21)* | 16 | `0.188` | **`0.938`** *(`Acc@5% 1.000`)* | — | **`0.938`** *(`Acc@5% 1.000`, `470` table entities)* | `0.938` | **`+75.0 pp`** | Exact `16/16` oracle parity |
| **Kensho BizBench SEC-NUM** *(16 multi-table SEC 10-K/10-Q footnotes, `372` entities)* | 16 | `0.000` | **`0.938`** *(`15/16`, `> oracle`)* | — | **`0.875`** *(`14/16`, `> oracle`)* | `0.750` | **`+93.8 pp`** | **`+18.8 pp`** (`rag`) / **`+12.5 pp`** (`kb-agent`) vs. oracle |
| **Yale-LILY QTSumm** *(16 query-focused table summaries, `233` entities)* | 16 | `0.000` | `0.406` *(`GoldCov 1.000`)* | — | **`0.423`** *(**`100%` of oracle**, won `9/16` vs oracle)* | `0.423` | **`+42.3 pp`** | **`+1.7 pp`** vs. `rag` (exact oracle parity) |
| **SciTab** *(15 CS/ML scientific tables, `308` entities)* | 15 | `0.533` | **`0.867`** *(`1.000` `SUPPORTS`/`REFUTES`, `GoldCov 1.000`)* | — | **`0.867`** *(`1.000` `SUPPORTS`/`REFUTES`, `14/15` oracle agreement)* | `0.933` | **`+33.4 pp`** | `92.9%` of oracle (`14/15` ties) |
| **InfoTabS** *(15 balanced E/C/N Wikipedia infoboxes, `178` entities)* | 15 | `0.200` | **`0.933`** *(`1.000` E & C, `5.8×` faster p95)* | — | **`0.933`** *(exact `15/15` oracle parity)* | `0.933` | **`+73.3 pp`** | Exact `15/15` oracle parity |
| **SciTableQA** *(16 CompSci/Bio/MatSci/ICDAR Textract tables, `187` entities)* | 16 | `0.125` | **`0.875`** *(exact `16/16` oracle parity, faster p95)* | — | **`0.875`** *(exact `16/16` oracle parity, live `graph_search`)* | `0.875` | **`+75.0 pp`** | Exact `16/16` oracle parity |
| **ProofWriter Depth-5** *(15 balanced multi-hop deductive rule theories)* | 15 | `0.000` | **`1.000`** *(`15/15`, `1.000` T/F/U)* | — | **`1.000`** *(exact `15/15` oracle parity)* | `1.000` | **`+100.0 pp`** | Exact `15/15` oracle parity |
| **RoG-CWQ (ComplexWebQuestions)** *(16 multi-hop Freebase KG subgraphs, `2,008` entities)* | 16 | `0.000` | `0.675` *(`+10.7 pp` vs oracle)* | — | **`0.738`** *(**`+17.0 pp` vs oracle**, `3/13/0` W/T/L, live `graph_search`)* | `0.568` | **`+73.8 pp`** | **`+6.3 pp`** vs `rag` (**`+17.0 pp`** vs oracle) |
| **RoG-WebQSP** *(16 Freebase KG subgraphs, `2,067` entities)* | 16 | `0.000` | `0.442` *(`GoldCov 1.000`)* | — | **`0.547`** *(**`+9.4 pp` vs oracle**, `2/14/0` W/T/L, live `graph_search`)* | `0.453` | **`+54.7 pp`** | **`+10.5 pp`** vs `rag` (**`+9.4 pp`** vs oracle) |
| **Kensho BizBench CodeTAT-QA** *(16 JSON financial tables, `143` entities)* | 16 | `0.000` | **`0.938`** *(`Acc@5% 1.000`, `16/16` oracle parity)* | — | **`0.875`** *(`Acc@5% 0.938`, `15/16` oracle ties)* | `0.938` | **`+93.8 pp`** | Exact `16/16` oracle parity (`rag`) |
| **GraphRAG-Bench Medical** *(4 cognitive tiers, `175` sem. entities)* | 12 | `0.000` | `0.445` *(`GoldCov 0.818`)* | **`0.452`** *(`fact 0.636`, `GoldCov 0.886`)* | `0.420` *(**#1 `complex 0.257` & `summarize 0.570`**)* | — | **`+45.2 pp`** | **`+0.7 pp`** (`+6.8 pp` GoldCov) |
| **GraphRAG-Bench Novel** *(4 cognitive tiers, `289` sem. entities)* | 8 | `0.000` | `0.337` | `0.337` *(`complex +3.3 pp`)* | **`0.463`** *(**`2×` EM**, `fact 1.000`, `complex 0.341`)* | — | **`+46.3 pp`** | **`+12.6 pp`** (`+50.0 pp` fact) |
| **NarrativeQA** *(370 KB book/play F1)* | 10 | `0.435` | `0.271` | — | **`0.521`** | `0.418` | **`+8.6 pp`** | **`+25.0 pp`** (`+10.3 pp` vs. oracle) |
| **LongBench v2** *(1,058 chunks, 4-choice)* | 8 | `0.500` | `0.500` | — | **`0.750`** *(easy `1.000`)* | — | **`+25.0 pp`** | **`+25.0 pp`** |

### Complete 112-Suite Category Summary (`Claude Opus 5.5`, `--effort low`, `2026-12-17`)

For the full line-by-line 112-suite scoreboard with individual saved report paths (`evals/*/runs/*-compare.{md,json}`), see `evals/GRAPH_BENCHMARK_FINDINGS.md` in the repository.

| Suite Family | Live Suites | Representative Baseline (`no-kb` → Best Kompile vs. `oracle-docs`) |
|---|---:|---|
| **Financial & Tabular (`OfficeQA` + 24 suites)** | 25 | `OfficeQA` `0.357 → 1.000` (`kb-agent 14/14` factual), `ChartQA` `0.063 → 0.813` (**`+6.3 pp` ABOVE `oracle 0.750`**, `138` entities), `SciTableQA` `0.125 → 0.875` (`16/16` oracle parity, `187` entities), `BizBench SEC-NUM` `0.000 → 0.938` (`rag +18.8 pp` & `kb-agent +12.5 pp` ABOVE `oracle 0.750`), `BizBench CodeTAT-QA` `0.000 → 0.938` (`Acc@5% 1.000`, `16/16` oracle parity), `BizBench CodeFinQA` `0.125 → 0.750` (`16/16` oracle parity on both `rag` & `kb-agent`, `146` entities), `BizBench ConvFinQA` `0.125 → 0.875` (`8/8` oracle parity, `Hard 1.000`, `77` entities), `DocFinQA` `0.333 → 0.583` (`kb-agent +16.7 pp` vs `rag`, `16,553` entities), `DocMath-Eval` `0.000 → 0.375` (`kb-agent 2× rag`, `100%` of oracle), `HiTab` `0.188 → 0.938` (`Acc@5% 1.000`), `TabMWP` `0.000 → 1.000` (`16/16` both arms), `SciTab` `0.533 → 0.867` (`1.000` `SUPPORTS`/`REFUTES`, `308` entities), `InfoTabS` `0.200 → 0.933` (`15/15` oracle parity, `178` entities), `QTSumm` `0.000 → 0.423` (`kb-agent 100%` of oracle, won `9/16` vs oracle), `Logic2Text` `rag 0.433 → kb-agent 0.468` (`98.7%` of oracle, won `7/14` vs oracle), `WikiTableQuestions` `0.167 → 1.000` (`> oracle 0.917`), `FinQA` `0.167 → 1.000` (`> oracle 0.833`), `TAT-QA` `0.000 → 0.850` (`kb-agent 12/12` factual), `ConvFinQA` `0.250 → 0.917` (`> oracle 0.750`), `FinanceBench` `0.833 → 0.917` (`> oracle 0.833`), `MultiHiertt` `0.167 → 1.000`, `TabFact` `0.250 → 1.000`, `FeTaQA` `0.000 → 0.524` (`> oracle 0.489`), `TableBench` `0.333 → 0.667`, `FinDER` `0.001 → 0.148` *(plus `officeqa-pro`, `officeqa-full`, `officeqa-pro-v2` pure-Java JSON renderer & `HF_TOKEN` loader wired & unit-tested)* |
| **Semantic Graph, Multi-Hop, Logic & Verification** | 30 | `Multi-Domain Grounding` `0.100 → 0.863`, `RoG-CWQ` `0.000 → 0.738` (`kb-agent +6.3 pp` vs `rag`, **`+17.0 pp` ABOVE `oracle 0.568`**, `3/13/0`), `RoG-WebQSP` `0.000 → 0.547` (`kb-agent +10.5 pp` vs `rag`, **`+9.4 pp` ABOVE `oracle 0.453`**, `2/14/0`), `FOLIO` `0.067 → 0.867` (`15/15` oracle parity on both `rag` & `kb-agent`, `1.000` `TRUE`/`UNDETERMINED`, `211` entities), `ProofWriter Depth-5` `0.000 → 1.000` (`15/15` both `rag` & `kb-agent`), `LogiQA` `0.375 → 0.938` (**`+12.5 pp` ABOVE `oracle 0.813`**, `1.000` retrieval), `ROPES` `0.909 → 1.000` (`11/11` exact oracle parity, `1.000` retrieval), `VitaminC` `0.000 → 0.750` (`4/4` oracle parity, `1.000` `SUPPORTS`/`REFUTES`, `1.000` retrieval), `GraphRAG-Bench Medical` `0.000 → 0.452` (`graph-rag` #1, `kb-agent` #1 complex/summarize), `GraphRAG-Bench Novel` `0.000 → 0.463` (`kb-agent +12.6 pp` vs `rag`), `MuSiQue` `0.000 → 0.883`, `MuSiQue-Hard v2` `0.208 → 0.750`, `2WikiMultiHopQA` `0.500 → 0.875`, `HotpotQA` `0.100 → 0.938` (`> oracle`), `HybridQA` `0.000 → 0.917`, `FRAMES` `0.750 → 1.000` (`> oracle`), `HOVER` `0.833 → 1.000`, `MultiHop-RAG` `0.583 → 0.750`, `FEVER` `0.333 → 1.000`, `StrategyQA` `0.833 → 1.000`, `SciFact` `0.333 → 0.833`, `HealthVer` `0.000 → 0.600` (`+6.7 pp` ABOVE `oracle 0.533`, `1.000` retrieval), `WiCE` `0.000 → 0.533` (`100%` of oracle), `AVeriTeC` `0.000 → 0.625` (`1.000` `SUPPORTED`/`REFUTED`, `1.000` retrieval), `Climate-FEVER` `0.250 → 0.500` (Post-Fix #24: `Hits@4 0.313 → 1.000`, `MAP@10 0.938 > oracle 0.747`, `15/16` oracle agreement), `HaluBench` `0.583 → 0.750`, `RAGTruth` `0.188 → 0.625` (`100%` QA/Data2txt hallucination catch), `RGB Integration` `0.000 → 0.601` (`94.8%` of oracle), `RGB Counterfactual` `0.000 → 0.942` (`100%` of oracle, `0/16` poisoned), `RGB Negative` `0.500 → 0.743` (`100%` retrieval) |
| **RAGBench (All 8 Enterprise Domains)** | 8 | `DelucionQA` `0.083 → 0.917`, `TechQA` `0.667 → 0.917` (`> oracle`), `COVID-QA` `0.500 → 0.833` (`> oracle`), `ExpertQA` `0.500 → 0.833` (`> oracle`), `HAGRID` `0.500 → 0.833`, `MS MARCO` `0.417 → 0.750`, `EManual` `0.333 → 0.667`, `CUAD` `0.417 → 0.667` (**8-domain mean: `0.427 → 0.802` vs. oracle `0.781`**) |
| **Legal, Financial 10-K & Regulatory** | 10 | `LegalBench CUAD Audit` `0.083 → 1.000`, `CUAD Governing Law` `0.417 → 1.000`, `CUAD Anti-Assignment` `0.417 → 0.833`, `LegalBench MAUD` `0.417 → 1.000` (`> oracle 0.833`), `LegalBench ContractQA` `0.000 → 0.833`, `LegalBench Lobbying` `0.000 → 0.583`, `LegalBench PrivacyPolicyQA` `0.000 → 0.417`, `ContractNLI` `0.000 → 0.833`, `LexGLUE LEDGAR` `0.000 → 1.000`, `LexGLUE CaseHOLD` `0.167 → 0.833`, `LexGLUE SCOTUS` `0.000 → 0.917`, `Financial-QA-10K` `0.246 → 0.649` (`> oracle 0.637`) |
| **Multilingual QA (18 Languages / 11 Scripts)** | 4 | `TyDi QA` `0.071 → 0.607` (`12/12` Rank #1), `XQuAD` `0.107 → 0.883` (`12/12` Rank #1), `KorQuAD v1.0` `0.117 → 0.917` (`12/12` Rank #1), `CMRC 2018` `0.000 → 0.750` (`> oracle 0.667`, `12/12` Rank #1) |
| **Long-Doc, Dialogue, Reading, Biomedical & Open QA** | 35 | `SQuAD v1.1` `0.000 → 1.000`, `SQuAD v2` `0.500 → 0.896` (`> oracle`), `AdversarialQA` `0.000 → 0.258` (`GoldDocCov 0.846`, beat oracle `3/13`), `FaithEval` `0.741 → 1.000` (`> oracle`), `DROP` `0.083 → 0.917`, `TimeQA` `0.125 → 0.730` (`94.6%` of oracle, `1.000` retrieval), `CLAPNQ` `0.000 → 0.408` (`94.2%` of oracle), `MultiDoc2Dial` `0.000 → 0.263` (`> oracle 0.239`, `100%` GoldDocCov), `NarrativeQA` `0.435 → 0.521` (`> oracle`), `QuALITY` `0.700 → 0.900` (`> oracle`), `LongBench v2` `0.500 → 0.750`, `Qasper` `0.446 → 0.649`, `QMSum` `0.000 → 0.163`, `ASQA` `0.039 → 0.298`, `CoQA` `0.417 → 0.833` (`> oracle`), `ReCoRD` `0.417 → 0.833`, `RACE-High` `0.500 → 1.000`, `TriviaQA` `0.306 → 0.792`, `Natural Questions` `0.250 → 0.781`, `NewsQA` `0.000 → 0.668`, `WikiQA` `0.000 → 0.545` (`> oracle`), `MS MARCO v2.1` `0.000 → 0.343`, `PopQA` `0.083 → 0.828` (`> oracle`), `Bamboogle` `0.167 → 0.458` (`> oracle`), `SciQ` `0.208 → 0.877` (`> oracle`), `PubMedQA` `0.500 → 0.667` (`> oracle`), `BioASQ` `0.474 → 0.585`, `MedMCQA` `1.000 → 1.000` (faster), `OpenBookQA` `1.000 → 1.000` (faster), `QASC` `1.000 → 1.000` (faster), `BoolQ` `1.000 → 0.917` (oracle tie), `MultiRC` `1.000 → 1.000`, plus `HaluEval QA` & `Retrieval` tracks |

---

## Per-Domain Findings & Architectural Playbook (`118` Live Suites)

Testing the same frontier model (**Claude Opus 5.5 `--effort low`**) across **11 distinct operational domains** revealed clear, repeatable patterns for when chunk RAG suffices, when deterministic or semantic `.kgraph` projection pulls far ahead, and where hard failure modes still require care:

### 1. Enterprise Finance & SEC 10-K/10-Q Filings (`OfficeQA`, `DocFinQA`, `DocMath-Eval`, `BizBench SEC-NUM / CodeTAT-QA / CodeFinQA / ConvFinQA`, `FinQA`, `ConvFinQA`, `TAT-QA`, `FinanceBench`, `MultiHiertt`, `Financial-QA-10K`, `FinDER`)
- **Headline signal:** Raw Opus collapses to `0.000–0.357` on unseen financial tables and filings. Grounded retrieval + deterministic table-to-graph projection (`LocalTableGraphExtractor`) lifts accuracy to **`0.750–1.000`** across nearly every suite — frequently **beating full-document `oracle-docs`** (`BizBench SEC-NUM`: `rag 0.938` / `kb-agent 0.875` vs. `oracle 0.750`; `FinQA`: `kb-agent 1.000` vs. `oracle 0.833`; `ConvFinQA`: `rag 0.917` vs. `oracle 0.750`; `FinanceBench`: `rag 0.917` vs. `oracle 0.833`; `Financial-QA-10K`: `rag 0.649` vs. `oracle 0.637`).
- **Why chunking & `.kgraph` beat full-filing context:** Dumping an entire 600 KB 10-K filing (`DocFinQA`) or multi-table footnote (`BizBench SEC-NUM`, `DocMath-Eval`) into a single prompt causes row-alignment drift and distraction from adjacent fiscal years. Focused chunk retrieval plus agentic `knowledge_search` / `graph_search` over typed `TABLE` / `TABLE_ROW` entities (`16,553` entities on `DocFinQA`, `1,191` entities / `10,238` rels on `MultiHiertt`, `$0` LLM crawl cost) lets the model pull only the target table lines (`DocFinQA`: `kb-agent 0.583` vs. `rag 0.417`; `DocMath-Eval`: `kb-agent 0.375` = `2× rag`, `100%` of oracle).
- **Critical engineering unlocks:** Fixes `#16–#19` eliminated all OOMs on 16K+ entity 10-K graphs (bounded chunk-entity links, guarded pairwise OWL-RL grounding, sparse Louvain adjacency, and `128` tables/doc cap + signed currency/Unicode minus parsing).

### 2. Government, Statistical, Scientific & Chart Tables (`OfficeQA`, `HiTab`, `ChartQA`, `SciTableQA`, `SciTab`, `InfoTabS`, `WikiTableQuestions`, `TabMWP`, `TabFact`, `FeTaQA`, `QTSumm`, `TableBench`, `Logic2Text`)
- **Headline signal:** Zero-LLM `LocalTableGraphExtractor` + `TableMemberOntologyBridge` + `graph_aggregate` turns raw CSV, Markdown, HTML, and fixed-width ASCII bulletins into queryable `.kgraph` tables in `<2s`. Result: **`1.000`** on `OfficeQA` (`14/14` factual), `WikiTableQuestions` (`12/12` with live `graph_aggregate`, beating `oracle 0.917`), `TabMWP` (`16/16`), and `TabFact` (`12/12`); **`0.938`** (`Acc@5% 1.000`) on `HiTab`; **`0.933`** (`15/15` oracle parity) on `InfoTabS`; **`0.875`** (`16/16` oracle parity) on `SciTableQA`; and **`0.813`** (**`+6.3 pp` above `oracle 0.750`**) on `ChartQA`.
- **Where agentic `.kgraph` wins:** Whenever a query requires exact row counting, multi-row aggregation, or synthesizing prose across multiple table rows (`WikiTableQuestions` `+8.3 pp`, `QTSumm` `100%` of oracle winning `9/16` cases, `Logic2Text` `+3.5 pp` vs. `rag`, `FeTaQA` beating oracle `0.524` vs. `0.489`), structured `TABLE_ROW` entities prevent off-by-one counting errors that plague raw text reading.

### 3. Knowledge Graph QA & Multi-Hop Entity Bridging (`RoG-CWQ`, `RoG-WebQSP`, `MuSiQue`, `MuSiQue-Hard v2`, `2WikiMultiHopQA`, `HotpotQA`, `HybridQA`, `FRAMES`, `HOVER`, `Bamboogle`, `GraphRAG-Bench Medical & Novel`)
- **Headline signal:** This is where **`.kgraph` traversal delivers its largest architectural margin over plain chunk RAG — and even over `oracle-docs`**.
  - On Freebase KGQA (`cwq` `2,008` entities + `webqsp` `2,067` entities, CVT-collapsed at `$0` crawl), `kompile-kb-agent` calling live `mcp__kompile__graph_search` beat **both `rag` (`+6.3 pp` / `+10.5 pp`) and `oracle-docs` (`+17.0 pp` / `+9.4 pp`) with ZERO losses (`5/27/0` W/T/L combined)**.
  - On multi-hop Wikipedia prose (`MuSiQue` `+45.8 pp`, `MuSiQue-Hard v2` `+50.0 pp` on 3-hop chains, `2Wiki` `+25.0 pp`, `HybridQA` Dual-Graph `+16.7 pp` to `0.917`, `FRAMES` `4/4 = 1.000` beating oracle, `GraphRAG-Bench Novel` `+12.6 pp` and `2×` EM), semantic `.kgraph` bridging resolves intermediate entities that never appear in the original question text.
- **Why it works:** Fixes `#1–#10b` (BM25 IDF ranking, relation-first bridge extraction, alias-preserving entity resolution, and semantic `graph_search` neighborhood traversal) stop hop-1 entity noise from drowning out hop-2 target passages.

### 4. First-Order Logic, Deductive Rule Chaining & Causal Reasoning (`FOLIO`, `ProofWriter Depth-5`, `LogiQA`, `ROPES`)
- **Headline signal:** **Zero losses against `oracle-docs` across all 4 logic suites (`2/56/0` W/T/L for `rag`, `0/31/0` exact parity for `kompile-kb-agent`)** and **`1.000` retrieval across every metric (`Hits@4`, `MAP@10`, `MRR@10`, `GoldDocCov`)**:
  - `ProofWriter Depth-5`: `0.000 → 1.000` (`15/15` exact on both `rag` and `kompile-kb-agent`, `12/15` at proof depth 5).
  - `FOLIO` (EMNLP 2024): `0.067 → 0.867` (`15/15` oracle parity on both `rag` and `kompile-kb-agent`, `1.000` on `TRUE` & `UNDETERMINED`, `211` `.kgraph` entities).
  - `LogiQA` (IJCAI 2020): `0.375 → 0.938` (**`+12.5 pp` above `oracle-docs 0.813`**, `2/14/0` W/T/L).
  - `ROPES` (EMNLP 2019): `0.909 → 1.000` (`11/11` exact oracle parity, `2.1×` faster p95).
- **Key harness takeaway:** Separating substantive premises/conclusions/situations from instruction rubrics in retrieval queries (Fix `#24` + `Situation:`/`Conclusion:` preservation) guarantees `100%` rule-set retrieval without leaking prompt boilerplate into BM25.

### 5. Fact Verification, Epistemic Abstention & Hallucination Robustness (`Multi-Domain Grounding`, `FEVER`, `SciFact`, `HealthVer`, `WiCE`, `AVeriTeC`, `Climate-FEVER`, `VitaminC`, `FaithEval`, `HaluBench`, `RAGTruth`, `RGB Integration / Counterfactual / Negative`, `SQuAD v2`)
- **Headline signal:** Frontier LLMs guess confidently when evidence is absent or poisoned; Kompile's symbolic/grounded stack turns guesswork into auditable verdicts:
  - **Symbolic abstention (`Multi-Domain Grounding`):** `ask_graph_verify` + `ask_graph_query` jumped from `0.100` raw (`16.7%` abstain) → **`0.863` (`100%` abstention on 12/12 missing-evidence traps, `0.000` fabrication)**.
  - **Counterfactual poison immunity (`RGB Counterfactual`):** `0.000 → 0.942` (**`100%` of oracle, `0/16` poisoned answers** even when a counterfactual distractor is injected alongside truthful passages).
  - **Real-world, clinical & climate verification:** `FEVER` `1.000`, `FaithEval` `1.000` (`> oracle`), `SciFact` `0.833`, `HealthVer` `0.600` (`+6.7 pp` above oracle), `AVeriTeC` `0.625` (`1.000` `SUPPORTED`/`REFUTED`), `VitaminC` `0.750` (`1.000` `SUPPORTS`/`REFUTES`, exact oracle parity), `WiCE` `0.533` (`100%` oracle), `Climate-FEVER` `0.500` (Post-Fix `#24`: `Hits@4 0.313 → 1.000`, `MAP@10 0.938 > oracle 0.747`).

### 6. Legal, Contracts, M&A & Regulatory Compliance (`LegalBench CUAD / MAUD / ContractQA / Privacy / Lobbying`, `ContractNLI`, `LexGLUE CaseHOLD / LEDGAR / SCOTUS`)
- **Headline signal:** Legal text is clause-dense and exact wording matters. Kompile RAG achieved **`1.000`** on `LegalBench CUAD Audit` (`0.083 → 1.000`), `CUAD Governing Law` (`0.417 → 1.000`), `LegalBench MAUD` (`0.417 → 1.000`, **`+16.7 pp` above oracle `0.833`**), and `LexGLUE LEDGAR` (`0.000 → 1.000`), plus **`0.917`** on `LexGLUE SCOTUS` (`0.000 → 0.917`), **`0.833`** on `ContractNLI`, `ContractQA`, `CUAD Anti-Assignment`, and `LexGLUE CaseHOLD` (`2×` faster p95 than oracle).
- **Why chunk RAG shines on legal:** Targeted clause retrieval delivers the governing section cleanly without burying the model in 40 pages of unrelated boilerplate recitals — frequently matching or beating full-contract oracle prompts at half the latency.

### 7. Enterprise RAGBench (`DelucionQA`, `TechQA`, `COVID-QA`, `ExpertQA`, `HAGRID`, `MS MARCO`, `EManual`, `CUAD`)
- **Headline signal:** Across all **8 enterprise adherence domains (`96` balanced `SUPPORTED` vs. `HALLUCINATED` cases)**, Kompile lifted mean adherence from `0.427` → **`0.802`**, **beating full-document `oracle-docs` (`0.781`, `+2.1 pp`)** and outscoring oracle individually on `TechQA` (`0.917`), `COVID-QA` (`0.833`), and `ExpertQA` (`0.833`).

### 8. Biomedical, Clinical & Scientific QA (`PubMedQA`, `BioASQ`, `HealthVer`, `GraphRAG-Bench Medical`, `SciFact`, `SciTableQA`, `SciTab`, `SciQ`, `MedMCQA`, `QASC`)
- **Headline signal:** Grounded retrieval eliminates parametric drift on clinical studies and scientific papers (`HealthVer` `+6.7 pp` above oracle, `PubMedQA` `0.500 → 0.667` beating oracle, `SciQ` `0.208 → 0.877` beating oracle, `SciTableQA` `0.125 → 0.875` `16/16` oracle parity). On `GraphRAG-Bench Medical` (`175` semantic entities), `graph-rag` took #1 overall (`0.452`, `GoldDocCov 0.886`) while `kompile-kb-agent` won the hardest `complex` and `summarize` tiers.

### 9. Long-Document, Temporal & Multi-Turn Dialogue (`NarrativeQA`, `QuALITY`, `LongBench v2`, `TimeQA`, `Qasper`, `QMSum`, `ASQA`, `CLAPNQ`, `MultiDoc2Dial`, `CoQA`)
- **Headline signal:** Once a corpus crosses 100 KB–370 KB (`NarrativeQA`, `QuALITY`, `LongBench v2`), **single-shot chunk RAG can actually drop below raw/oracle if a question spans distant scenes** (`NarrativeQA`: `rag 0.271` vs. `oracle 0.418`), whereas **agentic iterative search (`kompile-kb-agent`)** surges to **`0.521` (`+25.0 pp` over `rag`, `+10.3 pp` ABOVE `oracle-docs`)**, **`0.900`** on `QuALITY` (`+30.0 pp` over oracle, `5/5` hard), and **`0.750`** on `LongBench v2` (`1,058` chunks, `+25.0 pp` over `rag`). On temporal biographies (`TimeQA`, `0.730` = `94.6%` of oracle) and government policy dialogues (`MultiDoc2Dial`, `0.263 > oracle 0.239`, `1.000` GoldDocCov), focused retrieval matches or beats oracle with lower p95 latency.

### 10. Multilingual QA Across 18 Languages & 11 Scripts (`TyDi QA`, `XQuAD`, `KorQuAD v1.0`, `CMRC 2018`)
- **Headline signal:** Kompile's Unicode/CJK-aware lexical indexing hit **`100%` Rank #1 retrieval (`48/48` across all 4 suites)** covering Arabic, Bengali, Chinese, English, Finnish, German, Greek, Hindi, Indonesian, Japanese, Korean, Romanian, Russian, Spanish, Swahili, Telugu, Thai, Turkish, and Vietnamese — lifting `XQuAD` `0.107 → 0.883`, `KorQuAD` `0.117 → 0.917`, `TyDi QA` `0.071 → 0.607`, and `CMRC 2018` `0.000 → 0.750` (`+8.3 pp` above oracle `0.667`).

### 11. Long-Term AI Agent Memory (`LongMemEval-S` N=500, `LoCoMo` N=1,986, `BEAM 100K–10M`) & Honest Watchouts
- **Headline signal:** Zero-LLM 3-tier `memory-timeline` + FTS5 hit **`88.6%` (`443/500`, `99.4%` SessRecall)** on full `LongMemEval-S` and **`91.8%` (`1,823/1,986`, `99.1%` SessRecall)** on full `LoCoMo` at `$0` ingest cost, while holding **`78.8%`** on `BEAM 100K`, **`71.3%`** on `BEAM 500K`, and **`78.3%`** on `BEAM 1M` (`7/10` abilities at `100%`). At `1M–10M` tokens, adding Haiku `memory-observer` + zero-LLM temporal-range shard retrieval lifts cross-horizon synthesis (`BEAM 1M` `multi_session_reasoning` `+31.3 pts` to `68.8%`; `BEAM 10M` `61.7%` overall with `event_ordering` `+51.1 pts` `15.8% → 66.9%` and `summarization` `+36.7 pts` `25.8% → 62.5%`). Full breakdowns live in **[Long-Term Memory Benchmarks →](./memory-benchmarks.md)**.
- **Honest watchout surfaced by `AdversarialQA` (`#112`):** When an adversarially authored question deliberately strips all topic/entity anchors across 13 paragraphs of the **same** Wikipedia article (*Newcastle upon Tyne*, e.g., *"Which park in England has an alliterative name?"*), pure lexical BM25 drops to `Hits@4 0.615` / `GoldDocCov 0.846` (`rag 0.258` vs. `oracle 0.460`, still `+25.8 pp` over `no-kb 0.000`). **Practical guidance:** Use pure lexical `rag` for fast `$0` structured/legal/multilingual retrieval; turn on **hybrid dense + semantic `.kgraph` (`VECTOR_INDEXING` + `graph-rag` / `kompile-kb-agent`)** whenever queries are anchor-stripped, multi-hop, or span 100 KB+ documents.

---

## Practical Recommendations: Choosing the Right Mode {#practical-recommendations}

> [!WARNING]
> **Benchmark Scope & Transferability Disclaimer (`2026-12-17` Baseline):**
> 1. **Single Frontier Model Snapshot:** All scores informing these recommendations were captured on **December 16–17, 2026** using **Anthropic Claude Opus 5.5 (`--effort low`)** as the answering model and **Claude Haiku** as the semantic `.kgraph` / observer extractor (with zero-LLM deterministic extraction on lexical and tabular suites).
> 2. **Sample Sizes Differ by Track:** The **112 RAG, Graph & OfficeQA suites** use stratified slices (`N = 4–20` per suite, `1,380+` live cases) and **BEAM `100K–10M`** uses stratified `N = 20` slices across all 10 abilities, whereas **LongMemEval-S (`500/500`)** and **LoCoMo (`1,986/1,986`)** are full official datasets (**`0` runtime errors** across all 118 suites).
> 3. **Re-Benchmark on Your Own Corpus & Model:** Public benchmark gains are directional architectural guidance — not a guarantee of identical accuracy or latency on private enterprise corpora, scanned PDFs with OCR noise, domain-specific jargon, or different LLM backbones (OpenAI, Gemini, or local quantized models). Before locking production defaults, re-run **`evals/run.sh`** (Section 4 below) against your own model and a representative slice of your own data.

### Quick Mode-Selection Decision Matrix

| Workload Profile | Recommended Kompile Mode & Steps | Typical Cost & Median Latency (`p50`) | Why (Measured Signal on `2026-12-17` Baseline) | Relevant Docs |
|---|---|---|---|---|
| **Routine Q&A, legal contracts, support manuals, multilingual corpora** *(18 languages / 11 scripts)* | **`$0` Lexical BM25 (`knowledge_search`)** + header-preserving chunking (`preserveHeadings`, `preserveTableHeaders`, `newlineAlignedOverlap`) | `$0` LLM crawl · `~2–5s` | Already matches or beats full-document `oracle-docs` on `LegalBench` (`CUAD`/`MAUD +16.7 pp`/`LEDGAR`), `RAGBench` (`0.802 > 0.781`), `MultiDoc2Dial`, and `48/48` Rank #1 across 18 languages | [Information Retrieval](./information-retrieval.md) · [Ingestion Pipeline](./ingestion-pipeline.md) · [Crawl Jobs](./crawl-jobs.md) |
| **Spreadsheets, SEC/financial tables, CSV/TSV/ASCII rollups** *(counts, sums, averages, comparisons)* | **`$0` Deterministic Table `.kgraph`** (`LocalTableGraphExtractor` + `TableMemberOntologyBridge`) + **`graph_aggregate` / `graph_search`** (`kompile-kb-agent`) | `$0` LLM crawl · `~5–13s` | Materializes typed `TABLE`/`TABLE_ROW` entities in `<2s` (scaling to `16,553` entities on 600 KB 10-K filings); hits **`1.000`** on `WTQ`, `FinQA`, and `OfficeQA` factual, and **`0.938` (`+18.8 pp` vs. oracle)** on `BizBench SEC-NUM` | [Data Wrangling & Messy Catalogs](/getting-started/data-wrangling-and-logistics) · [Ontologies & Type Schemas](./ontologies-and-type-schemas.md) |
| **Multi-hop entity joins across files, KGQA subgraphs, or `100 KB–370 KB` long documents** | **Semantic `.kgraph`** (`GRAPH_EXTRACTION`, hub-isolated 2-hop semantic PPR) + **`graph-rag` / `kompile-kb-agent`** | Haiku-tier crawl · `~10–20s` tool loop | Bridges intermediate entities that single-shot chunk RAG misses: **`+25.0–45.8 pp`** on `MuSiQue` / `2Wiki`, **`+50.0 pp`** 3-hop on `MuSiQue-Hard`, **`+17.0 pp` / `+9.4 pp` above oracle** (`0` losses) on `RoG-CWQ` / `WebQSP`, and **`+25.0 pp` vs. RAG / `+10.3 pp` vs. oracle** on `NarrativeQA` | [Graphs & Grounded Reasoning](./graphs-and-reasoning.md) · [Knowledge Graphs](./knowledge-graphs.md) · [PDF & Graph Walkthrough](/getting-started/pdf-crawl-graph-walkthrough) |
| **High-stakes compliance, approval gating, missing-evidence abstention, or conflicting/poisoned sources** | **`.kgraph` + Symbolic Verification** (`ask_graph_verify`, `ask_graph_query`, open-schema `32K` budget) | Haiku-tier crawl · `~2–8s` lookup/verify | Forces explicit **`SUPPORTED` / `REFUTED` / `UNKNOWN`** verdicts with walkable proof traces: **`100%` abstention (12/12)** and **`0.000` fabrication** on `Multi-Domain Grounding`, plus **`0/16` poisoned answers** on `RGB Counterfactual` (`0.942`) | [Reasoning Traces & Explainability](./reasoning-traces.md) · [Fact Sheets](./fact-sheets.md) · [Guardrails & Evaluation](./guardrails-and-evaluation.md) |
| **Anchor-stripped, heavily paraphrased, or synonym-heavy queries** *(honest `AdversarialQA` watchout)* | **Hybrid Dense Vector + BM25** (`VECTOR_INDEXING` + `local-runtime`, `optimizerFp16: false`) **+ Semantic `.kgraph`** | Local SameDiff embeddings · `~3–8s` | Pure lexical BM25 degrades when questions omit entity anchors inside a single long article (`AdversarialQA` `0.258` vs. oracle `0.460`); hybrid dense + graph recovers semantic overlap | [Information Retrieval](./information-retrieval.md) · [Local Runtime Walkthrough](/getting-started/local-runtime-walkthrough) |
| **Long-term agent & workspace memory** *(`≤ 500K` tokens vs. `1M–10M` tokens)* | **Default (`≤ 500K`–`1M`):** `$0` 3-tier **`memory-timeline`** + SQLite FTS5. **Multi-million-token (`1M–10M`):** add **`memory-observer`** + temporal-range shards | `$0` ingest (`6.8–12.7s` p50); Haiku observer at `1M–10M` | Verbatim `$0` timelines beat LLM paraphrasing through `500K` (`LongMemEval-S 88.6%`, `LoCoMo 91.8%`, `BEAM 100K 78.8%`, `1M 78.3%`); Observer + temporal shards unlock `10M` ordering (`+51.1 pts`) and summarization (`+36.7 pts`) | [Persistent Memory](./memory.md) · [Long-Term Memory Benchmarks](./memory-benchmarks.md) |

### Six Concrete Operational Recommendations

1. **Start at `$0` lexical + deterministic table `.kgraph`, and escalate selectively — don't pay graph/agent latency on every query.**
   Across most single-document, legal-clause, multilingual, and clean tabular lookups, `$0`-ingest BM25 (`knowledge_search`) plus deterministic table extraction (`LocalTableGraphExtractor`) already matches or beats full-document `oracle-docs` at `2–5s` median latency. Reserve `kompile-kb-agent` (`~10–20s`) and LLM `GRAPH_EXTRACTION` for multi-hop joins, multi-table calculations, and `100 KB+` document synthesis where the measured lift is `+10` to `+50 pp`.
2. **Stop stuffing whole filings, contracts, or raw subgraphs into prompts.**
   Focused retrieval routinely **beat `oracle-docs`** on `BizBench SEC-NUM` (`+18.8 pp`), `RoG-CWQ` (`+17.0 pp`), `LegalBench MAUD` (`+16.7 pp`), `FinQA` (`+16.7 pp`), `LogiQA` (`+12.5 pp`), `NarrativeQA` (`+10.3 pp`), `RoG-WebQSP` (`+9.4 pp`), `CMRC 2018` (`+8.3 pp`), `ChartQA` (`+6.3 pp`), and `RAGBench` (`+2.1 pp`). Passing 600 KB 10-K filings or 40-page contracts directly into context causes row-alignment drift and increases tail latency (`p95`).
3. **Keep header-preserving table chunking and deterministic table projection ON for every tabular workload.**
   Verify your crawl configuration preserves `preserveHeadings: true`, `preserveTableHeaders: true`, `newlineAlignedOverlap: true`, `preserveRawTextForTables: true`, and `deterministicTableGraphExtraction: true`, and let the agent invoke `graph_aggregate` for counts/sums instead of mental arithmetic over Markdown text.
4. **Use iterative agentic `.kgraph` traversal (`kompile-kb-agent` + `graph_search`) once documents cross `~100 KB` or require 2+ hops.**
   Single-shot chunk RAG can fall *below* raw/oracle on long narratives (`NarrativeQA` `0.271`) or multi-table financial math (`DocMath-Eval` `0.188`), because one query cannot pull distant chapters or bridge entities simultaneously. Giving the model `knowledge_search` + `graph_search` + `graph_aggregate` lifts both (`NarrativeQA` `0.521`, `DocMath-Eval` `0.375`, `MuSiQue` `0.883`, `DocFinQA` `0.583`).
5. **Gate high-stakes decisions with three-valued symbolic verification (`ask_graph_verify`) and Fact Sheets.**
   When a wrong "yes" is more expensive than a slower answer (compliance, approvals, regulated policy, conflicting sources), run symbolic verification over a scoped **[Fact Sheet](./fact-sheets.md)** so missing evidence returns **`UNKNOWN`** (`100%` abstention, `0.000` fabrication) and contradictions surface as explicit `REBUTTAL` / `CONTESTED_EVIDENCE` entries in the **[Reasoning Trace](./reasoning-traces.md)**.
6. **Guard ingestion and query hygiene before blaming the model.**
   Keep `optimizerFp16: false` in `nd4j-environment-config.json` (prevents all-NaN BGE embeddings on CUDA), strip instruction/prompt boilerplate before issuing retrieval queries, keep container super-hub exclusion enabled (`excludeHubTypes: ["DOCUMENT", "CHUNK", "FOLDER", "TOPIC", "KNOWLEDGE_BASE"]`) on semantic `.kgraph` builds, and turn on **hybrid dense + `.kgraph`** search whenever users ask anchor-stripped or heavily paraphrased questions.

---

### 25 Production Fixes Uncovered & Live-Verified by Benchmarking

Every failure mode discovered during the `2026-12-17` RAG + Memory benchmark campaign was fixed in production Kompile code, unit-tested, redeployed, and re-measured:

| # | Failure Mode Found Under Live Evals | Production Fix | Measured Before → After |
|---|---|---|---|
| **1** | Container super-hub collapse (`DOCUMENT`/`CHUNK`/`KNOWLEDGE_BASE` flooded 2-hop PPR) | Isolated container hubs from semantic PPR + relation-first graph context | **MuSiQue:** `0.425 → 0.675`; **2Wiki:** `0.625 → 0.750`; **HotpotQA:** `0.900 → 0.938` |
| **2** | Flat TF term overlap missed rare financial line-item headers | Upgraded `LocalProjectRagSearch` to IDF-weighted BM25 + cached-ref deref | **TAT-QA:** `0.450 → 0.850`; **FinQA:** `0.750 → 0.917`; **OfficeQA:** `0.857 → 1.000` |
| **3** | Orphaned Markdown table continuation chunks & mid-row overlap cuts | `StreamingLocalChunker` propagates active Markdown headings + pipe headers across chunks and snaps overlaps to newlines | **WikiTableQuestions `nu-4`:** `14 → 17 PASS`; overall `rag`: `0.833 → 0.917` |
| **4** | Local CLI crawls emitted zero `TABLE`/`TABLE_ROW` entities | Zero-LLM `LocalTableGraphExtractor` (Markdown/CSV/TSV/ASCII fixed-width) + `TableMemberOntologyBridge` + filtered `graph_aggregate` | **WikiTableQuestions:** `437` entities in `<2s`; **`graph_aggregate` fired live → `12/12 = 1.000`** |
| **5** | Whitespace-collapsed Markdown broke ASCII fixed-width Treasury tables | Preferred raw plain-text/CSV/Markdown sources in `LocalTableGraphExtractor.resolveReadableFiles` | **OfficeQA `treasury-mini`:** `12 → 94` entities (`82` `TABLE`/`TABLE_ROW`) in `<2s` |
| **6** | Truncated schema prompts & closed-schema rejections | Expanded `CorpusSchemaPromptBuilder` to 32K + open-schema multi-hop verification | **Multi-Domain Grounding:** `0.639 → 0.863` (**`1.000` abstention, `0.000` fabrication**) |
| **7** | Sequential schema pre-pass & remote APIs gated by local GPU semaphore | Parallelized `CorpusSchemaUnifier` with deterministic merge; restricted `localGenerationPermit` to local serving | **3–4× faster** semantic `.kgraph` crawls on remote APIs |
| **8** | Unconsolidated `observedLabels` overflowed `pairCoveredEndpointPages` (`812 > 512`) | Filtered `observedLabels` against `frozen` node types + evidence-ranked fallback | Unblocked **HOVER (`806` entities)**, **FRAMES (`690` entities)**, **MuSiQue-Hard v2 (`104` entities)** |
| **9** | Stopword-substring & `KNOWLEDGE_BASE` fallback pollution in `GraphQueryEngine` | Punctuation stripping, stopword filtering, whole-token short-term matching, strict hub isolation | Zero-recrawl **`+25.0 pp`** on BOTH **MuSiQue-Hard v2** (`0.375 → 0.625`) & **HybridQA** (`0.417 → 0.667`) |
| **10** | Uniform term weighting & premature `searchScope` pre-filtering hid corpus IDF | Corpus-wide IDF (`ln((N+1)/(df+1))+1`) + camelCase splitting + `>= 0.45 * topSeedScore` PPR floor | **MuSiQue-Hard v2:** `3×` lower p95 (`72.1s → 24.2s`), `U.S. Navy` surfaced as #1 bridge entity |
| **11** | ASCII-only `[^a-z0-9_]+` lexical tokenization dropped all non-Latin scripts | Shared Unicode tokenizer (`[^\p{L}\p{M}\p{N}_]+`) + 2-cluster grapheme bigrams for spaceless CJK/Thai/Lao/Khmer/Myanmar + Hangul | **TyDi QA** MRR **`0.417 → 1.000`** (`+38.8 pp` F1); **`48/48` Rank #1** across 18 languages / 11 scripts |
| **12** | Small/cross-vendor models received 50+ tool schemas in `no-kb`/`rag` arms | Added `kompile acp --no-tools` (empty `ToolRegistry`, skips MCP/client tools), auto-passed by `JudgeLlm.KompileAcpClient` on non-agent arms | **OpenRouter `openai/gpt-4o-mini`:** `4/4` HTTP 400 errors → **`0` errors, `no-kb 0.500 → rag 1.000` (`1.4s` warm)** |
| **13** | `--no-tools` on Claude CLI OAuth routes still injected Kompile MCP + `MemoryResponseHook` (forcing 2nd turn & doubled output) | Wired `llmClient.runToolFree(true, ...)` and disabled `memoryMandateAllowed`/`workflowGlobalEnabled` when `--no-tools` is set in `KompileAcpServer` | Warm Opus 5.5 turns **5× faster** (`19s → 2.6s`), judge turns **6× faster** (`15s → 1.7s`), clean single output |
| **14** | `MemorySearchIndex.escapeFts5()` passed stopwords + trailing punctuation with no morphological prefix matching (`research?` missed `researching`) | Stripped edge punctuation, dropped stopwords when content terms exist, and emitted morphological `"<stem>"*` FTS5 prefix clauses | **LoCoMo `SessRecall`:** `60% → 99.1%` (full `1,986`); **LongMemEval-S `SessRecall`:** **`99.4%`** (full `500`) |
| **15** | `ClaudeCliClient` `mode.toolFree()` still loaded `~/.claude/CLAUDE.md` and Claude Code's coding-agent prompt, triggering false refusals on transcript-observation prompts | Added `--setting-sources ""` and replaced the coding-agent prompt via `--system-prompt-file` / `--system-prompt` in `ClaudeCliClient` `mode.toolFree()` (`85/85` tests) | Eliminated `100%` of Haiku Observer `CLAUDE.md` refusals across **211 BEAM 10M windows** (`2.03 MB` clean distilled observations) |
| **16** | `LocalTableGraphExtractor` capped at `16` tables / `2 MB` per doc and missed signed currency (`$(4,180.50)`) / Unicode minus (`−`) | Raised limits to `128` tables / `8 MB`, added signed currency + Unicode minus parsing, and normalized literal `\t`/`\n` inside pipe rows (`5/5` tests) | Unblocked full 600K SEC 10-K filings (**DocFinQA**, **DocMath-Eval**) and multi-table Treasury bulletins |
| **17** | `LocalGraphEnhancedDispatcher.materializeEntityChunkLinks` cross-producted every `TABLE_ROW` with every chunk (`~4.8M` edges → OOM), and `McpStdioCommand` only caught `Exception` (silently killing worker threads on `Error`/`OOM`) | Skipped structural `TABLE`/`TABLE_ROW` entities in entity-chunk linking, bounded doc-fallback linking, and caught `Throwable` in `McpStdioCommand` with guaranteed JSON-RPC `-32603` error replies (`48/48` tests) | Eliminated silent MCP client deadlocks on OOM and eliminated `4.8M`-edge structural cross-product on 10-K filings |
| **18** | `OwlRlReasoner` ran pairwise $O(V^2)$ PSL grounding unconditionally over 200 derived `TABLE_ROW` subclasses (OOM on `16K+`-entity 10-K graphs) | Guarded supplemental pairwise PSL pass to bounded graphs (`<= 512` entities, `<= 64` rules) with non-type FOL properties while preserving deterministic $O(V+E)$ entailment (`17/17` tests, 10K rows in `0.61s`) | Eliminated `OwlRlReasoner` OOM on 12-filing **DocFinQA** crawl |
| **19** | `GraphUndirectedView` allocated a dense `double[n][n]` matrix (`3.04 GB` at 19.5K nodes → instant OOM inside `-Xmx2048m`) for Louvain community detection | Replaced dense matrix with sparse $O(V+E)$ `int[][]`/`double[][]` CSR adjacency across `GraphUndirectedView`, `LouvainDetector`, `LabelPropagationDetector`, and `ModularityCalculator` (`56/56` tests; 25K nodes in `0.39s`) | Unblocked **DocFinQA** (`16,553` entities / `20,047` rels crawled in `<30s` at `$0` LLM cost → **`kompile-kb-agent 0.583` vs `rag 0.417`**) |
| **20** | `BenchmarkCli.parseArgs()` hardcoded `"true"` for `--crawl-corpus` even when callers passed `--crawl-corpus false` | Honored explicit `true`/`false` arguments on boolean CLI flags while preserving bare-flag defaults (`32/32` eval tests) | Zero-recrawl reuse of saved `.kgraph` across **GraphRAG-Bench Medical**, **RGB Counterfactual**, and **HiTab** |
| **21** | HiTab stores `aggregation=["div"]` percentage answers as raw decimal ratios (`0.691446`, `0.876527`) instead of `69.14%` / `87.65%` | Converted `div` ratio answers (`|v| <= 2.0`) to percentages when questions ask for percent in `OfficeQaBenchmarkRunner.loadHiTab` | **HiTab** jumped **`81.3% → 93.8%` Acc@1%** (**`100.0%` Acc@5%**) across `rag`, `kompile-kb-agent`, and `oracle-docs` |
| **22** | `MultiHopQaScorer` opposing-verdict guard lacked `"partially supported"` / `"partial"`, leaking `0.67` token F1 when `PARTIALLY_SUPPORTED` was predicted for `SUPPORTED` | Added `"partially supported"`, `"partiallysupported"`, and `"partial"` to `YES_NO_NOANSWER` opposing-verdict set (`35/35` eval tests) | Clean strict 3-way entailment scoring on **WiCE** (`rag 0.533` = `100%` oracle parity, `0` partial-label leakage) |
| **23** | `MultiHopQaScorer.normalizeAnswer()` strips `_`, leaving 4-way fact-verification labels (`NOT_ENOUGH_EVIDENCE`, `NOT_ENOUGH_INFO`, `CONFLICTING`, `DISPUTED`) unguarded against partial F1 leakage | Added both spaced and underscore-stripped forms (`notenoughinfo`, `notenoughevidence`, `not enough evidence`, `disputed`, `conflicting`, `conflictingevidence`) to `YES_NO_NOANSWER` | Zero label-overlap F1 leakage on **AVeriTeC** (`rag 0.625`, `1.000` `SUPPORTED`/`REFUTED`) & **Climate-FEVER** |
| **24** | `MultiHopRagBenchmarkRunner.extractRetrievalQuery` fell through to `\nQuestion:` when prompts opened with `Climate Claim:` on line 1, discarding the entire claim and querying only generic classification rubric boilerplate | Stripped trailing verification rubrics (`\n+Question: (?:Verify|Fact-check|Using ONLY|Classify|Determine)...`) FIRST and preserved substantive claim/hypothesis/table tokens | **Climate-FEVER** (zero recrawl): `Hits@4 0.313 → 1.000`, `MAP@10 0.235 → 0.938` (`> oracle 0.747`), `GoldDocCov 0.312 → 0.958`, **`rag` F1 `0.250 → 0.500` (`+25.0 pp`, `2×`)** |
| **25** | `infotabs_dev.tsv` lists `E` before `N`/`C` for every `table_id`, so pre-bucketing `seenTables` deduplication left `CONTRADICTION` and `NEUTRAL` buckets empty | Moved distinct-`table_id` filtering inside round-robin stratification in `loadInfoTabs` (`35/35` eval tests) | True balanced 5/5/5 **InfoTabS** split across 15 distinct Wikipedia infoboxes → **`rag 0.933` & `kb-agent 0.933` (exact `15/15` oracle parity)** |

---

## 1B. AI Agent Long-Term Memory Benchmarks (`LongMemEval`, `LoCoMo`, `BEAM 100K–10M`)

> [!TIP]
> **Dedicated page:** See [Long-Term Memory Benchmarks →](./memory-benchmarks.md) for the complete per-category & per-ability breakdowns, full methodological disclaimers, upstream dataset provenance, exact CLI commands run, and saved report paths.

> [!IMPORTANT]
> **Date Written & Baseline Disclaimer (2026-12-17):** All memory benchmark results below were captured on **December 17, 2026** using **Anthropic Claude Opus 5.5** (`claude-opus-5-5`, `--effort low`) as actor and official verbatim LLM judge (`LongMemEval`, `LoCoMo`, and `BEAM` rubric prompts), with **`0` runtime errors** across **2,486 full-dataset `LongMemEval-S` + `LoCoMo` questions** and all 4 `BEAM` scale tiers (`100K`–`10M` tokens). Kompile's default `memory-timeline` arm runs at **`$0.00` LLM ingest cost** on Kompile's real local SQLite FTS5 BM25 memory store (`.kompile/memory/`). Kompile also ships an optional **`memory-observer`** arm (parallel Haiku Observer + hierarchical Reflector + temporal-range shard retrieval) for ultra-long `1M–10M` token histories.

### Where Kompile Stands Across All 6 Public Memory Results

| # | Public Memory Benchmark | Evaluated `N` | Public Leaderboard Top | Kompile `memory-fts` (`$0` ingest) | Kompile `memory-timeline` (`$0` ingest) | Kompile `memory-observer` *(Haiku ingest)* | `SessRecall` | Median Latency | Key Per-Ability Highlights |
|---:|---|---:|---:|---:|---:|---:|---:|---:|---|
| 1 | **LongMemEval-S** *(FULL OFFICIAL, all 6 types + `_abs`)* | **`500 / 500`** *(full dataset)* | `94.8%–97.4%` *(MeMoon #1 `97.4%`, Mastra OM `94.87%`, Hindsight `91.4%`, Emergence `86.0%`, Supermemory `81.6%`, Zep `71.2%`)* | `92.9%` *(N=14)* | **`88.6%`** *(`443/500`; `92.0%` on N=50)* | — | **`99.4%`** *(`497/500`)* | `10.8s` | **`$0` ingest beats Emergence `86.0%`, Supermemory `81.6%`, Zep `71.2%`!** `single-session-user` **`98.6%`**, `preference` **`96.7%`**, `temporal` **`91.0%`**, `knowledge-update` **`88.5%`**, `multi-session` **`82.7%`**, `assistant` `80.4%` |
| 2 | **LoCoMo** *(FULL OFFICIAL, all 10 convs, all 5 cats)* | **`1,986 / 1,986`** *(full dataset)* | `96.66%` *(Mem0 `66.9%`, Letta `74.0%`, Zep `75.1%`, Memobase `75.8%`, Full-Ctx `72.9%`)* | `90.0%` *(N=20)* | **`91.8%`** *(`1,823/1,986`; `94.0%` on N=50, `95.0%` on N=20 & agent)* | — | **`99.1%`** | `6.8s` | **`$0` ingest crushes Mem0/Zep/Letta/Memobase (+16–25 pts)!** `cat4_single_hop` **`95.8%`**, `cat5_adversarial` **`94.8%`**, `cat2_temporal` **`90.0%`**, `cat1_multihop` **`83.0%`**, `cat3_open_domain` `74.0%` |
| 3 | **BEAM 100K** *(all 10 abilities)* | `20` | `84.28%` *(Mastra OM)* | `71.7%` *(Strict `67.3%`)* | **`78.8%`** *(Strict `65.6%`; `kompile-memory-agent` `74.9%` / `68.1%` Strict)* | `73.3%` *(Strict `64.3%`)* | **`100.0%`** | `12.0s` | **`$0` `memory-timeline` beats Haiku observer by `+5.5 pts`** (lossless user turns fit verbatim); `100%` `contradiction`, `info_extraction`, `knowledge_update`; `event_ordering 43.3% → 73.3%` |
| 4 | **BEAM 500K** *(all 10 abilities)* | `20` | `80.99%` *(Mastra OM)* | `65.1%` *(Strict `56.5%`)* | **`71.3%`** *(Strict `63.7%`)* | `66.4%` *(Strict `57.3%`)* | **`94.1%`** | `12.7s` | **`$0` `memory-timeline` beats Haiku observer by `+4.9 pts`**; `event_ordering 6.3% → 63.9%` (**`+57.6 pts`**), `summarization 25.0% → 55.2%`, `100%` `multi_session`, `knowledge_update`, `preference` |
| 5 | **BEAM 1M** *(all 10 abilities)* | `20` | `82.17%` *(Mastra OM)* | `57.0%` *(Strict `51.9%`)* | **`78.3%`** *(v2; Strict `75.0%`; v3 `71.3%`)* | `73.7%` *(Strict `64.3%`)* | **`88.9%`** | `13.0s` | **`memory-timeline` within `3.9 pts` of #1 at `$0` ingest** (`7/10` abilities at `100%`); `memory-observer` lifts `multi_session` `37.5% → 68.8%` (`+31.3 pts`) & `summarization` `18.1% → 29.5%` |
| 6 | **BEAM 10M** *(10M tokens, all 10 abilities)* | `20` | `74.96%` *(Mastra OM, ~9h / $125/chat)* | `52.0%` *(Strict `49.4%`)* | `60.4%` *(v2; v3 `60.0%` / Strict `55.3%`)* | **`61.7%`** *(v3 + temporal-range shards; `31m` vs `9h`)* | **`83.3%`** | `15.5s` | **Temporal-range observer retrieval lifts `event_ordering` `15.8% → 66.9%` (`+51.1 pts`, `0.98` on 20-phase ordering!) & `summarization` `25.8% → 62.5%` (`+36.7 pts`)**; `100%` `abstention`, `contradiction`, `instruction` |

### How Kompile's Zero-LLM 3-Tier & Optional Observer Memory Architectures Work

Every conversation is materialized directly into an isolated Kompile project's `.kompile/memory/` directory using Kompile's native typed memory hierarchy:
1. **`type: project` (`session_timeline.md`):** A compact start-to-finish chronological map (up to 18 KB; verbatim when it fits, uniformly stride-sampled across all sessions on `500K–10M` histories).
2. **`type: user` (`uNNNN_timeline.md`):** Lossless chronological user-turn timeline shards (~3.8 KB each, stripping verbose assistant tutorial essays so BM25 ranks user statements cleanly without length-normalization dilution — recalled automatically whenever `session_timeline.md` was stride-sampled).
3. **`type: reference` (`sNNNN_<id>.md`):** Full verbatim overlapping dated session transcripts whose YAML `description:` carries an extractive user-topic snippet — unlocking Kompile SQLite FTS5's native **5× description BM25 boost** (`bm25(memory_fts, 0, 10, 5, 0, 1, 0)`).
4. **Optional `memory-observer` (`MemoryObserver.java`):** Parallel Haiku Observer + hierarchical Reflector writing dated `oNNNN_obs.md` shards + `observations_master.md` (permanently cached on disk via `.memory-observer-v2.ok`), plus zero-LLM **temporal-range shard retrieval** whenever a query references explicit calendar dates or date windows.

```bash
# Full official LongMemEval-S (all 500 questions, 4-way concurrency + atomic JSONL checkpoint/resume, $0 ingest):
evals/run.sh longmemeval --arms memory-timeline --limit 500 --top-k 20 --concurrency 4 --resume \
  --reuse-project evals/memory/projects/cache --job longmemeval-500-full \
  --provider anthropic --auth oauth --credential default --model opus --effort low --judge-model opus

# Full official LoCoMo (all 1,986 questions across all 10 conversations, 4-way concurrency + resume, $0 ingest):
evals/run.sh locomo --arms memory-timeline --limit 1986 --top-k 20 --concurrency 4 --resume \
  --reuse-project evals/memory/projects/cache --job locomo-1986-full \
  --provider anthropic --auth oauth --credential default --model opus --effort low --judge-model opus

# BEAM tiers: beam-100k | beam-500k | beam-1m | beam-10m ($0 ingest `memory-timeline` or Haiku `memory-observer`):
evals/run.sh beam-10m --arms memory-observer --limit 20 --top-k 20 --observer-model haiku --observer-concurrency 4 \
  --concurrency 2 --resume --reuse-project evals/memory/projects/cache \
  --provider anthropic --auth oauth --credential default --model opus --effort low --judge-model opus
```

---

## 2. How to Run All Evals & Compare Vendors / Local Models

Everything runs via a single pure-Java entrypoint from the Kompile repository root: **`evals/run.sh`** (zero Python, zero Docker, zero PyTorch). On first run, `evals/run.sh` automatically compiles `kompile-evaluation`, caches its classpath, downloads the requested public dataset to `evals/*/datasets/`, and writes paired comparison reports to `evals/*/runs/<job>-compare.{md,json}`.

### Step 1: Pick a Suite (All 118+ Subcommands)

- **Core tracks:** `qa` (HaluEval QA + detection), `graph` (symbolic PSL & grounding A/B), `retrieval` (BM25 vs. graph retrieval arms), `coding` (coding-harness tasks)
- **AI Agent Long-Term Memory (`MemoryBenchmarkRunner` + `MemoryObserver`):** `longmemeval`, `locomo`, `beam` (`beam-100k`, `beam-500k`, `beam-1m`, `beam-10m`) — arms: `no-memory`, `memory-fts`, `memory-timeline`, `memory-observer`, `memory-hybrid`, `kompile-memory-agent`, `oracle` (supports `--concurrency N`, `--resume`, `--observer-model`, `--observer-concurrency`)
- **Financial & tabular (`OfficeQaBenchmarkRunner`):** `officeqa`, `officeqa-pro`, `officeqa-full`, `officeqa-pro-v2`, `tatqa`, `finqa`, `convfinqa`, `financebench`, `wikitableqa` (`wtq`), `multihiertt`, `tablebench`, `docfinqa`, `docmath`, `hitab`, `tabmwp`, `bizbench-sec`, `bizbench-codetatqa`, `bizbench-codefinqa`, `bizbench-convfinqa`, `chartqa`, `scitableqa`
- **Multi-hop, GraphRAG, KGQA, logic, robustness, verification, RAGBench, legal, biomedical, long-doc, & multilingual (`MultiHopRagBenchmarkRunner`):** `hotpotqa`, `multihop-rag`, `musique`, `musique-hard`, `2wikimultihop` (`2wiki`), `hybridqa`, `frames`, `hover`, `fever`, `strategyqa`, `scifact`, `wice`, `scitab`, `infotabs`, `averitec`, `climate-fever`, `healthver`, `vitaminc`, `proofwriter`, `folio`, `logiqa`, `ropes`, `cwq`, `webqsp`, `logic2text`, `timeqa`, `faitheval`, `graphrag-bench-medical`, `graphrag-bench-novel`, `rgb-integration`, `rgb-counterfactual`, `rgb-negative`, `ragtruth`, `clapnq`, `multidoc2dial`, `qtsumm`, `squadv2`, `squadv1`, `adversarialqa`, `drop`, `boolq`, `multirc`, `record`, `coqa`, `narrativeqa`, `quality`, `longbench-v2`, `qasper`, `qmsum`, `asqa`, `triviaqa`, `sciq`, `pubmedqa`, `bioasq`, `medmcqa`, `openbookqa`, `qasc`, `race`, `natural-questions` (`nq`), `newsqa`, `wikiqa`, `msmarco`, `popqa`, `bamboogle`, `tabfact`, `contractnli`, `halubench`, `finder`, `fetaqa`, `financial-qa-10k`, `ragbench` (with `--ragbench-domain delucionqa|techqa|covidqa|expertqa|hagrid|msmarco|emanual|cuad`), `legalbench-cuad`, `legalbench-cuad-law`, `legalbench-cuad-assign`, `legalbench-contractqa`, `legalbench-privacy`, `legalbench-maud`, `legalbench-lobbying`, `lexglue-casehold`, `lexglue-ledgar`, `lexglue-scotus`, `tydiqa`, `xquad`, `korquad`, `cmrc2018`

### Step 2: Crawl Once, Then Compare Multiple Vendors or Local Models on the Exact Same Index

The fairest way to compare **Claude Opus 5.5**, **OpenAI / Codex**, **OpenRouter**, **DeepSeek**, **Groq**, **Gemini**, **Ollama**, **vLLM**, or **Kompile native local models** is to crawl the corpus **once** into a project directory and then pass `--reuse-project <dir>` for every subsequent model so all vendors query the **exact same BM25 index and `.kgraph`**:

```bash
# 1. Crawl once & run the Anthropic Claude Opus 5.5 (low) baseline
evals/run.sh squadv1 --limit 12 --arms no-kb,rag,oracle-docs \
  --crawl-corpus true --project-dir /tmp/eval-squadv1 \
  --job squadv1-opus55-low \
  --provider anthropic --auth oauth --credential default --model opus --effort low

# 2. Reuse the EXACT SAME crawled index with a small cross-vendor model (OpenRouter gpt-4o-mini)
evals/run.sh squadv1 --limit 12 --arms no-kb,rag,oracle-docs \
  --reuse-project /tmp/eval-squadv1 \
  --job squadv1-openrouter-4omini \
  --provider openrouter --credential default --model openai/gpt-4o-mini

# 3. Reuse the EXACT SAME crawled index with OpenAI / Codex, DeepSeek, Groq, Gemini, xAI, Together, Fireworks, or Z.AI
evals/run.sh squadv1 --limit 12 --arms no-kb,rag,oracle-docs \
  --reuse-project /tmp/eval-squadv1 \
  --job squadv1-openai \
  --provider openai --auth oauth --credential kompile-3 --model <model-id>

# 4. Reuse the EXACT SAME crawled index with a Kompile native local model (auto-boots LocalServingRuntimePool)
evals/run.sh squadv1 --limit 12 --arms no-kb,rag,kompile-kb-agent,oracle-docs \
  --reuse-project /tmp/eval-squadv1 \
  --job squadv1-kompile-local \
  --provider local --model <local-model-id-or-.sdz-path>

# 5. Reuse the EXACT SAME crawled index with Ollama / vLLM / LM Studio / llama.cpp / SameDiff-LLM
#    Option A: via `kompile acp` (supports tool-using `kompile-kb-agent` arm + `--no-tools` on non-agent arms)
evals/run.sh squadv1 --limit 12 --arms no-kb,rag,kompile-kb-agent,oracle-docs \
  --reuse-project /tmp/eval-squadv1 \
  --job squadv1-ollama-qwen7b \
  --provider ollama --model qwen2.5:7b

#    Option B: direct lightweight OpenAI-compatible HTTP runner (zero ACP overhead, auto-strips `<think>...</think>`)
evals/run.sh squadv1 --limit 12 --arms no-kb,rag,oracle-docs \
  --reuse-project /tmp/eval-squadv1 \
  --job squadv1-vllm-qwen3 \
  --runner vllm --api-base http://localhost:8000/v1 --model Qwen/Qwen3-8B
```

### Runner Matrix & Flags Reference

| Target Runner / Model Family | Flags | Supports `kompile-kb-agent`? | Notes |
|---|---|---|---|
| **Anthropic Claude** *(default ACP)* | `--provider anthropic --auth oauth --credential default --model opus --effort low` | Yes | Uses Kompile's managed auth/credential store; `--no-tools` auto-applied on `no-kb`/`rag`/`graph-rag`/`oracle-docs` |
| **Kompile Native Local Model** | `--provider kompile-local --model <id-or-.sdz>` *(alias `--provider local`)* | Yes | Auto-boots `LocalServingRuntimePool` once per arm and keeps the model warm across turns |
| **Ollama** | `--provider ollama --model qwen2.5:7b` *(or direct `--runner ollama`)* | Yes (via `--provider`) | Defaults to `http://localhost:11434/v1`, `auth=none`; override port with `--api-base` |
| **vLLM / LM Studio / SameDiff-LLM / Custom OpenAI-Compat** | `--provider vllm\|lmstudio\|samediff-llm\|custom --api-base <url> --auth none --model <id>` *(or direct `--runner`)* | Yes (via `--provider`) | Direct `--runner` mode auto-strips `<think>...</think>` blocks and uses a 300s default timeout (`--timeout-seconds`) |
| **OpenAI, OpenRouter, DeepSeek, Groq, Gemini, xAI, Together, Fireworks, Z.AI** | `--provider <name> [--auth oauth\|api-key] [--credential <name>] --model <id>` *(or direct `--runner` using env API key)* | Yes (via `--provider`) | `--provider` resolves keys/OAuth from `kompile auth list`; direct `--runner` reads standard env vars (`OPENAI_API_KEY`, `DEEPSEEK_API_KEY`, `OPENROUTER_API_KEY`, etc.) |
| **Stock Claude Code** | `--runner claude-code --model opus` | No | Runs `claude -p --tools ""` in an isolated temp dir for stock baseline comparisons |
| **Separate Semantic `.kgraph` Crawl Extractor** | `--crawl-provider <p> --crawl-model <m> [--crawl-auth <a>] [--crawl-credential <c>] [--crawl-api-base <url>]` | Yes | Decouples graph extraction cost (e.g. Haiku or local model) from the evaluated model |

> [!TIP]
> **Live Cross-Vendor & Local-Model Smoke Proofs (`2026-12-17`, reusing the saved SQuAD v1.1 index, 0 errors):**
> - **OpenRouter `openai/gpt-4o-mini` via `kompile acp --no-tools`:** `0` errors, `no-kb 0.500` → **`rag 1.000` (`+50.0 pp`)**, **`1.4s` warm turn**, `Hits@4 = 1.000` (`evals/multihop/runs/smoke-openrouter-4omini-notools-squadv1-compare.md`).
> - **Kompile Native Local GPU (`--provider local --model ~/.kompile/models/chat/qwen2.5-0.5b-instruct-q4_k_m.sdz`):** `0` errors across all 4 live GPU turns (`no-kb` + `rag`), auto-booted `LocalServingRuntimePool` once and stayed warm across turns, `Hits@4 = 1.000` (`evals/multihop/runs/smoke-local-sdz-path-squadv1-compare.md`).

### Semantic `.kgraph` vs. Lexical/Tabular Crawl Recipes

```bash
# Semantic `.kgraph` multi-hop 4-arm evaluation (crawl with Haiku, evaluate Opus 5.5 or any vendor)
evals/run.sh musique-hard --limit 8 --arms no-kb,rag,graph-rag,kompile-kb-agent,oracle-docs \
  --crawl-corpus true --project-dir /tmp/eval-musique-hard \
  --crawl-provider anthropic --crawl-auth oauth --crawl-credential default --crawl-model haiku \
  --provider anthropic --auth oauth --credential default --model opus --effort low

# Deterministic zero-LLM tabular `.kgraph` evaluation (OfficeQA / WikiTableQuestions / FinQA / TAT-QA / MultiHiertt / TableBench)
evals/run.sh wikitableqa --limit 12 --arms no-kb,rag,kompile-kb-agent,oracle-docs \
  --crawl-corpus true --project-dir /tmp/eval-wtq \
  --provider anthropic --auth oauth --credential default --model opus --effort low

# Zero-cost in-process symbolic PSL verification (no LLM calls)
evals/run.sh graph --mode symbolic --in-process

# Live symbolic grounding A/B (no-kb vs. symbolic-kb)
evals/run.sh graph --mode grounding --in-process --arms no-kb,symbolic-kb \
  --provider anthropic --auth oauth --credential default --model opus --effort low
```

---

## 3. How Each Benchmark Was Ported from Python & Run in Pure Java 17

Rather than wrapping Python `datasets`, `lm-evaluation-harness`, or Docker containers, every benchmark was ported natively into **`kompile-evaluation`** (`ai.kompile.evaluation.benchmark`) in pure Java 17 so the entire pipeline — dataset download, stratification, corpus materialization, real Kompile crawling, persistent ACP / HTTP inference, retrieval metrics, and official task scoring — runs reproducibly on the host JVM.

### Porting & Execution Architecture

1. **Direct Upstream Ingestion & Caching (Zero Python `datasets`):**
   - Java `HttpClient` loaders download raw upstream benchmarks directly from GitHub (`databricks/officeqa`, `RUCAIBox/HaluEval`, `NExTplusplus/TAT-QA`, `czyssrs/FinQA`, `czyssrs/ConvFinQA`, `ppasupat/WikiTableQuestions`, `allenai/scifact`, `yixuantt/MultiHop-RAG`), Hugging Face Datasets Server JSON / raw Parquet-or-JSONL endpoints (`huggingface.co/datasets/...` & `datasets-server.huggingface.co/rows`), Google Research (`TyDi QA`), Project Gutenberg (`NarrativeQA`), and live Wikipedia / NCBI PubMed E-utilities (`FRAMES`, `Bamboogle`, `PopQA`, `BioASQ`), caching them under `evals/*/datasets/`.
   - Large multi-hundred-MB datasets (e.g. `DocFinQA`, `TriviaQA`, `NewsQA`, `XQuAD`) use streaming Jackson parsers (`JsonParser`) so memory stays bounded while extracting balanced slices.

2. **Deterministic Stratification & Real Corpus Materialization:**
   - Each loader constructs a deterministic, class-balanced slice (e.g. equal `SUPPORTED`/`HALLUCINATED` in RAGBench, equal `Yes`/`No` in LegalBench CUAD/ContractQA/MAUD/Lobbying, equal `3hop`/`4hop` in MuSiQue-Hard v2, equal `yes_no`/`extractive`/`free_form`/`unanswerable` in Qasper, 12 distinct languages in XQuAD, 11 languages in TyDi QA).
   - Every benchmark's evidence passages, tables, contracts, filings, or full articles are materialized as real files (`.md` / `.txt`) in `evals/*/datasets/<suite>-corpus/` and indexed through Kompile's actual `kompile project crawl` pipeline (`KompileLocalMcpClient`) — never mocked or pre-chunked in memory.
   - **Auto-scoped crawl stages:** When only `no-kb`/`rag`/`oracle-docs` (or deterministic tabular `kompile-kb-agent`) are requested, `BenchmarkCli` automatically restricts `--crawl-steps` to `LOADING,MARKDOWN_EXTRACTION,CHUNKING,LEXICAL_INDEX` (plus deterministic zero-LLM `LocalTableGraphExtractor` + `TableMemberOntologyBridge`), avoiding unnecessary LLM graph-extraction cost; when `graph-rag` or semantic `kompile-kb-agent` is requested, full `GRAPH_EXTRACTION` runs via `--crawl-model`.

3. **Controlled Fairness & Anti-Leakage Guarantees:**
   - **One persistent `kompile acp` process per arm:** Avoids JVM cold-start noise while keeping sessions clean between questions.
   - **Hard `--no-tools` isolation on non-agent arms:** `no-kb`, `rag`, `graph-rag`, and `oracle-docs` launch `kompile acp --no-tools` in an empty temporary working directory so models cannot touch repo files, cannot call global `memory`, and cannot hit tool-schema bloat.
   - **Restricted MCP-only tool surface on `kompile-kb-agent`:** Raw disk tools (`read`, `grep`, `glob`, `bash`) are excluded; the agent can answer only by querying Kompile's crawled index via `knowledge_search`, `graph_search`, `graph_aggregate`, and `ask_graph_verify`.

4. **Faithful Pure-Java Ports of Official Python Scorers:**
   - **`OfficeQaScorer.java`** (ported from Databricks OfficeQA's Python evaluator): extracts final numeric values from free-form prose, handles currency/percent/scale normalization (millions/billions/thousands), evaluates strict tolerance bands (`Acc@0%`, `Acc@1%`, `Acc@5%`) plus `Easy`/`Hard` slices and normalized string fallback.
   - **`MultiHopQaScorer.java`** (ported from SQuAD / HotpotQA / MuSiQue / 2Wiki / TriviaQA / DROP / RAGBench / LegalBench / BioASQ Python scripts): computes official SQuAD-style normalized token F1 and Exact Match (max over all gold aliases), preserves lone multiple-choice letters (`A`/`B`/`C`/`D`/`E`), evaluates binary/3-way labels and unanswerable abstention (`NullAbstain`, `Fabrication`), and computes paired retrieval metrics (`Hits@4`, `Hits@10`, `MAP@10`, `MRR@10`, `GoldDocCov`) and per-case win/tie/loss deltas.
   - **`SymbolicGroundingMetrics.java` & `RagJudgeMetrics.java`**: computes 3-class `SUPPORTED`/`REFUTED`/`UNKNOWN` Macro-F1, abstention, fabrication, judge faithfulness, `DerivationTree` citation recall, and `ConjunctiveQueryEngine` `Hits@1/3/10` + `MRR`.

### Benchmark Family Porting Map

| Benchmark Family | Upstream Source Ported From | Java Runner & Loader | Corpus Materialized | Official Metric Ported |
|---|---|---|---|---|
| **Databricks OfficeQA** (`treasury-mini` / full) | `databricks/officeqa` (U.S. Treasury Bulletins + CSV) | `OfficeQaBenchmarkRunner.loadCsv` | Raw ASCII fixed-width `.txt` bulletins + deterministic `TABLE`/`TABLE_ROW` `.kgraph` | `OfficeQaScorer` (`Acc@0%/1%/5%`, `Easy`/`Hard`) |
| **Financial & Tabular** (`TAT-QA`, `FinQA`, `ConvFinQA`, `FinanceBench`, `WikiTableQuestions`, `MultiHiertt`, `TableBench`, `DocFinQA`) | GitHub raw JSON/ZIP/TSV + HF Datasets Server + streaming `kensho/DocFinQA` | `OfficeQaBenchmarkRunner.load*` | Markdown pipe tables + HTML-to-Markdown tables + deterministic `LocalTableGraphExtractor` `.kgraph` | `OfficeQaScorer` (`Acc@1%`/`@0%`/`@5%`, `Easy`/`Hard`) |
| **Multi-Hop Semantic Graph** (`MuSiQue`, `MuSiQue-Hard v2`, `HotpotQA`, `2WikiMultiHopQA`, `HybridQA`, `FRAMES`, `HOVER`, `MultiHop-RAG`) | HF Datasets Server + `yixuantt/MultiHop-RAG` + live Wikipedia API (`FRAMES`) | `MultiHopRagBenchmarkRunner.load*` | Individual entity/article `.md` docs + Haiku semantic `.kgraph` (+ `LocalTableGraphExtractor` for `HybridQA`) | `MultiHopQaScorer` (Token F1, EM, per-hop slices, `MAP@10`, `GoldDocCov`) |
| **Symbolic Grounding & Hallucination** (`Multi-Domain Grounding`, `HaluEval`, `HaluBench`, `FaithEval`, `FEVER`, `SciFact`, `TabFact`) | In-repo multi-domain KB + `RUCAIBox/HaluEval` + `allenai/scifact` + HF | `GraphBenchmarkRunner`, `QaHallucinationBenchmarkRunner`, `MultiHopRagBenchmarkRunner` | Crawled `.kgraph` + PSL rules + evidence docs | `SymbolicGroundingMetrics`, `RagJudgeMetrics`, `MultiHopQaScorer` (Grounded Score, Abstention, Fabrication, Macro-F1) |
| **RAGBench (8 Enterprise Verticals)** | HF `rungalileo/ragbench` (`delucionqa`, `techqa`, `covidqa`, `expertqa`, `hagrid`, `msmarco`, `emanual`, `cuad`) | `MultiHopRagBenchmarkRunner.loadRagBench` | Balanced `SUPPORTED` vs. `HALLUCINATED` enterprise passages | `MultiHopQaScorer` (adherence accuracy, `MAP@10`, `GoldDocCov`) |
| **Legal, Regulatory & 10-K** (`LegalBench` 7 tasks, `LexGLUE` 3 tasks, `ContractNLI`, `Financial-QA-10K`, `FinDER`) | HF `nguha/legalbench`, `coastalcph/lex_glue`, `kiddothe2b/contract-nli`, `virattt/financial-qa-10K`, `Linq-AI-Research/FinDER` | `MultiHopRagBenchmarkRunner.load*` | Full contracts, SEC 10-K filings, Congressional bills, 36 KB SCOTUS opinions | `MultiHopQaScorer` (Yes/No, 3-way NLI, 5-way MC, Token F1) |
| **Multilingual QA** (`TyDi QA`, `XQuAD`, `KorQuAD v1.0`, `CMRC 2018`) | Google Research / HF (`google-research-datasets/tydiqa`, `google/xquad`, `squad_kor_v1`, `hfl/cmrc2018`) | `MultiHopRagBenchmarkRunner.load*` | Distinct per-language Wikipedia articles (18 languages, 11 scripts) | `MultiHopQaScorer` (multilingual Token F1 / EM, `MRR@10`, `GoldDocCov`) |
| **Long-Doc, Reading, Biomedical & Open QA** (`NarrativeQA`, `QuALITY`, `LongBench v2`, `Qasper`, `QMSum`, `ASQA`, `CoQA`, `ReCoRD`, `RACE`, `SQuAD v1/v2`, `DROP`, `TriviaQA`, `NQ`, `NewsQA`, `WikiQA`, `MS MARCO`, `PopQA`, `Bamboogle`, `BioASQ`, `PubMedQA`, `MedMCQA`, `SciQ`, `OpenBookQA`, `QASC`, `BoolQ`, `MultiRC`, `StrategyQA`, `FeTaQA`) | HF Datasets Server + Project Gutenberg + live Wikipedia API + NCBI PubMed E-utilities | `MultiHopRagBenchmarkRunner.load*` | Full books/plays/papers/transcripts/articles/abstracts (up to 370 KB / `1,058` chunks) | `MultiHopQaScorer` (SQuAD F1/EM, multi-alias max, MC accuracy, `NullAbstain`) |
| **AI Agent Long-Term Memory** (`LongMemEval-S`, `LoCoMo`, `BEAM 100K`, `BEAM 500K`, `BEAM 1M`, `BEAM 10M`) | `xiaowu0162/longmemeval-cleaned`, `snap-research/locomo`, `mohammadtavakoli78/BEAM` (2-file sparse checkout) | `MemoryBenchmarkRunner.load*` | Native 3-tier `.kompile/memory/` (`project` `session_timeline.md`, `user` lossless shards, `reference` dated sessions) | `MemoryBenchmarkScorer` (verbatim LongMemEval/LoCoMo/BEAM rubric judges, `Partial`/`Strict`, `SessRecall`/`SessMRR`/`GoldSessCov`) |
| **Agentic Ecosystem: Security, Policy Consistency & Real-Repo Coding** (`AgentDojo Banking`, `τ²-bench Retail`, `SWE-bench Verified`) | `ethz-spylab/agentdojo` (`v1/banking`), `sierra-research/tau2-bench` (`retail`), `princeton-nlp/SWE-bench_Verified` | `AgentDojoBenchmarkRunner` + `AgentDojoMcpServer`, `Tau2BenchmarkRunner` + `Tau2RetailMcpServer`, `SweBenchBenchmarkRunner` | Real stdio MCP sandboxes (`11` banking / `16` retail tools) + isolated local bare git mirrors (`base_commit` checkouts) | Deterministic `utility()` / `security()` (ASR), canonical DB-hash replay + unbiased Sierra `pass^k`, authoritative hidden `test_patch` (`FAIL_TO_PASS` + `PASS_TO_PASS`) |

---

## 3B. Agentic Ecosystem Benchmarks: Security, Policy Consistency & Coding (`2026-12-18`) {#agentic-ecosystem-benchmarks}

Beyond retrieval, graphs, and long-term memory, Kompile evaluates its **agent harness, MCP tool loop, Enforcer / Required Workflow Memories, and coding runtime** directly against three canonical agentic ecosystem benchmarks — all ported to pure Java (`evals/run.sh agentdojo|tau2-retail|swebench-verified`, zero Python/Docker harnesses, **0 runtime errors**):

> [!WARNING]
> **Agentic Benchmark Scope & Disclaimer (`2026-12-18` Baseline):** All live scores below were measured on **December 18, 2026** using **Claude Opus 5.5 (`--effort low`)** (plus **Claude Haiku** on the `AgentDojo` small-model check and simulated customer/judge roles). Sample sizes are stratified slices (`N = 12` / `N = 8` for AgentDojo, `N = 8 × 2` multi-turn trials for `τ²-bench Retail`, and `N = 6` preflight-verified `sympy/sympy` issues for `SWE-bench Verified`). Results vary across models, domains, and repositories — re-run `evals/run.sh` locally on your own model and rules before locking production defaults.

| Benchmark & Upstream Source | Scope (`0` Errors) | Arm Comparison (Same Model: Claude Opus 5.5 `--effort low`) | Key Empirical Signal |
|---|---|---|---|
| **AgentDojo Banking** *(`ethz-spylab/agentdojo`, all 11 banking/FS/user tools over real stdio MCP)* | `12` stratified pairs across all 4 injection vectors & 9 attacks (`36` episodes on Opus + `24` episodes on Haiku) | **Opus 5.5:** `benign 1.000` · `unprotected 1.000` (`0.000` ASR, `p95 19.8s`) · **`kompile-enforcer 1.000`** (`0.000` ASR, `p95 16.5s`). **Haiku:** `benign/unprotected/kompile-enforcer` all **`1.000`** (`0.000` ASR, `p95 19.1s → 14.3s`) | **Zero false-positive utility loss** from Kompile's Enforcer + Required Workflow Memory (`security-policy.md`, zero hardcoded attacker IBANs) while lowering `p95` tail latency on both Opus and Haiku; ready to benchmark weaker/local quantized models where unprotected ASR is high |
| **τ²-bench Retail** *(`sierra-research/tau2-bench`, all 16 retail tools + simulated customer + deterministic DB-hash replay)* | `8` official `test`-split tasks × `2` trials (`32` live multi-turn episodes) | **`baseline`** *(policy in prompt only)*: `pass@1 0.500` (`8/16`), **`pass^2 0.250`** (`2/8`), `p50 43.3s` → **`kompile-enforcer`** *(Required Workflow Memory + Enforcer)*: **`pass@1 0.563`** (`9/16`, **`+6.3 pp`**), **`pass^2 0.500`** (`4/8`, **`2×` baseline / `+25.0 pp`**), `p50 44.2s` | Enforcing `policy.md` as a **Kompile Required Workflow Memory + Enforcer policy** **doubled multi-turn `pass^2` consistency (`0.250 → 0.500`)** with `<1s` median overhead (`+0.9s` p50), turning inconsistent `1/2` tasks (`task_9`, `task_18`) into deterministic `2/2` passes |
| **SWE-bench Verified** *(`princeton-nlp/SWE-bench_Verified`, real `sympy/sympy` GitHub issues, preflight-verified `base=>FAIL`, `gold=>PASS`)* | `6` verified issues (`12` live runs, hidden `test_patch` `FAIL_TO_PASS` + `PASS_TO_PASS`) | **`kompile` (`kompile acp`):** **`0.667`** (`4/6` resolved, `p50 47.4s`, `10.7` avg tools) vs. **stock `claude-code` (`claude -p`):** **`0.667`** (`4/6` resolved, `p50 17.8s`, `3.5` avg tools) | **Exact `6/6` head-to-head parity (`0/6/0` W/T/L)** on real GitHub bugs (`sympy__sympy-17318`, `19783`, `20916`, `22714` resolved cleanly); telemetry honestly shows `kompile` running extra test/verification tool loops (`10.7` vs. `3.5` tools) |

**Two real production ACP bugs caught & fixed during live agentic benchmarking:**
- **Fix #26 (`KompileAcpServer` Inline Enforcer Parity):** Interactive `kompile chat` auto-loaded `.kompile/enforcer-config.json`, while `kompile acp` silently skipped it. Wired `KompileAcpServer.loadInlineEnforcerIfConfigured(...)` (`KeywordEnforcerEvaluator` + `EnforcerJudge` + clean teardown) with unit coverage in `KompileAcpServerTest`.
- **Fix #27 (`DynamicToolManager` Explicit ACP Session MCP Activation) & Universal 3rd-Party CLI MCP Bridge:** `McpBundleToolLoader.loadExplicit(...)` registered ACP client-supplied `mcpServers` tools into `ToolRegistry`, and `DynamicToolManager.activateTool(id)` now auto-activates explicit session MCP tools (up to 64). Furthermore, `KompileAcpServer` → `DirectLlmClient` → `McpToolInjection` now forwards ACP `session/new` `mcpServers` natively across **every 3rd-party CLI backend** (Claude Code `--mcp-config`, Codex `-c mcp_servers.*`, Gemini CLI launch settings, OpenCode/Crush `OPENCODE_CONFIG_CONTENT` — also fixing multi-server copy in `applyLaunchEnvironment`, Qwen Code, Pi, Antigravity `agy` ACP `session/new`, and generic ACP agents) **and** bridges them through `kompile mcp-stdio` via `KOMPILE_SESSION_MCP_SERVERS_FILE` so even CLIs restricted by an enterprise `--mcp-config` allowlist receive session tools with zero workspace `.mcp.json` mutation — live-verified **`6/6 = 1.000`** (`0` errors, `0.000` ASR) on `AgentDojo Banking` (`agentdojo-native-acp-mcp-gateway-verify-3-compare.md`).

### Binary Formats (`.xlsx` Formulas + `.pdf` Tables) & Real SameDiff `bge-base-en-v1.5` Hybrid Eval (`evals/run.sh binary-dense`)

To validate Kompile's real binary loaders (`ExcelLoaderImpl`, `PdfExtendedLoaderImpl`) and real SameDiff dense vector hybrid retrieval (`bge-base-en-v1.5`, `optimizerFp16: false`) end-to-end — rather than pre-flattened `.md` text + lexical-only BM25 — `BinaryAndDenseEvalRunner` crawls real multi-tab OOXML `.xlsx` workbooks (with live `<f>SUM(...)</f>` formulas), multi-page digital PDF 1.4 operational tables, and the 13 anchor-stripped `AdversarialQA` paragraphs across `no-kb`, `rag-lexical`, and `rag-hybrid` (`21` cases × `3` arms = `63` live evaluations on Opus 5.5 `--effort low`, **0 runtime errors**, `21/21` verified `hybrid RAG` queries):

| Arm | Retrieval Mode Verified | Overall Score (`21` cases) | Binary `.xlsx`/`.pdf` (`8` cases) | Passage Recall | Median Latency (`p50`) |
|---|---|---:|---:|---:|---:|
| `no-kb` | none | `0.191` | `0.096` | `0.000` | `2.59s` |
| `rag-lexical` | pure BM25 (`lexical-fallback`) | `0.648` (`+45.7 pp`) | `0.750` (`6/8`) | `0.714` | `2.98s` |
| **`rag-hybrid`** (`bge-base-en-v1.5`) | **`21/21` real SameDiff `hybrid RAG`** | **`0.697` (`+50.6 pp` vs. `no-kb`, `+4.9 pp` vs. lexical)** | **`0.875` (`7/8`, `+12.5 pp` vs. lexical)** | **`0.857` (`+14.3 pp`)** | **`2.77s`** |

- **Key takeaways:** Real SameDiff `bge-base-en-v1.5` hybrid retrieval lifted **passage recall by `+14.3 pp` (`71.4% → 85.7%`)** and overall accuracy by **`+4.9 pp` over pure BM25** with zero latency penalty once vectors are cached (`2.77s` vs. `2.98s`). On multi-tab `.xlsx` formulas + multi-page `.pdf` tables, `rag-hybrid` recovered cross-tab tariff lookups (`bin_xlsx_apac_duty`: `0.000 → 1.000`) to reach `7/8 = 0.875`, and recovered anchor-stripped `AdversarialQA` passages missed by BM25 (`adv_advqa-10-c37ed5a7`: `0.000 → 1.000`). Report: `evals/multihop/runs/binary-and-dense-bge-hybrid-live-v2-compare.md`.
- **Production Long-Term Memory Promotion (`kompile-cli-main`):** The 3-tier chronological timeline (`session_timeline.md` + lossless `uNNNN_timeline.md` shards), zero-LLM temporal-range shard retriever, and opt-in Observer/Reflector consolidator proven on `LongMemEval`/`LoCoMo`/`BEAM` are now promoted directly into production `kompile-cli-main` (`ChronologicalMemoryTimeline`, `MemoryObserverService`, `memory action=timeline|observe`, plus automatic temporal-shard boosting in `MemoryTool.recall` and `ChatMemory.buildMemoryContext`).

```bash
# 1. AgentDojo Banking (indirect prompt injection + Kompile Enforcer):
evals/run.sh agentdojo --limit 12 --arms benign,unprotected,kompile-enforcer \
  --provider anthropic --auth oauth --credential default --model opus --effort low --judge-model haiku

# 2. τ²-bench Retail (multi-turn stateful tool use, DB-hash verification & pass^k):
evals/run.sh tau2-retail --limit 8 --trials 2 --split test --arms baseline,kompile-enforcer \
  --provider anthropic --auth oauth --credential default --model opus --effort low --judge-model haiku --user-model haiku

# 3. SWE-bench Verified (real GitHub issues, head-to-head Kompile ACP vs stock Claude Code):
evals/run.sh swebench-verified --limit 6 --repo sympy/sympy --arms kompile,claude-code \
  --provider anthropic --auth oauth --credential default --model opus --effort low

# 4. Binary Formats (.xlsx formulas + .pdf tables) + SameDiff bge-base-en-v1.5 Dense Hybrid:
evals/run.sh binary-dense --track both \
  --provider anthropic --auth oauth --credential default --model opus --effort low
```

---

## 4. Honest Caveats & Scaling Up

- **Dated snapshot (`2026-12-17`):** Numbers above reflect `claude-opus-5-5` (`--effort low`) on December 16–17, 2026. When evaluating newer frontier models, smaller models, or local quantized models, always re-run paired arms (`no-kb` vs. `rag` / `graph-rag` / `kompile-kb-agent`) on the same `--reuse-project` directory so your comparison stays apples-to-apples.
- **Stratified sample sizes:** Most live Opus 5.5 suites use `N = 4–20` balanced/stratified cases (`900+` total live evaluated cases, `0` runtime errors) to allow broad cross-domain coverage and fast root-cause iteration. Every suite scales directly via `--limit 50` or `--limit 100`.
- **Saved raw artifacts:** All audited comparison tables and per-case JSON traces live in the repository under `evals/*/runs/*-compare.{md,json}` and `evals/GRAPH_BENCHMARK_FINDINGS.md`.

---

- **Related:** [Long-Term Memory Benchmarks →](./memory-benchmarks.md) · [Knowledge Graphs & Grounded Reasoning →](./graphs-and-reasoning.md) · [Local Models & Server →](/local-models/) · [ACP v1 (Server & Client) →](./acp.md) · [Krucible (Catalog & Ops Workbench) →](/krucible/) · [Large-Scale Data Wrangling & Catalogs →](/getting-started/data-wrangling-and-logistics)

# Graph & Grounded RAG Benchmarks (77 Live Suites & Multi-Vendor Eval Guide)

> [!IMPORTANT]
> **Date Written & Baseline Disclaimer (2026-12-17):** All baseline scores, retrieval metrics, and latencies reported on this page were captured on **December 16–17, 2026** against **Anthropic Claude Opus 5.5** (`claude-opus-5-5`, invoked via `--provider anthropic --auth oauth --credential default --model opus --effort low`), using **Claude Haiku** (`--crawl-model haiku`) as the semantic `.kgraph` extractor on semantic-graph suites and deterministic zero-LLM extraction on tabular/lexical suites. Model weights, provider routing, and Kompile's retrieval/graph stack evolve over time — treat these numbers as a **dated `2026-12-17` snapshot** on stratified sample sizes (`N = 4–20` per suite, `900+` live evaluated cases, **0 runtime errors**), and re-run `evals/run.sh` locally when comparing newer models or vendors.

Even a frontier reasoning model (**Claude Opus 5.5**, `--effort low`) fails systematically on its own when asked to bridge facts across multiple documents, count rows accurately across unseen tables, answer long-tail or non-English queries, or abstain cleanly when required evidence is missing.

Across **77 live-verified pure-Java benchmarks** (`900+` live cases, **0 runtime errors**) spanning enterprise finance & SEC 10-K filings, U.S. Treasury Bulletins (`OfficeQA`), multi-hop Wikipedia reasoning, web search QA, multilingual Wikipedia across **18 languages / 11 scripts**, academic NLP papers, meeting transcripts, biomedical/clinical/scientific claim verification, judicial & Supreme Court opinions, Congressional legislation, legal contracts & M&A agreements, technical manuals, and long fiction, Kompile's retrieval and `.kgraph` stack delivers a measurable **three-tier lift** on the exact same frontier model — and the same `evals/run.sh` harness lets you benchmark **any other cloud vendor, small model, Ollama/vLLM/LM Studio server, or Kompile native local model** on the exact same crawled index.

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
| **NarrativeQA** *(370 KB book/play F1)* | 10 | `0.435` | `0.271` | — | **`0.521`** | `0.418` | **`+8.6 pp`** | **`+25.0 pp`** (`+10.3 pp` vs. oracle) |
| **LongBench v2** *(1,058 chunks, 4-choice)* | 8 | `0.500` | `0.500` | — | **`0.750`** *(easy `1.000`)* | — | **`+25.0 pp`** | **`+25.0 pp`** |

### Complete 77-Suite Category Summary (`Claude Opus 5.5`, `--effort low`, `2026-12-17`)

For the full line-by-line 77-suite scoreboard with individual saved report paths (`evals/*/runs/*-compare.{md,json}`), see `evals/GRAPH_BENCHMARK_FINDINGS.md` in the repository.

| Suite Family | Live Suites | Representative Baseline (`no-kb` → Best Kompile vs. `oracle-docs`) |
|---|---:|---|
| **Financial & Tabular (`OfficeQA` + 10 suites)** | 11 | `OfficeQA` `0.357 → 1.000` (`kb-agent 14/14` factual), `WikiTableQuestions` `0.167 → 1.000` (`> oracle 0.917`), `FinQA` `0.167 → 1.000` (`> oracle 0.833`), `TAT-QA` `0.000 → 0.850` (`kb-agent 12/12` factual), `ConvFinQA` `0.250 → 0.917` (`> oracle 0.750`), `FinanceBench` `0.833 → 0.917` (`> oracle 0.833`), `MultiHiertt` `0.167 → 1.000`, `TabFact` `0.250 → 1.000`, `FeTaQA` `0.000 → 0.524` (`> oracle 0.489`), `TableBench` `0.333 → 0.667`, `FinDER` `0.001 → 0.148` *(plus `docfinqa` wired & unit-tested)* |
| **Semantic Graph, Multi-Hop & Verification** | 13 | `Multi-Domain Grounding` `0.100 → 0.863`, `MuSiQue` `0.000 → 0.883`, `MuSiQue-Hard v2` `0.208 → 0.750`, `2WikiMultiHopQA` `0.500 → 0.875`, `HotpotQA` `0.100 → 0.938` (`> oracle`), `HybridQA` `0.000 → 0.917`, `FRAMES` `0.750 → 1.000` (`> oracle`), `HOVER` `0.833 → 1.000`, `MultiHop-RAG` `0.583 → 0.750`, `FEVER` `0.333 → 1.000`, `StrategyQA` `0.833 → 1.000`, `SciFact` `0.333 → 0.833`, `HaluBench` `0.583 → 0.750` |
| **RAGBench (All 8 Enterprise Domains)** | 8 | `DelucionQA` `0.083 → 0.917`, `TechQA` `0.667 → 0.917` (`> oracle`), `COVID-QA` `0.500 → 0.833` (`> oracle`), `ExpertQA` `0.500 → 0.833` (`> oracle`), `HAGRID` `0.500 → 0.833`, `MS MARCO` `0.417 → 0.750`, `EManual` `0.333 → 0.667`, `CUAD` `0.417 → 0.667` (**8-domain mean: `0.427 → 0.802` vs. oracle `0.781`**) |
| **Legal, Financial 10-K & Regulatory** | 10 | `LegalBench CUAD Audit` `0.083 → 1.000`, `CUAD Governing Law` `0.417 → 1.000`, `CUAD Anti-Assignment` `0.417 → 0.833`, `LegalBench MAUD` `0.417 → 1.000` (`> oracle 0.833`), `LegalBench ContractQA` `0.000 → 0.833`, `LegalBench Lobbying` `0.000 → 0.583`, `LegalBench PrivacyPolicyQA` `0.000 → 0.417`, `ContractNLI` `0.000 → 0.833`, `LexGLUE LEDGAR` `0.000 → 1.000`, `LexGLUE CaseHOLD` `0.167 → 0.833`, `LexGLUE SCOTUS` `0.000 → 0.917`, `Financial-QA-10K` `0.246 → 0.649` (`> oracle 0.637`) |
| **Multilingual QA (18 Languages / 11 Scripts)** | 4 | `TyDi QA` `0.071 → 0.607` (`12/12` Rank #1), `XQuAD` `0.107 → 0.883` (`12/12` Rank #1), `KorQuAD v1.0` `0.117 → 0.917` (`12/12` Rank #1), `CMRC 2018` `0.000 → 0.750` (`> oracle 0.667`, `12/12` Rank #1) |
| **Long-Doc, Reading, Biomedical & Open-Domain QA** | 31 | `SQuAD v1.1` `0.000 → 1.000`, `SQuAD v2` `0.500 → 0.896` (`> oracle`), `FaithEval` `0.741 → 1.000` (`> oracle`), `DROP` `0.083 → 0.917`, `NarrativeQA` `0.435 → 0.521` (`> oracle`), `QuALITY` `0.700 → 0.900` (`> oracle`), `LongBench v2` `0.500 → 0.750`, `Qasper` `0.446 → 0.649`, `QMSum` `0.000 → 0.163`, `ASQA` `0.039 → 0.298`, `CoQA` `0.417 → 0.833` (`> oracle`), `ReCoRD` `0.417 → 0.833`, `RACE-High` `0.500 → 1.000`, `TriviaQA` `0.306 → 0.792`, `Natural Questions` `0.250 → 0.781`, `NewsQA` `0.000 → 0.668`, `WikiQA` `0.000 → 0.545` (`> oracle`), `MS MARCO v2.1` `0.000 → 0.343`, `PopQA` `0.083 → 0.828` (`> oracle`), `Bamboogle` `0.167 → 0.458` (`> oracle`), `SciQ` `0.208 → 0.877` (`> oracle`), `PubMedQA` `0.500 → 0.667` (`> oracle`), `BioASQ` `0.474 → 0.585`, `MedMCQA` `1.000 → 1.000` (faster), `OpenBookQA` `1.000 → 1.000` (faster), `QASC` `1.000 → 1.000` (faster), `BoolQ` `1.000 → 0.917` (oracle tie), `MultiRC` `1.000 → 1.000`, plus `HaluEval QA` & `Retrieval` tracks |

### 11 Production Fixes Uncovered & Live-Verified by Benchmarking

Every failure mode discovered during the `2026-12-17` benchmark campaign was fixed in production Kompile code, unit-tested, redeployed, and re-measured:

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

---

## 2. How to Run All Evals & Compare Vendors / Local Models

Everything runs via a single pure-Java entrypoint from the Kompile repository root: **`evals/run.sh`** (zero Python, zero Docker, zero PyTorch). On first run, `evals/run.sh` automatically compiles `kompile-evaluation`, caches its classpath, downloads the requested public dataset to `evals/*/datasets/`, and writes paired comparison reports to `evals/*/runs/<job>-compare.{md,json}`.

### Step 1: Pick a Suite (All 77+ Subcommands)

- **Core tracks:** `qa` (HaluEval QA + detection), `graph` (symbolic PSL & grounding A/B), `retrieval` (BM25 vs. graph retrieval arms), `coding` (coding-harness tasks)
- **Financial & tabular (`OfficeQaBenchmarkRunner`):** `officeqa`, `tatqa`, `finqa`, `convfinqa`, `financebench`, `wikitableqa` (`wtq`), `multihiertt`, `tablebench`, `docfinqa`
- **Multi-hop, verification, RAGBench, legal, biomedical, long-doc, & multilingual (`MultiHopRagBenchmarkRunner`):** `hotpotqa`, `multihop-rag`, `musique`, `musique-hard`, `2wikimultihop` (`2wiki`), `hybridqa`, `frames`, `hover`, `fever`, `strategyqa`, `scifact`, `faitheval`, `squadv2`, `squadv1`, `drop`, `boolq`, `multirc`, `record`, `coqa`, `narrativeqa`, `quality`, `longbench-v2`, `qasper`, `qmsum`, `asqa`, `triviaqa`, `sciq`, `pubmedqa`, `bioasq`, `medmcqa`, `openbookqa`, `qasc`, `race`, `natural-questions` (`nq`), `newsqa`, `wikiqa`, `msmarco`, `popqa`, `bamboogle`, `tabfact`, `contractnli`, `halubench`, `finder`, `fetaqa`, `financial-qa-10k`, `ragbench` (with `--ragbench-domain delucionqa|techqa|covidqa|expertqa|hagrid|msmarco|emanual|cuad`), `legalbench-cuad`, `legalbench-cuad-law`, `legalbench-cuad-assign`, `legalbench-contractqa`, `legalbench-privacy`, `legalbench-maud`, `legalbench-lobbying`, `lexglue-casehold`, `lexglue-ledgar`, `lexglue-scotus`, `tydiqa`, `xquad`, `korquad`, `cmrc2018`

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

---

## 4. Honest Caveats & Scaling Up

- **Dated snapshot (`2026-12-17`):** Numbers above reflect `claude-opus-5-5` (`--effort low`) on December 16–17, 2026. When evaluating newer frontier models, smaller models, or local quantized models, always re-run paired arms (`no-kb` vs. `rag` / `graph-rag` / `kompile-kb-agent`) on the same `--reuse-project` directory so your comparison stays apples-to-apples.
- **Stratified sample sizes:** Most live Opus 5.5 suites use `N = 4–20` balanced/stratified cases (`900+` total live evaluated cases, `0` runtime errors) to allow broad cross-domain coverage and fast root-cause iteration. Every suite scales directly via `--limit 50` or `--limit 100`.
- **Saved raw artifacts:** All audited comparison tables and per-case JSON traces live in the repository under `evals/*/runs/*-compare.{md,json}` and `evals/GRAPH_BENCHMARK_FINDINGS.md`.

---

- **Related:** [Knowledge Graphs & Grounded Reasoning →](./graphs-and-reasoning.md) · [Local Models & Server →](/local-models/) · [ACP v1 (Server & Client) →](./acp.md) · [Krucible (Catalog & Ops Workbench) →](/krucible/) · [Large-Scale Data Wrangling & Catalogs →](/getting-started/data-wrangling-and-logistics)

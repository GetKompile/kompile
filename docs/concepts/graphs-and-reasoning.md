# Knowledge Graphs & Grounded Reasoning

Vector search finds paragraphs that *sound* similar to a question, but it breaks down on **large-scale messy data** — especially high-volume item and transaction domains like **e-commerce storefronts, marketplaces, logistics, procurement, invoices & AP/AR ledgers, and payment transaction feeds** where products, bundles, merchants, suppliers, POs, invoices, settlements, and policy rules span thousands of spreadsheets, merchant feeds, PDFs, PIM/ERP exports, and emails with **ambiguous or overlapping types**. Plain retrieval cannot reconcile uncertain types across records, verify a multi-hop claim, weigh conflicting evidence, explain **why** a conclusion follows (or fails), run a counterfactual scenario, or evaluate a quantitative formula.

Kompile pairs hybrid retrieval with a **Unified Knowledge Graph (`.kgraph`)**, first-class **type sorting (schemas, ontologies & fuzzy types)**, and a multi-engine reasoning stack — running both **folder-locally** (offline via `local-runtime` with zero server) and across **federated / server deployments** — while leaving walkable **[Reasoning Traces](./reasoning-traces.md)** so every agent can examine the proof chain and show its exact references without needing to write PSL, MEBN, or first-order logic by hand.

> [!TIP]
> - **Starting from messy catalogs, e-commerce feeds, ERP exports, or high-volume item data?** Read **[Data Wrangling & Messy Catalogs](/getting-started/data-wrangling-and-logistics)** first.
> - **Want a step-by-step hands-on tutorial?** Follow **[Walkthrough: Crawling PDFs & Querying Knowledge Graphs (Local & Remote)](/getting-started/pdf-crawl-graph-walkthrough)** to verify out-of-the-box tools, crawl text-native and scanned PDFs in both local and remote modes, and run graph verification and reasoning queries.

---

## 1. The golden path (no formal logic required)

Most agents and users only need five operations:

1. **Load data into the graph**:
   - Crawl a file, folder, URL, or text snippet with `crawl_source` (automatically extracts entities, relations, provenance chunks, and projects them into the KB), **or**
   - Import an existing `.kgraph` bundle with `graph_import`, **or**
   - Project your codebase structure via `kompile code-index`.
2. **Discover the vocabulary**:
   - Call `knowledge_graph action=list_predicates` or `graph_reasoning_query operation=SCHEMA` to see exact relation names and entity types with counts.
3. **Verify a claim before stating it**:
   - Call `ask_graph_verify atom="worksFor(Alice, Acme)"` → returns `SUPPORTED`, `REFUTED`, or `UNKNOWN`, a confidence score in `[0, 1]`, and the supporting/counter evidence.
   - Supports point-in-time verification via `asOf` (server) or `validAt` (local valid-time filter).
4. **Query patterns, paths & explanations**:
   - **Pattern query**: `ask_graph_query conjuncts=[{"predicate":"worksFor","args":["?x","Acme"]}]` (prefix variables with `?`).
   - **One-call entity/fact explanation**: `graph_reason target="worksFor(Alice, Acme)"` (verifies a fact) or `graph_reason target="Alice"` (describes an entity with evidence, learned scores, and trace).
   - **Deep derivation tree**: `ask_graph_explain atom="worksFor(Alice, Acme)"` shows which rules fired and which observed facts produced the verdict.
5. **Run unified structural, counterfactual, or formula queries**:
   - Call `graph_reasoning_query` with one of its 21 typed operations (discoverable via `operation=CAPABILITIES`):

| Category | `graph_reasoning_query` Operations |
|---|---|
| **Discovery & Search** | `CAPABILITIES`, `OVERVIEW`, `SCHEMA`, `SEARCH`, `RELATIONS`, `DESCRIBE`, `NEIGHBORS`, `FACTS`, `SIMILAR`, `RANK` |
| **Traversal & Time** | `PATH` (shortest path between two entities), `TIMELINE` (time-ordered events) |
| **Verification & Trace** | `VERIFY`, `WHY` (why a relation holds), `WHY_NOT` (why it fails and what would change it) |
| **Quantitative Models** | `MODELS` (discover executable formulas), `CALCULATE`, `SCENARIO` (apply counterfactual interventions), `SOLVE_TARGET` (goal-seek an input to hit a target measure) |
| **Graph Bundle Assets** | `ASSETS` (vector layers & weight maps), `ARTIFACT` (inspect named attached artifacts) |

---

## 2. How the reasoning stack works under the hood

Kompile combines **symbolic logic, ontologies, probabilistic graphical models, neural graph embeddings, and quantitative formulas** over one shared graph representation:

| Engine / Layer | What It Does | Primary Tool(s) |
|---|---|---|
| **Ontologies & Fuzzy Types** | Imports/exports OWL/Turtle (`.ttl`), bridges `GraphSchema` to `TypeRegistry`, runs **OWL-RL entailment** (`OwlRlReasoner`), and carries first-class **fuzzy type memberships** (`FuzzyTypeMembership`) across FOL, Datalog, PSL, and TMS. | `knowledge_graph`, `graph_reasoning_query` |
| **Crisp Logic & Truth Maintenance (Datalog + FOL + TMS)** | Materializes derived facts from `datalog_rules`, maintains derivation trees, tracks negative evidence (`NOT_` relations), and updates dependent conclusions when facts are explicitly asserted or retracted. | `ask_graph_query`, `ask_graph_verify`, `ask_graph_explain`, `ask_graph_assert`, `ask_graph_retract` |
| **Probabilistic Soft Logic (PSL / ADMM)** | Runs bounded Java ADMM MAP inference over the portable PSL/HL-MRF program (`reasoning/fol-psl-program.v1.json`) to produce continuous truth values in `[0, 1]` and counterfactual soft-logic updates with explicit `evidence` clamping. | `graph_psl` |
| **Probabilistic & Causal Networks (MEBN + Bayes)** | **MEBN / SSBN** (`ask_graph_mebn`) evaluates learned Multi-Entity Bayesian Network models (`reasoning/mebn-theory.v1.json`) around an anchor node with optional `evidence` conditioning. **`graph_bayes`** builds structural Bayesian networks from topology and adds `mpe`, `sensitivity`, and `whatif` queries. Remote servers also support `causal:<event>` attribution in `graph_reason`. | `ask_graph_mebn`, `graph_bayes`, `graph_reason` |
| **Subjective Logic Opinions** | Stores belief, disbelief, uncertainty, and base-rate (`opinions.jsonl`) instead of collapsing conflicting evidence into a single opaque float — rendered to agents as plain-English support, counter-evidence, and uncertainty. | `ask_graph_verify`, `ask_graph_explain_fused`, `ask_graph_claim` |
| **Knowledge Graph Embeddings (KGE)** | Trains **TransE / RotatE** triple-scoring vectors (`models/kge.json`) during crawl learning (`LearningSubprocessMain`) for link prediction and entity similarity alongside dense vector layers (`vectors/*.kvec`). | `graph_embeddings`, `graph_reasoning_query` (`SIMILAR`/`RANK`) |
| **Quantitative Formulas** | Evaluates graph-resident mathematical models with baseline vs intervention comparisons (`SCENARIO`) and bounded goal-seeking (`SOLVE_TARGET`) — deterministic formula execution, never arbitrary code execution. | `graph_reasoning_query` (`MODELS`/`CALCULATE`/`SCENARIO`/`SOLVE_TARGET`) |
| **Graph Analytics & Process Mining** | Computes PageRank, betweenness, Louvain communities, temporal forecasts, graph simulations, aggregations, and event-log process mining. | `graph_centrality`, `graph_forecast`, `graph_simulate`, `graph_aggregate`, `process_mining` |

---

## 3. Portable `.kgraph` containers: storage vs execution

Every Kompile knowledge graph can be stored and moved as a self-contained **`.kgraph` ZIP container** (`UnifiedGraph`):

```text
project.kgraph
├── manifest.json                                # Format version, counts, ontology metadata & inventory
├── entities.jsonl / relations.jsonl             # Portable-v2 entities (incl. additionalTypes & fuzzyTypes) & edges (or Compact-v3 binary topology)
├── schemas/index.json                           # Portable-v2 container schema inventory
├── weights.json & opinions.jsonl                # Named rule weights & subjective-logic opinions
├── vectors/*.kvec                               # Dense / KGE vector layers
└── models/
    ├── ontology.ttl                             # Declared OWL/Turtle TBox (via bind_ontology)
    ├── schema/canonical-graph-schema.json       # Crawl-derived GraphSchema (bridged to OWL)
    ├── reasoning/
    │   ├── fol-psl-program.v1.json              # Portable PSL/HL-MRF program
    │   ├── graph-psl-weights.v1.json            # Learned graph-PSL rule weights
    │   └── mebn-theory.v1.json                  # Learned MEBN theory
    └── kge.json                                 # Trained TransE/RotatE KGE artifact
```

**Storage is not execution** ([full contract](../architecture/kgraph-portability.md)):
- Copying a `.kgraph` moves facts, provenance, opinions, and learned reasoning artifacts (export via `PORTABLE_V2` when moving to another machine or Android; folder-local saves use `COMPACT_V3`).
- Every loaded artifact is explicitly reported as **`ACTIVE`**, **`INSPECTION_ONLY`**, or **`INVALID`** (e.g., stale or missing a matching code-index generation receipt) — Kompile never silently substitutes cosine similarity for a missing KGE model or fabricates a missing MEBN theory.

---

## 4. Three deployment tiers: folder-local vs. Contextual Intelligence companion vs. full server

| Aspect | Folder-Local (`local-runtime`, no server) | Contextual Intelligence Companion (`:8083`) | Full Kompile Server (`:8080` / `:8082` / `:8083`) |
|---|---|---|---|
| **Install & launch** | `kompile install local-runtime` | `kompile install contextual-intelligence` → `kompile web --app contextual-intelligence` | `install.sh --variant full` → `kompile project open .` |
| **Footprint** | In-process library inside `cli-harness` | Backend-agnostic pure-JVM archive (`any`); auto-loads `local-runtime` on `-Dloader.path` if installed | Full multi-process stack + bundled Java runtime |
| **Browser UI** | None (CLI & MCP tools only) | Dedicated SPA: Graph Explorer, Fact Sheets, GraphRAG QA (`/ask`), Ontologies & OWL RL Entailment Traces, Entity Extraction Controls, PSL/MEBN/FOL Reasoning, Simulation | All four personas including `:8080` Admin Console and `:8082` Crawl Manager |
| **Storage & Authority** | `.kompile/graph.kgraph` in the project directory | Attaches to Crawl Manager's shared `:8096` graph-matrix authority when pointing at the same `dataDir` + `indexPath` (or spawns its own local subprocess) | Isolated Graph-Matrix authority (`:8094` / `:8096`) and/or Neo4j |
| **Query, Extraction & Verification** | `graph_reason` and `ask_graph_verify` are read-only lookups over the stored graph; `graph_psl` and `ask_graph_mebn` run archived models locally in Java; case/style-insensitive predicate matching | Live HTTP reasoning, `graph_search` (GraphRAG), `graph_extraction` (presets, models, fallback, multi-agent extraction), live MCP reasoning traces streamed into Web Chat (`:8081`), exact predicate names | Full live inference, `causal:<event>` attribution, multi-user fact sheets, scheduled/clustered crawls, and `.kproject` archive export |

See **[Modular Companion Apps Quickstart](../getting-started/companion-modules.md)** for a 2-minute walkthrough of pairing Contextual Intelligence (`:8083`) with the slim CLI/Web Harness (`:8081`) and Crawl Manager (`:8082`).

---

## 5. Live Frontier-Model Benchmark Highlights (118 Suites Across 11 Domains, Claude Opus 5.5)

Evaluated head-to-head on the exact same frontier model (**Claude Opus 5.5**, `--effort low`, **112 RAG/Graph/OfficeQA suites** [`1,380+` live cases] + **6 full-dataset AI Agent Memory suites** [`2,566` live cases] = **118 total live benchmarks**, **0 runtime errors**, pure-Java `evals/run.sh`), Kompile's graph and retrieval stack delivers consistent gains over both raw frontier prompting and standard chunk-only RAG:

| Workload Pattern | Recommended Kompile Mode | Headline Result (Same Model: Claude Opus 5.5) |
|---|---|---|
| **Strict grounded verification & poison resistance** | `.kgraph` + `ask_graph_verify` / `ask_graph_query` (`symbolic-kb`) | **Multi-Domain Grounding (20 cases):** Raw Opus `0.100` (`16.7%` abstention) → **`0.863`** (**`+76.3 pp`**, **`100%` abstention (12/12)**, **`0.000` fabrication**); **`RGB Counterfactual`:** `0.942` (**`0/16` poisoned**) |
| **Knowledge Graph QA & multi-hop bridging** | `.kgraph` + 2-hop semantic PPR (`graph_search`) + `kompile-kb-agent` | **RoG-CWQ & RoG-WebQSP (`2K+` entities):** **`0.738`** / **`0.547`** (**`+17.0 pp` / `+9.4 pp` ABOVE oracle**, `5/27/0` W/T/L); **MuSiQue:** `0.000` → `0.425` (`rag`) → **`0.675`** (`graph-rag`) → **`0.883`** (`kb-agent`); **MuSiQue-Hard v2:** **`3hop 1.000`** (`+50.0 pp` vs. `rag`) |
| **Financial filings, messy tables & exact rollups** | Deterministic `LocalTableGraphExtractor` + `TableMemberOntologyBridge` + `graph_aggregate` | **WikiTableQuestions & FinQA:** **`1.000` (12/12)** beating oracle; **BizBench SEC-NUM:** **`0.938`** (`+18.8 pp` above oracle); **ChartQA:** **`0.813`** (`+6.3 pp` above oracle); **DocFinQA (`16,553` entities):** `kb-agent 0.583` (`+16.7 pp` vs. `rag`) |
| **Deductive logic, legal contracts & multilingual** | Header-preserving chunking + BM25 `knowledge_search` + `kompile-kb-agent` | **ProofWriter D5 / FOLIO / LogiQA / ROPES:** `0` losses vs. oracle (`LogiQA +12.5 pp` above oracle); **LegalBench CUAD / MAUD / LEDGAR:** `1.000` (`MAUD +16.7 pp` above oracle); **18-language / 11-script QA:** `100%` Rank #1 retrieval (`48/48`); **RAGBench 8-domain mean:** `0.427` → **`0.802`** (`> oracle 0.781`) |

See the full 118-suite scoreboard, 11-domain Per-Domain Findings, and 25 production fixes in **[Graph & Grounded RAG Benchmarks →](./graph-benchmarks.md)**, and the mode-selection decision matrix in **[Practical Recommendations: Choosing the Right Mode →](./graph-benchmarks.md#practical-recommendations)** (plus **[Long-Term Memory Benchmarks →](./memory-benchmarks.md)**).

> [!NOTE]
> **Benchmark Disclaimer (`2026-12-17` Baseline):** The figures above reflect a dated single-model baseline (**Claude Opus 5.5 `--effort low`** + **Claude Haiku** semantic extractor) over stratified `N = 4–20` RAG/Graph slices (`1,380+` live cases) and full-dataset `LongMemEval-S` / `LoCoMo` memory runs (`0` runtime errors). Public benchmark gains do not guarantee identical scores on private corpora or other models — re-run `evals/run.sh` locally on your own model and data before locking production presets.

---

## Next steps

- **[Ontologies, Type Schemas & Fuzzy Types](./ontologies-and-type-schemas.md)** — `GraphSchema`, `SchemaHierarchyVocabulary`, OWL-RL (`ontology.ttl`), `GraphSchemaOntologyBridge`, `FuzzyTypeMembership`, and conformance/reasoning parity
- **[Reasoning Traces & Explainability](./reasoning-traces.md)** — unified `ReasoningTrace` step trees, PSL KKT rule forces, QBAF rebuttals, gap analysis (`ReasoningTraceGapAnalyzer`), `.kgraph` trace artifacts, and W3C PROV export
- **[Knowledge Graphs: Schema, Extraction & Neo4j](./knowledge-graphs.md)** — node/edge schema, LLM extraction config, entity resolution, and named graph hierarchies
- **[Fact Sheets](./fact-sheets.md)** — scoping crawls, graphs, and RAG queries by domain
- **[Portable Knowledge Bases](./portable-knowledge-bases.md)** — packaging full `.kproject` snapshots with SHA-256 verification
- **[KGraph Portability Contract](../architecture/kgraph-portability.md)** — exact v2/v3 container entries and activation rules
- **[Graph CLI Commands](../cli/graph-commands.md)** — `kompile graph ...` terminal commands

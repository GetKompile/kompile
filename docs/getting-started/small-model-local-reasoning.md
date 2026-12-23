# End-to-End Overview: Small Local Model → Knowledge Graph → Hybrid Reasoning & Decision Support

You do **not** need a massive cloud frontier model — or a complex server stack — to get dependable, auditable answers over messy documents, spreadsheets, PDFs, and operational policies.

By pairing a **small local open-weight model** through **`local-runtime`** with Kompile's **crawling pipeline**, **portable `.kgraph` knowledge graphs**, and **hybrid neuro-symbolic reasoning engines**, a lightweight model running directly on your laptop or workstation can handle multi-document joins, exact table math, probabilistic uncertainty, conflicting sources, and high-stakes decision support — while keeping every document and proof trace on your own disk.

```mermaid
flowchart LR
    S1["1. Small Local Model\n(local-runtime + kompile local-models)"] --> S2["2. Crawl & Project\n(PDFs, Excel, CSV, Policies)\n→ data/crawls/ + .kgraph"]
    S2 --> S3["3. Grounded Search & Math\n(BM25 + Dense + 2-Hop Graph\n+ Deterministic Table Aggregation)"]
    S3 --> S4["4. Hybrid Reasoning\n(OWL-RL · Fuzzy Types · PSL\nMEBN · Subjective Logic · QBAF)"]
    S4 --> S5["5. Decision Support\n(Three-Valued Verdicts · Proof Traces\nGap Analysis · Contextual Intelligence :8083)"]
```

---

## Why Small Models + Knowledge Graphs + Hybrid Reasoning Work Together

On its own, a small local model (for example a 3B–14B quantized model) fails predictably on real operational data:

- **Context overflow:** Dumping a 400-page PDF binder or a 2,000-row spreadsheet into a small context window destroys recall and row alignment.
- **Multi-hop blind spots:** A single semantic search rarely retrieves an intermediate document whose bridging entity never appeared in the user's question.
- **Counting and arithmetic drift:** Small language models routinely miscount filtered rows or drop negative signs when reading raw text tables.
- **Confident guessing under missing or conflicting evidence:** When a source is silent or two documents contradict each other, a raw model tends to invent a plausible-sounding answer rather than abstaining or showing the conflict.

Kompile separates what the **small model** is great at from what **structured graphs and mathematical reasoners** are great at:

| Responsibility | Handled By | Why It Matters for Small Models |
|---|---|---|
| Understanding intent, choosing tools, and explaining results in plain language | **Small local model** (`kompile-local` via `local-runtime`, or Ollama/vLLM) | Stays inside a compact, clean context window — no giant prompt stuffing |
| Parsing PDFs, scanned pages, Excel/CSV tables, and chunking with preserved headers | **Offline Crawl Pipeline** (`crawl_source`, `crawl_documents`) | Deterministic table projection needs **zero LLM calls** and eliminates row-counting errors |
| Finding relevant passages and bridging 2+ hop entity links across files | **Hybrid Retrieval + `.kgraph` Traversal** (`rag_search`, `graph_search`, `ask_graph_query`) | Pulls only the exact rows, clauses, and intermediate bridge entities needed |
| Exact counts, sums, averages, and filtered rollups | **Deterministic Graph Aggregation** (`graph_aggregate`) | Computes exact numbers over typed `TABLE_ROW` entities instead of LLM mental arithmetic |
| Logical deduction, probabilistic fusion, contradiction handling, and what-if math | **Hybrid Reasoning Engines** (`ask_graph_verify`, `graph_psl`, `graph_bayes`, `ask_graph_claim`, `graph_reasoning_query`) | Returns calibrated **`SUPPORTED` / `REFUTED` / `UNKNOWN`** verdicts with walkable proof trees |

---

## Stage 1: Connect a Small Local Model With `local-runtime`

A default Kompile install is a lightweight CLI and browser harness. Adding **`local-runtime`** turns that machine into a complete offline model, embedding, crawling, and `.kgraph` reasoning workstation — with **no background server required**.

### 1. Install `local-runtime` (auto-configured for your machine)

```bash
# Preview detected hardware and status
kompile install local-runtime --status

# Auto-detect hardware and install local-runtime
kompile install local-runtime

# Verify activated capabilities
kompile doctor
kompile local-models status
```

Installing `local-runtime` automatically activates five built-in capability groups on every `kompile` run:

1. **Local Models (`builtin.model`)** — local open-weight chat serving and model management (`kompile local-models`, `model_runtime`).
2. **Local Knowledge (`builtin.knowledge`)** — local dense embeddings and hybrid lexical + semantic search (`knowledge_search`, `rag_search`, `graph_search`).
3. **Hybrid Reasoning & Graphs (`builtin.graph`)** — folder-local `.kgraph` storage and all reasoning/explanation MCP tools (`knowledge_graph`, `ask_graph_*`, `graph_reason`, `graph_reasoning_query`, `graph_psl`, `graph_bayes`, `graph_simulate`, `graph_forecast`).
4. **Offline Crawling (`builtin.crawl`)** — local ingestion across 18+ file formats including PDFs, scanned PDFs (local OCR/VLM), spreadsheets, Office docs, and Markdown (`crawl_discover`, `crawl_source`, `crawl_documents`, `crawl_control`, `crawl_result`).
5. **Pipelines (`builtin.pipeline`)** — local multi-step OCR, vision, and ML pipelines (`pipeline`).

### 2. Pull and configure a small local model

```bash
# Search available quantized open-weight models
kompile local-models search "Qwen3" --limit 10

# Download a compact model into your local cache
kompile local-models download <repo-or-model-id>

# Optional: tune context window and KV-cache limits for your machine's memory
kompile local-models config <repo-or-model-id> --max-prefill 16k --max-kv-cache 32k

# Start an interactive harness session backed by your local model
kompile chat --provider kompile-local --model <repo-or-model-id> --local
```

> [!TIP]
> **Shared warm model pool & peer GPU offloading:** Chat turns, extraction steps, and local subagents share a single warm serving worker with prompt-prefix caching rather than loading duplicate copies into memory. If you work on a thin laptop, you can run `kompile peer listen --allow-models` on a workstation and pair over pinned TLS (`kompile peer pair <ip>`) to borrow its local model remotely. You can also connect an existing Ollama, vLLM, or LM Studio endpoint anytime with `--provider custom`.

---

## Stage 2: Crawl Raw Files and Build a Portable `.kgraph`

Drop your operational files — supplier contracts (`.pdf`), pricing or inventory spreadsheets (`.xlsx`, `.csv`), policy handbooks (`.md`, `.docx`), or scanned appendices — into a project folder (for example `./data-room`), then talk to your small local model in plain English inside `kompile chat` (or `kompile chat --web`).

### 1. Preview extraction before saving (dry run)

> *"Run a dry-run crawl preview on `./data-room/supplier-policy.pdf` so I can inspect the entities, tables, and relationships before saving."*

The harness automatically activates the `crawl` tool group and runs `crawl_source` with `dryRun: true`, giving you a zero-persistence preview of what will be extracted.

### 2. Crawl the full folder into a local knowledge base + `.kgraph`

> *"Crawl `./data-room` into this project's local knowledge base with full graph extraction and vector indexing."*

Behind the scenes, Kompile handles each document type using the right strategy automatically:

- **Spreadsheets & structured tables (zero LLM cost):** CSV, Excel, Markdown, HTML, and fixed-width tables are projected deterministically into typed `TABLE` and `TABLE_ROW` graph entities in under two seconds — zero small-model token spend and zero transcription drift.
- **Text-native & scanned PDFs (`AUTO` routing):** Digital pages go through text and table extraction; scanned image pages automatically route to local vision-OCR (`vlm-ocr-pdf`).
- **Unstructured prose & policies:** Your small local model extracts typed entities, relationships, and source citations guided by your ontology/type schema, while local dense embeddings index chunks for hybrid BM25 + semantic retrieval.
- **Everything stays folder-local:** Searchable chunks and vectors live in `<project>/data/crawls/`; the knowledge graph (entities, relations, provenance, fuzzy memberships, Subjective Logic opinions, and learned weights) lives in **`<project>/.kompile/graph.kgraph`**, exportable as a single portable `.kgraph` archive.

> [!TIP]
> **Keep graphs scoped with Fact Sheets:** Group related sources (for example, `Q4-Vendor-Compliance` or `APAC-Logistics-Catalog`) into a dedicated **[Fact Sheet](/concepts/fact-sheets)** so reasoning queries evaluate only the intended domain without cross-project noise.

---

## Stage 3: Grounded Retrieval, Exact Aggregation & Multi-Hop Exploration

Once the crawl completes, your small model never needs to read entire files into context. Instead, it follows a disciplined four-tool loop:

1. **Inspect the live schema first (`knowledge_graph`):**
   - Calls `list_fact_sheets` and `list_predicates` so the model uses the exact relation names present in the graph instead of inventing predicates.
2. **Search passages and 2-hop entity neighborhoods (`rag_search` + `graph_search`):**
   - Combines BM25 + local dense vectors with hub-isolated 2-hop Personalized PageRank over `.kgraph` (container hubs like `DOCUMENT` and `CHUNK` are isolated so real domain bridges rise to the top).
3. **Run exact table math (`graph_aggregate`):**
   - Counts rows, sums totals, computes averages, and filters over `TABLE_ROW` entities deterministically — eliminating off-by-one and arithmetic errors on financial or catalog spreadsheets.
4. **Match exact multi-hop patterns (`ask_graph_query`):**
   - Binds `?variables` across multi-hop relations (for example, finding every supplier linked to a hazardous SKU whose certification expires before Q3).

---

## Stage 4: Hybrid Reasoning Over Your Knowledge Graph

Retrieval finds relevant facts; **hybrid reasoning** verifies what actually follows from them — mathematically and reproducibly — even when evidence is incomplete, fuzzy, uncertain, or contradictory.

Your small local model delegates each reasoning question to Kompile's hybrid reasoning engines through MCP tools:

| Decision Question | Reasoning Paradigm Used | MCP Tool | What the Small Model Gets Back |
|---|---|---|---|
| *"Does Supplier X meet all compliance requirements in our policy?"* | **Deductive Logic, OWL-RL & Truth Maintenance** | `ask_graph_verify`, `ask_graph_query` | Explicit **`SUPPORTED`**, **`REFUTED`**, or **`UNKNOWN`** verdict — forces clean abstention when evidence is missing instead of hallucinating |
| *"How should an ambiguous or multi-category product be classified?"* | **Ontologies & Fuzzy Type Schemas** | `knowledge_graph`, `ask_graph_query` | Crisp inheritance plus graded fuzzy memberships $\mu \in [0, 1]$ with Łukasiewicz conjunction for multi-criteria filtering |
| *"Given competing soft business rules, which outcome is most likely?"* | **Probabilistic Soft Logic (PSL / HL-MRF)** | `graph_psl` | Convex MAP truth assignments in $[0, 1]$ plus exact KKT rule forces showing which rules pushed the score up or down |
| *"What is the probability of delay given port congestion and vendor tier?"* | **MEBN & Structural Bayesian Networks** | `ask_graph_mebn`, `graph_bayes` | Exact conditional posteriors, MPE explanations, and sensitivity analysis |
| *"Three reports agree, one disagrees, and two are silent — what is our confidence?"* | **Subjective Logic Fusion $(b, d, u, a)$** | `ask_graph_explain_fused` | Separate **belief ($b$)**, **disbelief ($d$)**, and **uncertainty ($u$)** ($b + d + u = 1$) so lack of evidence is never confused with negative evidence |
| *"Two ingested contracts give conflicting penalty terms — which governs?"* | **Dialectical Argumentation (QBAF / DF-QuAD)** | `ask_graph_claim` | Explicit `PRO` support and `CON` rebuttal tree with quantitative acceptability scores |
| *"If raw material costs rise 12%, which SKU margins fall below 18%?"* | **Quantitative Models, Scenarios & Goal-Seeking** | `graph_reasoning_query` (`CALCULATE` / `SCENARIO` / `SOLVE_TARGET`), `graph_simulate`, `graph_forecast` | Deterministic formula propagation, sensitivity rankings, and exact target-solving |

When new facts arrive or an old contract is superseded, `ask_graph_assert` and `ask_graph_retract` update the graph cleanly with automatic truth-maintenance revision — invalidating stale derived conclusions without rebuilding everything from scratch.

---

## Stage 5: Decision Support, Inspectable Reasoning Traces & Visual Workbenches

A decision-support answer is only as trustworthy as its audit trail. Kompile makes every step inspectable in chat, in portable exports, and in visual browser workbenches.

### 1. Walk the Reasoning Trace & Gap Analysis

Ask your local model to explain *why* a verdict was reached — or *why not*:

- **`ask_graph_explain` / `graph_reason`**: Returns a deterministic, bounded proof tree across 11 structured step kinds (facts, ontological entailments, deductive rules, PSL rule forces, Bayesian factors, Subjective Logic fusions, QBAF rebuttals, and quantitative formulas) with source citations and W3C PROV lineage.
- **`graph_reasoning_query` (`WHY` / `WHY_NOT`)**: Performs deterministic **gap analysis** — when a claim returns `UNKNOWN`, it tells you *exactly which missing fact or link* would flip the decision to `SUPPORTED` or `REFUTED`.

### 2. Inspect Visually With Contextual Intelligence (`:8083`)

Because `local-runtime` is already installed, adding a dedicated browser decision workspace over your project's `.kgraph` takes two commands:

```bash
kompile install contextual-intelligence
kompile web --app contextual-intelligence
```

Open `http://localhost:8083` to:
- Visually explore entities, relationships, and multi-hop neighborhoods (**Graph Explorer**).
- Filter ambiguous fuzzy types and contested claims (**`.kgraph` Inspector**).
- Manage **Fact Sheets**, upload additional documents, or connect live sources (**Fact Sheets**).
- Inspect OWL-RL entailments, run GraphRAG QA, and walk interactive reasoning traces.

### 3. Need a Pure Analyst Decision Workbench? Use Krucible

If your team's primary job is operational decision support over messy catalogs, parts/SKUs, supplier spreadsheets, PDFs, invoices, and read-only ERPs — without any coding-agent features in the way — **[Krucible](/krucible/)** packages this exact `local-runtime` + `.kgraph` + hybrid reasoning stack into a dedicated plain-English analyst harness.

---

## Complete End-to-End Prompt Flow (Try It in 10 Minutes)

Once `local-runtime` is installed and a small local model is downloaded (`kompile chat --provider kompile-local --model <id> --local`), you can run the entire pipeline from raw folder to audited decision in four plain-English prompts:

1. **Build the graph:**
   > *"Crawl `./data-room` into a Fact Sheet called `supplier-review` with deterministic table extraction, dense vector indexing, and entity/relation extraction."*
2. **Check the schema & run exact aggregation:**
   > *"List the predicates in `supplier-review`, then use `graph_aggregate` to total our Q4 spend by vendor tier from the crawled spreadsheets."*
3. **Verify a policy decision & surface conflicts:**
   > *"Verify whether `Apex Components` is eligible for automatic PO approval under our procurement policy using `ask_graph_verify` and `ask_graph_claim`. Show any conflicting clauses."*
4. **Inspect the reasoning trace & run a what-if:**
   > *"Explain the full reasoning trace with `ask_graph_explain` and `ask_graph_explain_fused`. If the verdict is `UNKNOWN`, run `WHY_NOT` gap analysis to list the exact missing documents needed, then simulate a 10% unit-cost increase on their active SKUs."*

Every step runs **100% locally** on your machine, using the small model strictly to orchestrate tools and narrate mathematically verified results.

---

## Relevant Guides & Deep Dives

### Local Models & `local-runtime`
- **[Walkthrough: Local Runtime (`local-runtime`)](./local-runtime-walkthrough.md)** — step-by-step installation, capability groups, and troubleshooting
- **[Local Models & `local-runtime` Reference](/local-models/)** — `kompile local-models` commands, context sizing, shared warm pool, and peer GPU sharing
- **[Embeddings, Serving & Pipelines](/local-models/workloads)** — local dense embeddings, OCR/VLM pipelines, and worker isolation
- **[Import, Optimization & Fine-Tuning](/local-models/model-engineering)** — optimizing, quantizing, and adapting local models via `model_runtime`
- **[Walkthrough: Model Staging (`:8090`)](./model-staging-walkthrough.md)** — dedicated model catalog, format conversion, and OpenAI-compatible serving

### Crawling, Knowledge Graphs & Ontologies
- **[Walkthrough: Crawling PDFs & Querying Knowledge Graphs](./pdf-crawl-graph-walkthrough.md)** — text-native vs. scanned-PDF VLM OCR routing in local and remote modes
- **[Knowledge Graphs & Grounded Reasoning](/concepts/graphs-and-reasoning)** — five-step golden path, portable `.kgraph` bundles, and deployment tiers
- **[Ontologies, Type Schemas & Fuzzy Types](/concepts/ontologies-and-type-schemas)** — declarative schemas, OWL-RL axioms, crisp vs. fuzzy memberships, and conformance
- **[Ontology Governance & Interchange](/concepts/ontology-governance-and-interchange)** — evolving schemas safely and importing/exporting standard ontology formats
- **[Fact Sheets](/concepts/fact-sheets)** — scoping domains, attaching `.kgraph` bundles, and auto-deriving facts
- **[Portable Knowledge Bases (`.kgraph`)](/concepts/portable-knowledge-bases)** — sharing and archiving self-contained knowledge graphs across machines
- **[Walkthrough: Crawl Manager (`:8082`)](./crawl-manager-walkthrough.md)** — scheduled team crawls and large-scale document indexing

### Hybrid Reasoning, Traces & Benchmarks
- **[Hybrid Reasoning](/concepts/hybrid-reasoning)** — complete mathematical & conceptual framework (OWL-RL, fuzzy logic, PSL/HL-MRF, MEBN/Bayes, Subjective Logic, QBAF/DF-QuAD, quantitative models)
- **[Reasoning Traces & Explainability](/concepts/reasoning-traces)** — unified proof trees, 11 step roles, PSL forces, deterministic gap analysis, and W3C PROV lineage
- **[Graph & Grounded RAG Benchmarks (118 Suites)](/concepts/graph-benchmarks)** — empirical proof of when chunk RAG, deterministic table graphs, semantic graphs, and symbolic verification deliver the largest gains

### Decision Support Workbenches & Real-World Workflows
- **[Walkthrough: Contextual Intelligence (`:8083`)](./contextual-intelligence-walkthrough.md)** — visual Graph Explorer, `.kgraph` fuzzy/conflict filters, Fact Sheets, and GraphRAG QA
- **[Krucible (Messy Catalogs & Ops Decision Support)](/krucible/)** — dedicated analyst harness built on this exact local-runtime + graph + reasoning stack
- **[Large-Scale Data Wrangling & Catalogs](./data-wrangling-and-logistics.md)** — reconciling high-volume SKUs, supplier spreadsheets, PDFs, invoices, and ERP exports
- **[Worked Examples & Test Cases](./worked-examples.md)** — concrete multi-file SKU catalog and invoice reconciliation walkthroughs

### MCP, Guardrails & Scaling Across Machines
- **[MCP Tools & Integration](/mcp/)** — connecting Claude Code, Codex, OpenCode, Hermes, or local models to Kompile's crawl, graph, and reasoning tools
- **[The Enforcer](/concepts/enforcer)** — mechanical guardrails so smaller models follow project and compliance rules reliably
- **[Peers & Sources](/concepts/peers-and-sources)** · **[Connecting Peers Walkthrough](./peer-walkthroughs.md)** — pairing laptops with GPU workstations over pinned TLS (`--allow-models`) and syncing `.kgraph` archives

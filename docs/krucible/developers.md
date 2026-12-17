# Krucible for Developers & Integrators

This page collects the technical architecture, workspace routes, formal reasoning details, and agent-integration contracts behind **[Krucible](/krucible/)** so the main landing page stays accessible to analysts and catalog teams.

For the full standalone repository (`GetKompile/Krucible`) developer guide — including Maven modules, the 27 bundled MCP tools, ERP endpoint specifications, and release builds — see **[Standalone Krucible Developer Docs ↗](https://getkompile.github.io/Krucible/developers/)**.

---

## Architecture: Standalone Harness vs. Kompile Companion Apps

Krucible is built on Kompile's open-source runtime, local model stack, and knowledge-graph reasoning engine. Developers can run it in two ways:

1. **Standalone Krucible Harness (`GetKompile/Krucible`):** Installs self-contained into `~/.krucible` (isolated from `~/.kompile`) with pre-tuned messy-data loaders (`ExcelLoaderImpl`, Tabula + AUTO VLM PDF routing, CSV/TSV/JSONL profiler, 11 read-only ERP profiles, Obsidian ACP bridge) and coding extensions (`builtin.code`) disabled by default.
2. **Inside an existing Kompile install:** Install the **Contextual Intelligence (`:8083`)** companion app alongside **`local-runtime`** (plus optional **Crawl Manager (`:8082`)** for scheduled, high-volume background crawl pools):

```bash
kompile install local-runtime
kompile install contextual-intelligence
kompile web --app contextual-intelligence

# Optional: scheduled background crawl pools across large folders or connectors
kompile install crawl-manager
```

```text
  Disparate Sources (PDFs · Scans · Spreadsheets · Slack · Drive · Email · 11 ERPs)
      │
      ├──► 1. Fact Sheets & Connectors   (Contextual Intelligence /fact-sheets · optional Crawl Manager :8082)
      │
      ├──► 2. Reconcile & Sort           (.kgraph & Fuzzy Types /kgraph · Ontologies /ontology · Graph Explorer /explore)
      │
      ├──► 3. Reason & Verify            (GraphRAG QA /ask · Reasoning /reasoning · Audit & Simulation /audit)
      │
      └──► 4. Ship & Query               (Portable .kgraph artifact · peer sync · MCP verification for any agent)
```

---

## Inside the Contextual Intelligence (`:8083`) Workspace

When running `kompile web --app contextual-intelligence` (or `krucible ci` from standalone Krucible), the browser UI exposes these views with live SSE updates:

- **Fact Sheets & Source Connectors (`/fact-sheets`):** Upload files, paste inline text, point at local folders or URLs, or configure live workspace and ERP connectors with connection tests. Launch harness-backed ingestion directly from `:8083`, then attach, fork, or export `.kgraph` archives.
- **`.kgraph` & Fuzzy Types (`/kgraph`):** Inspect portable `.kgraph` archives across Visual, Ontology, Logic, and Artifacts tabs, filter for fuzzy multi-type or conflicted entities, and activate an archive across the workspace.
- **Graph Explorer (`/explore`) & GraphRAG QA (`/ask`):** Traverse entities, typed relations, and source excerpts, and run multi-hop QA with supporting and contradicting evidence cited inline.
- **Build (`/build`), Ontologies (`/ontology`), Reasoning (`/reasoning`) & Audit (`/audit`):** Configure extraction presets and fallbacks, inspect schema conformance and entailment traces, verify claims (`SUPPORTED`, `REFUTED`, `UNKNOWN`), and run isolated counterfactual simulations.

---

## Ontologies, Fuzzy Types, `.kgraph` & Formal Reasoning

Plain chunk-based vector RAG grabs isolated paragraphs and asks an LLM to speculate — breaking whenever a decision requires joining a supplier contract, a revised tariff rule, an inventory export, and an exception email.

Krucible pairs hybrid retrieval with formal multi-hop reasoning over a portable **`.kgraph`** archive:

- **Hybrid Retrieval:** `graph_search` and `rag_search` combine lexical, dense vector, and graph neighborhood lookup.
- **Ontologies & Fuzzy Types:** Entities carry both crisp operational types (`SKU`, `Bundle`, `Part`, `Warehouse`, `Vendor`, `Invoice`, `PurchaseOrder`, `Contract`) and graded fuzzy memberships (`0.0–1.0`, e.g., `ColdChainEligible: 0.88`, `FulfillmentAtRisk: 0.96`) with upward inheritance and disjointness checks.
- **Three-Valued Grounded Verification:** `ask_graph_verify`, `ask_graph_query`, `ask_graph_explain`, and `graph_reason` resolve claims strictly to **`SUPPORTED`**, **`REFUTED`**, or **`UNKNOWN`** with walkable derivation traces citing source records, fired rules, conflicting assertions, and missing-data gaps.
- **Portable `.kgraph` Artifacts:** Package reconciled entities, relations, ontologies, and provenance into a single local file that you can version, fork for counterfactual testing, inspect offline, or sync across Kompile peers.

---

## Connecting External Coding & Ops Agents Over MCP

**MCP (Model Context Protocol)** is an open standard that lets AI assistants and coding agents call structured external tools.

Any MCP-compatible client — including **Claude Code**, **Codex**, **OpenCode**, **Cursor**, or custom internal agents — can connect to a running Krucible or Contextual Intelligence workspace to query verified operational facts without ever receiving raw ERP credentials or direct file-system write access:

- **Core Kompile graph & verification tools:** `ask_graph_verify`, `ask_graph_query`, `ask_graph_explain`, `graph_reason`, `graph_search`, `graph_aggregate`, `rag_search`, `crawl_source`, `knowledge_graph`
- **Standalone Krucible domain tools (28 bundled):** tabular profiling & deterministic aggregation (`profile_tabular_source`, `aggregate_tabular_source`), deterministic alias clustering (`reconcile_entity_aliases`), conflict gating (`detect_source_conflicts`, `resolve_conflict`), counterfactual simulation (`simulate_counterfactual`), pre-done playbooks, Obsidian vault sync, and fail-closed 11-ERP crawl planning — see **[28 Bundled MCP Tools ↗](https://getkompile.github.io/Krucible/reference/mcp-tools)**.

---

## Live Benchmark Results (37 Suites on Claude Opus) {#benchmark-results}

All numbers below come from paired live runs on the exact same frontier model (**Claude Opus**, `--effort low`, `424+` live cases across **37 benchmarks**, `0` runtime errors, pure-Java `evals/run.sh`), audited in **[Graph & Grounded RAG Benchmarks →](/concepts/graph-benchmarks)**:

| Benchmark | Cases | Opus Raw (`no-kb`) | Chunk RAG (`rag`) | Semantic `graph-rag` / `symbolic-kb` | Agentic Graph Tools (`kompile-kb-agent`) | `oracle-docs` | Graph Gain vs. Chunk RAG |
|---|---:|---:|---:|---:|---:|---:|---:|
| **Multi-Domain Grounding** *(Score / Abstain / Fab)* | 20 | `0.100` *(16.7% / 8.3%)* | — | **`0.863`** *(**100% / 0.0%**)* | — | — | **`+76.3 pp`** vs. raw |
| **MuSiQue** *(2–4 hop F1)* | 8 | `0.000` | `0.425` | **`0.675`** | **`0.883`** | `0.883` | **`+25.0 pp`** (`graph-rag`) / **`+45.8 pp`** (`kb-agent`) |
| **2WikiMultiHopQA** *(4-type F1)* | 8 | `0.500` | `0.625` | **`0.750`** | **`0.875`** | `0.875` | **`+12.5 pp`** (`graph-rag`) / **`+25.0 pp`** (`kb-agent`) |
| **HotpotQA** *(bridge + compare F1)* | 10 | `0.100` | `0.900` | **`0.938`** | — | `0.833` | **`+3.8 pp`** *(`+10.5 pp` vs. oracle)* |
| **WikiTableQuestions** *(12 unseen tables, Acc@1%)* | 12 | `0.167` | `0.917` | — | **`1.000`** *(live `graph_aggregate`)* | `0.917` | **`+8.3 pp`** *(`+8.3 pp` vs. oracle)* |
| **HybridQA** *(table + entity multi-hop F1)* | 8 | `0.125` | `0.375` | — | **`0.625`** | `0.625` | **`+25.0 pp`** |
| **RAGBench 8-Domain Mean** *(96 enterprise cases)* | 96 | `0.427` | **`0.802`** | — | — | `0.781` | **`+37.5 pp`** vs. raw *(`+2.1 pp` vs. oracle)* |

**Key architectural takeaways validated live:**
- **Deterministic Table-to-Graph Extraction (`LocalTableGraphExtractor` + `TableMemberOntologyBridge` + `graph_aggregate`):** Projects Markdown, CSV/TSV, and fixed-width ASCII tables into typed `TABLE`/`TABLE_ROW` graph entities at zero LLM crawl cost (`437` entities / `1,767` relations on WikiTableQuestions in < 2s; `94` entities / `175` relations on OfficeQA Treasury Bulletins), eliminating manual LLM row-counting drift.
- **Container Super-Hub Isolation in Semantic PPR:** Excluding `DOCUMENT`/`CHUNK`/`FOLDER`/`KNOWLEDGE_BASE` hubs from 2-hop Personalized PageRank in `graph_search` drove the `+25.0 pp` MuSiQue and `+12.5 pp` 2WikiMultiHopQA gains over chunk RAG.
- **Zero-Fabrication Symbolic Verification:** Open-schema 32K prompt budgets + `ask_graph_verify` / `ask_graph_query` hit `100%` abstention (`12/12`) and `0.000` fabrication on adversarial unanswerable cases.

---

## How Krucible Compares to Enterprise Platforms & Parsers

| Category | Examples | What They Do | How Krucible Differs |
|---|---|---|---|
| **Decision Intelligence Platforms** | Quantexa, Aera Technology, RelationalAI (`Rel`), Palantir AIP, Tellius | Enterprise semantic models, operational ontologies, and decision agents over centralized warehouses. | Closed-source, sales-led, and often tied to Snowflake or proprietary cloud deployments. Krucible is **Apache-2.0, local-first, and portable** (`.kgraph` files running on your own hardware or VPC). |
| **Agentic Document Parsers** | Reducto, Extend, LlamaIndex (LlamaParse) | Extract tables, PDFs, and scans into Markdown or typed JSON via cloud APIs. | Stop at extraction. Krucible carries data through **Excel formula graphs, entity reconciliation, fuzzy ontologies, multi-hop reasoning, and proof traces** without per-page cloud lock-in. |
| **AI-Native MDM & Knowledge Graphs** | Tamr, Senzing, Stardog | Deduplicate enterprise records into golden records or semantic graph layers. | Heavy enterprise MDM deployments. Krucible ships as a **downloadable local-first harness** with built-in Fact Sheets, local models, Obsidian integration, and MCP verification tools. |
| **Coding & Personal Harnesses** | Claude Code, Codex, OpenCode, Hermes, Kompile | Software engineering loops, repo editing, and personal task automation. | Built for code and chat, not reconciling messy multi-source operational data. Krucible plugs into them over **MCP** whenever an agent needs verified operational facts. |

---

## Deep-Dive Technical Guides

- **[Contextual Intelligence Walkthrough (:8083) →](/getting-started/contextual-intelligence-walkthrough)**
- **[Crawl Manager Walkthrough (:8082) →](/getting-started/crawl-manager-walkthrough)**
- **[Crawling PDFs & Knowledge Graphs →](/getting-started/pdf-crawl-graph-walkthrough)**
- **[Fact Sheets →](/concepts/fact-sheets)**
- **[Graphs & Grounded Reasoning →](/concepts/graphs-and-reasoning)**
- **[Ontologies & Fuzzy Types →](/concepts/ontologies-and-type-schemas)**
- **[Reasoning Traces & Explainability →](/concepts/reasoning-traces)**
- **[Portable Knowledge Bases (`.kgraph`) →](/concepts/portable-knowledge-bases)**
- **[MCP Graph & Verification Tools →](/mcp/)**
- **[Integrating Into Custom Harnesses →](/concepts/custom-harness-integration)**
- **[Full Ecosystem Comparison (Why Kompile) →](/concepts/why-kompile)**

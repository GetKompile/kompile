# Krucible for Developers & Integrators

> [!NOTE]
> **Library Development** — This page is part of Kompile's separate **Library Development** site (SDKs, embedding, extensions, and codebase internals). End users running the Kompile harness do not need anything on this page.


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

## Live Benchmark Results (118 Suites Across 11 Domains on Claude Opus 5.5) {#benchmark-results}

All numbers below come from paired live runs on the exact same frontier model (**Claude Opus 5.5**, `--effort low`, **112 RAG/Graph/OfficeQA suites** [`1,380+` live cases] + **6 full-dataset AI Agent Memory suites** [`2,566` live cases] = **118 total live benchmarks**, `0` runtime errors, run natively via [`kompile eval builtin`](/concepts/running-evals)), audited with full per-domain takeaways in **[Graph & Grounded RAG Benchmarks →](/concepts/graph-benchmarks)**:

| Benchmark | Cases | Opus Raw (`no-kb`) | Chunk RAG (`rag`) | Semantic `graph-rag` / `symbolic-kb` | Agentic Graph Tools (`kompile-kb-agent`) | `oracle-docs` | Key Gain |
|---|---:|---:|---:|---:|---:|---:|---|
| **Multi-Domain Grounding** *(Score / Abstain / Fab)* | 20 | `0.100` *(16.7% / 8.3%)* | — | **`0.863`** *(**100% / 0.0%**)* | — | — | **`+76.3 pp`** vs. raw (`0.0%` fabrication) |
| **RoG-CWQ & RoG-WebQSP** *(Freebase KGQA, `2K+` entities)* | 32 | `0.000` | `0.675` / `0.442` | — | **`0.738`** / **`0.547`** *(live `graph_search`)* | `0.568` / `0.453` | **`+17.0 pp`** / **`+9.4 pp` ABOVE oracle** (`5/27/0` W/T/L) |
| **MuSiQue & MuSiQue-Hard v2** *(2–4 hop F1)* | 16 | `0.000` / `0.208` | `0.425` / `0.625` | **`0.675`** / `0.625` | **`0.883`** / **`0.750`** *(`3hop 1.000`)* | `0.883` / `0.750` | **`+45.8 pp`** vs. RAG / **`+50.0 pp`** 3-hop |
| **BizBench SEC-NUM & FinQA** *(SEC tables, Acc@1%)* | 28 | `0.000` / `0.167` | **`0.938`** / `0.917` | — | **`0.875`** / **`1.000`** | `0.750` / `0.833` | **`+18.8 pp`** / **`+16.7 pp` ABOVE oracle** |
| **WikiTableQuestions & ChartQA** *(Tables, Acc@1%)* | 28 | `0.167` / `0.063` | `0.917` / **`0.813`** | — | **`1.000`** / **`0.750`** *(live `graph_aggregate`)* | `0.917` / `0.750` | **`+8.3 pp`** / **`+6.3 pp` ABOVE oracle** |
| **ProofWriter D5, FOLIO & LogiQA** *(Deductive logic)* | 46 | `0.000` / `0.067` / `0.375` | **`1.000`** / **`0.867`** / **`0.938`** | — | **`1.000`** / **`0.867`** / — | `1.000` / `0.867` / `0.813` | **`0` losses vs. oracle** (`LogiQA +12.5 pp` above oracle) |
| **RAGBench 8-Domain Mean** *(96 enterprise cases)* | 96 | `0.427` | **`0.802`** | — | — | `0.781` | **`+37.5 pp`** vs. raw *(`+2.1 pp` vs. oracle)* |

**Key architectural takeaways validated live across 25 production fixes:**
- **Deterministic Table-to-Graph Extraction (`LocalTableGraphExtractor` + `TableMemberOntologyBridge` + `graph_aggregate`):** Projects Markdown, CSV/TSV, HTML, and fixed-width ASCII tables into typed `TABLE`/`TABLE_ROW` graph entities at zero LLM crawl cost (scaling cleanly to `16,553` entities on full 600 KB 10-K filings in `DocFinQA`), eliminating manual LLM row-counting drift.
- **Container Super-Hub Isolation & Agentic `.kgraph` Traversal:** Excluding container hubs from 2-hop semantic PPR and exposing live `graph_search` drove `+25.0–45.8 pp` gains on `MuSiQue`/`2Wiki` and zero-loss wins over `oracle-docs` on Freebase KGQA (`CWQ +17.0 pp`, `WebQSP +9.4 pp`).
- **Zero-Fabrication Symbolic Verification & Conflict Immunity:** Open-schema 32K prompt budgets + `ask_graph_verify` / `ask_graph_query` hit `100%` abstention (`12/12`), `0.000` fabrication, and `0/16` poisoned answers on `RGB Counterfactual` (`0.942`).
- **Practical Mode Recommendations & Disclaimers:** Start with `$0` lexical + deterministic table `.kgraph` (`spreadsheets-and-erp`), escalate to semantic `.kgraph` + `graph_search` / `ask_graph_verify` (`deep-reconciliation-audit`) for multi-hop joins, `100 KB+` binders, or compliance gating, and enable hybrid dense + `.kgraph` (`VECTOR_INDEXING`, `optimizerFp16: false`) for anchor-stripped queries. *Disclaimer (`2026-12-17` snapshot): single-model baseline on Claude Opus 5.5 (`--effort low`) + Claude Haiku extractor over stratified `N = 4–20` RAG slices and full-dataset memory (`LongMemEval-S` / `LoCoMo`); re-run natively with [`kompile eval builtin`](/concepts/running-evals) on your own model and corpus before locking production defaults.* See **[Kompile Practical Recommendations →](/concepts/graph-benchmarks#practical-recommendations)** and **[Krucible Operational Recommendations & Benchmarks ↗](https://getkompile.github.io/Krucible/concepts/benchmarks-by-domain#operational-recommendations)**.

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

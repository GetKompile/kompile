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

- **Core Kompile graph & verification tools:** `ask_graph_verify`, `ask_graph_query`, `ask_graph_explain`, `graph_reason`, `graph_search`, `rag_search`, `crawl_source`, `knowledge_graph`
- **Standalone Krucible domain tools (27 bundled):** tabular profiling (`profile_tabular_source`), deterministic alias clustering (`reconcile_entity_aliases`), conflict gating (`detect_source_conflicts`, `resolve_conflict`), counterfactual simulation (`simulate_counterfactual`), pre-done playbooks, Obsidian vault sync, and fail-closed 11-ERP crawl planning — see **[27 Bundled MCP Tools ↗](https://getkompile.github.io/Krucible/reference/mcp-tools)**.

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

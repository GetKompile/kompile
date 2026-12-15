---
layout: home
title: Krucible | Local-First Decision Support for Messy Data
titleTemplate: false
description: Forge disparate spreadsheets, PDFs, ERPs, and workspace feeds into verifiable .kgraph decision agents with proof traces. Replaces fragile RAG and Snowflake-locked enterprise platforms.
head:
  - - meta
    - property: og:image
      content: https://getkompile.github.io/kompile/images/logo/krucible-logo.jpg

hero:
  name: Krucible
  text: Local-First Decision Support for Messy Data
  tagline: Forge disparate spreadsheets, PDFs, ERPs, and workspace feeds into verifiable .kgraph decision agents with proof traces. Replaces fragile RAG and cloud-locked enterprise platforms.
  image:
    src: /images/logo/krucible-logo.jpg
    alt: Krucible Logo
  actions:
    - theme: brand
      text: Try Krucible Today
      link: '#run-krucible-today'
    - theme: alt
      text: Worked Catalog & Ops Examples
      link: /getting-started/worked-examples

features:
  - title: Contextual Intelligence Workspace (:8083)
    details: One focused browser workspace for Fact Sheets, .kgraph archives, fuzzy type resolution, Graph Explorer, GraphRAG QA, Ontologies, Reasoning, and Audit simulation with live SSE updates.
    link: /getting-started/contextual-intelligence-walkthrough
    linkText: Contextual Intelligence walkthrough
  - title: Fact Sheets & Direct Source Ingestion
    details: Attach PDFs, scanned invoices, supplier spreadsheets, local folders, URLs, or live workspace and ERP connectors directly inside Contextual Intelligence without setting up a warehouse first.
    link: /concepts/fact-sheets
    linkText: How Fact Sheets work
  - title: Reconcile Entities & Fuzzy Types
    details: Resolve duplicate SKUs, vendor aliases, and overlapping categories across conflicting schemas using fuzzy ontologies, conflict filters, and inspectable provenance.
    link: /getting-started/sku-catalog-type-hierarchies
    linkText: SKUs, logistics & type hierarchies
  - title: Multi-Hop Reasoning With Proof Traces
    details: Verify operational claims as SUPPORTED, REFUTED, or UNKNOWN and inspect walkable derivation traces showing exact source records, rules fired, conflicts, and missing-data gaps.
    link: /concepts/reasoning-traces
    linkText: How reasoning traces work
  - title: Portable .kgraph Decision Artifacts
    details: Package reconciled entities, relations, ontologies, and provenance into a single .kgraph file you can version, fork for counterfactual tests, inspect offline, or sync across peers.
    link: /concepts/portable-knowledge-bases
    linkText: Portable knowledge bases
  - title: Grounded Verification Over MCP (Apache-2.0)
    details: Run completely on your own laptop, workstation, or VPC with local models or any frontier API, and expose ask_graph_verify and graph_reason over MCP to any coding or ops agent.
    link: /mcp/
    linkText: MCP graph & verification tools
---

<div class="vp-doc" style="max-width: 820px; margin: 24px auto 48px;">

<p style="text-align: center; font-size: 0.92rem; opacity: 0.85; margin: 0 0 36px;">
  <strong>Part of the Kompile Harness Ecosystem</strong> (Kompile · Krucible · Elthoria) · <strong>Apache-2.0 Open Source</strong> · <strong>Powered Today by Contextual Intelligence (:8083)</strong> · <strong>Dedicated Standalone Module Coming</strong>
</p>

## Forge disparate operational sources into verifiable decisions

Krucible is an Apache-2.0, local-first decision support harness built around the **Contextual Intelligence (`:8083`)** application. Instead of relying on chunk-based RAG that fabricates answers or waiting months for a closed enterprise decision platform, Krucible refines messy documents, spreadsheets, and operational feeds into reconciled relations and proof-backed verdicts on your own hardware.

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

### Inside the Contextual Intelligence (`:8083`) workspace

- **Fact Sheets & Source Connectors (`/fact-sheets`):** Upload files, paste inline text, point at local folders or URLs, or connect live workspace and ERP feeds with connection tests. Launch harness-backed ingestion directly from `:8083`, then attach, fork, or export `.kgraph` archives.
- **`.kgraph` & Fuzzy Types (`/kgraph`):** Inspect portable `.kgraph` archives across Visual, Ontology, Logic, and Artifacts tabs, filter for fuzzy multi-type or conflicted entities, and activate an archive across the whole workspace.
- **Graph Explorer (`/explore`) & GraphRAG QA (`/ask`):** Browse entities, typed relations, and source excerpts, and ask multi-hop operational questions with supporting and contradicting evidence cited inline.
- **Build (`/build`), Ontologies (`/ontology`), Reasoning (`/reasoning`) & Audit (`/audit`):** Configure extraction presets and fallbacks, inspect schema conformance and entailment traces, verify claims (`SUPPORTED`, `REFUTED`, `UNKNOWN`), and run counterfactual checks before making a decision.

**Next step:** **[Contextual Intelligence Walkthrough (:8083) →](/getting-started/contextual-intelligence-walkthrough)** · **[Large-Scale Data Wrangling & Catalogs →](/getting-started/data-wrangling-and-logistics)** · **[Worked Examples →](/getting-started/worked-examples)**

---

## Plain RAG guesses. Enterprise decision platforms lock you in.

### 1. Document parsers stop at raw JSON
Agentic document APIs turn PDFs and tables into Markdown or JSON, then stop. Once you have thousands of supplier sheets, invoices, and ERP exports with conflicting aliases and multi-hop business rules, you are still stuck writing ad-hoc glue scripts to reconcile them.

Krucible connects ingestion directly to reconciliation and reasoning. Extracted records land in Fact Sheets and a structured knowledge graph where duplicate entities merge cleanly and conflicts surface explicitly instead of getting buried in vector chunks.

### 2. Chunk search cannot prove a multi-hop decision
Vector similarity grabs a handful of similar paragraphs and asks an LLM to guess. It breaks when an answer depends on joining a supplier contract, a revised tariff rule, an inventory export, and an exception noted in email, and it cannot show which facts contradict each other.

Krucible pairs hybrid retrieval (`graph_search`, `rag_search`) with formal multi-hop reasoning (`ask_graph_verify`, `ask_graph_query`, `ask_graph_explain`, `graph_reason`). Every answer returns a concrete status (`SUPPORTED`, `REFUTED`, or `UNKNOWN`) plus a walkable reasoning trace citing source records, fired rules, conflicting evidence, and missing-data gaps.

### 3. Decision intelligence platforms lock you to cloud warehouses
Today's enterprise decision intelligence platforms assume your data already lives inside Snowflake or a proprietary enterprise cloud, behind sales-led contracts and multi-month rollouts.

Krucible compiles your operational knowledge into portable `.kgraph` files that run locally on a laptop, workstation, or private VPC. Version them, fork them for counterfactual testing, sync them across peers, or expose them to external agents over standard MCP.

**Next step:** **[Graphs & Grounded Reasoning →](/concepts/graphs-and-reasoning)** · **[Ontologies & Fuzzy Types →](/concepts/ontologies-and-type-schemas)** · **[Reasoning Traces & Explainability →](/concepts/reasoning-traces)**

---

## Run Krucible today with Contextual Intelligence (`:8083`) {#run-krucible-today}

Krucible is being broken out into its own dedicated standalone harness module and repository, following the same architecture as **Elthoria**. The core **Contextual Intelligence (`:8083`)** application already ships today, complete with built-in Fact Sheet ingestion and connectors:

```bash
# 1. Install the base Kompile CLI (free, Apache-2.0)
curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash

# 2. Install Local Runtime and Contextual Intelligence (:8083)
kompile install local-runtime
kompile install contextual-intelligence

# 3. Launch the Contextual Intelligence workspace (http://localhost:8083)
kompile web --app contextual-intelligence
```

*(Need scheduled, high-volume background crawl pools across large folders or external connectors? Optionally add `kompile install crawl-manager` on `:8082`.)*

From `http://localhost:8083`, create a Fact Sheet, attach local folders, spreadsheets, PDFs, or workspace/ERP connectors, run extraction, and query verified claims directly or over MCP (`ask_graph_verify`, `ask_graph_query`, `ask_graph_explain`).

**Do I need to hand-write formal OWL ontologies or migrate data to a warehouse first?** No. Start from existing local folders, spreadsheets, PDFs, or connected tools. Krucible derives initial schemas and fuzzy type hierarchies incrementally, lets you inspect or refine rules in plain tables and graphs, and keeps every byte on hardware you control.

**Next step:** **[Contextual Intelligence Walkthrough (:8083) →](/getting-started/contextual-intelligence-walkthrough)** · **[Crawl Manager Walkthrough (:8082) →](/getting-started/crawl-manager-walkthrough)** · **[Crawling PDFs & Knowledge Graphs →](/getting-started/pdf-crawl-graph-walkthrough)**

---

## How Krucible compares to decision intelligence and document platforms

| Category | Examples | What They Do | How Krucible Differs |
|---|---|---|---|
| **Decision Intelligence Platforms** | Quantexa, Aera Technology, RelationalAI (`Rel`), Palantir AIP, Tellius | Enterprise semantic models, operational ontologies, and decision agents over business data. | Closed-source, sales-led, and often tied to Snowflake or proprietary cloud deployments. Krucible is **Apache-2.0, local-first, and portable** (`.kgraph` files you run on your own hardware or VPC). |
| **Agentic Document Parsers** | Reducto, Extend, LlamaIndex (LlamaParse) | Extract tables, PDFs, and scans into Markdown or typed JSON via cloud APIs. | Stop at extraction. Krucible carries data through **entity reconciliation, fuzzy ontologies, multi-hop reasoning, and proof traces** without per-page cloud lock-in. |
| **AI-Native MDM & Knowledge Graphs** | Tamr, Senzing, Stardog | Deduplicate enterprise records into golden records or semantic graph layers. | Heavy enterprise MDM deployments. Krucible ships as a **developer-downloadable agent harness** with built-in Fact Sheets, local models, and MCP verification tools. |
| **Coding & Personal Harnesses** | Claude Code, Codex, OpenCode, Hermes, Kompile | Software engineering loops, repo editing, and personal task automation. | Built for code and chat, not reconciling messy multi-source operational data. Krucible plugs into them over **MCP** whenever a coding or ops agent needs verified operational facts. |

**Next step:** **[Full Ecosystem Comparison (Why Kompile) →](/concepts/why-kompile)** · **[Integrating Into Custom Harnesses →](/concepts/custom-harness-integration)**

---

## Three focused harnesses on one shared open-source foundation

Kompile's core runtime, peer architecture, local model stack, and MCP/ACP interfaces power three dedicated harnesses, each focused on one job:

| Harness | Focus | Primary Surface |
|---|---|---|
| **[Kompile](/)** | **Coding-agent workbench** for developers running Claude Code, Codex, OpenCode, Hermes, and local models across machines. | CLI, Web Harness (`:8081`), Coding Tools (`:8084`), Pinned-TLS Peers |
| **Krucible** *(this page)* | **Decision support harness** for reconciling messy disparate data sources into verifiable `.kgraph` models and proof traces. | Contextual Intelligence (`:8083`), optional Crawl Manager (`:8082`), `.kgraph`, MCP verification *(dedicated module coming)* |
| **Elthoria** | **Interactive world and game harness** built on Kompile's isolated spin architecture. | Dedicated standalone module & repositories (`elthoria-ai`) |

**Next step:** **[Explore Kompile (Coding Workbench) →](/)** · **[Modular Companion Apps →](/getting-started/companion-modules)**

---

## Common questions

**What is Krucible?**
Krucible is the open-source, local-first decision support harness in the Kompile ecosystem. Built around Contextual Intelligence (`:8083`), it ingests messy disparate sources (PDFs, spreadsheets, Slack, Drive, Email, and 11 ERPs), reconciles conflicting entities and overlapping categories with fuzzy ontologies, and answers multi-hop operational questions with walkable proof traces stored in portable `.kgraph` files.

**Can I run Krucible today, or is it waitlist-only?**
You can run it today. While Krucible is being separated into its own standalone harness module (like Elthoria), its full engine already ships free under Apache-2.0 through `kompile install local-runtime` and `kompile install contextual-intelligence` (plus optional `kompile install crawl-manager` for scheduled bulk crawl pools).

**How does Krucible differ from RelationalAI, Quantexa, Aera, or Palantir AIP?**
Those platforms are closed-source, sales-led enterprise systems that typically require Snowflake or multi-month cloud deployments. Krucible brings ontology-backed decision reasoning and proof traces to a free, Apache-2.0, local-first harness that runs on your own laptop, workstation, or VPC with portable `.kgraph` artifacts.

**How does Krucible differ from Reducto, Extend, or LlamaParse?**
Document parsers extract clean text or JSON from individual files. Krucible handles what comes next: connecting disparate documents, spreadsheets, and ERP exports, resolving conflicting aliases and overlapping types, running multi-hop business rules, and verifying claims with cited evidence.

**Can Claude Code, Codex, or custom internal agents query Krucible?**
Yes. Any MCP-compatible agent can connect to Krucible's running Contextual Intelligence workspace (`ask_graph_verify`, `ask_graph_query`, `ask_graph_explain`, `graph_search`, `graph_reason`) to verify operational claims and pull cited evidence without ever accessing raw source credentials.

---

## Put your messy data through Krucible

Apache-2.0 open source, local on your own hardware, and runnable today through Contextual Intelligence (`:8083`).

- **[Contextual Intelligence Walkthrough (:8083) →](/getting-started/contextual-intelligence-walkthrough)**
- **[Large-Scale Data Wrangling & Catalogs →](/getting-started/data-wrangling-and-logistics)**
- **[Worked Examples & Test Cases →](/getting-started/worked-examples)**
- **[Browse Releases on GitHub →](https://github.com/GetKompile/kompile/releases)**

</div>

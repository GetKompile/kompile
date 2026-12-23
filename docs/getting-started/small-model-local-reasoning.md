# End-to-End Overview: Small Local Models, Orchestration, Knowledge Graphs & Hybrid Reasoning

You do not have to choose between burning frontier quota on every document or settling for a standalone small model that guesses when files get messy.

Kompile's harness is built to be **flexible about which model does which job**. With **`local-runtime`** installed on your machine, you can either:

- **Use a frontier model as an orchestrator** that plans, previews, and supervises the crawl while your **small local model** does the heavy local extraction and day-to-day graph-backed queries, **or**
- **Run fully local end-to-end**, letting a capable small local model drive the crawl, build the **portable knowledge graph (`.kgraph`)**, and run **hybrid reasoning** directly with zero cloud calls.

Either way, every answer is grounded in your real files and backed by an inspectable **reasoning trace**.

```mermaid
flowchart LR
    ORCH["Choose Your Driver\n• Frontier Orchestrator → Small Local Model (Recommended)\n• Or Small Local Model End-to-End"] --> S2["2. Crawl Your Files\n(PDFs, Spreadsheets, Notes)\n→ Local Index + .kgraph"]
    S2 --> S3["3. Structured Lookup & Math\n(Multi-Hop Links + Exact\nTable Aggregation)"]
    S3 --> S4["4. Hybrid Reasoning\n(Logic · Ontologies · Fuzzy Types\nProbability · Conflict Resolution)"]
    S4 --> S5["5. Decision Support\n(Verdicts · Reasoning Traces\nGap Analysis · Visual Workbench)"]
```

---

## Two Ways to Run This Workflow (Harness Flexibility)

Because Kompile separates the **conversation/orchestration layer** from the **local crawl, graph, and reasoning engines**, you can mix and match models freely — and even switch models mid-session without losing your chat history or `.kgraph`:

| Approach | How It Works | When to Pick It |
|---|---|---|
| **Frontier Orchestrator + Small Local Model *(Recommended)*** | Use a frontier model in your main session to inspect your folder, preview extraction, supervise the crawl, refine types/rules, and synthesize high-level decisions — while delegating bulk local extraction, embeddings, or routine crawl/query work to your small local model via `local-runtime` (or subagents configured with `/subagent-config`). | Best when your files are especially messy, you want strong judgment supervising the crawl and schema design, or your small local model occasionally struggles with multi-step tool orchestration. |
| **Small Local Model End-to-End** | Run your entire Kompile session on a small local model through `local-runtime` — letting it preview the folder, run the crawl, build `.kgraph`, query the graph, and walk reasoning traces directly. | Best when you want 100% offline/private execution and your local model reliably handles structured tool calls. |

> [!TIP]
> **You are never locked into one choice:** Start with a frontier orchestrator to build, inspect, and verify your `.kgraph` cleanly, then switch to your small local model right inside the same session (using `/model` in chat or the model picker in the browser workspace) for fast, low-cost daily decision support over that finished graph.

---

## Why This Combination Works So Well for Small Models

On its own, a small local model runs into four predictable limits on real-world operational data:

- **Small context windows fill up fast:** Pasting hundreds of pages of PDFs or thousands of spreadsheet rows straight into chat causes the model to miss details and lose row alignment.
- **Answers span multiple files:** Plain search often finds one document while missing a second or third file that connects the dots.
- **Counting and arithmetic drift:** Language models regularly miscount filtered table rows or drop signs when reading raw text tables.
- **Guessing when facts are missing or conflicting:** When a document is silent or two sources disagree, a standalone model tends to produce a confident guess instead of saying what is unknown or contested.

Kompile fixes this by separating **orchestration and language synthesis** from **Kompile's local data and reasoning engines**:

| Job | Handled By | What Changes for You |
|---|---|---|
| Planning the crawl, supervising quality, and coordinating steps | **Frontier orchestrator** *(recommended)* **or your small local model** | Flexible control: use frontier judgment where it counts, or keep everything 100% local |
| Reading PDFs, scanned pages, spreadsheets, CSVs, and notes | **Local Crawl Pipeline** (`local-runtime`) | Tables are converted into structured rows deterministically with zero LLM guesswork; prose extraction can run on your small local model |
| Finding relevant passages and walking multi-file connections | **Local Search + `.kgraph` Traversal** | Pulls only the exact clauses, rows, and bridging entities that matter |
| Counting rows, summing columns, and computing filtered rollups | **Deterministic Table Aggregation** | Exact numbers calculated over structured table rows instead of mental math |
| Checking rules, weighing uncertainty, resolving contradictions, and running what-if math | **Hybrid Reasoning Engines** | Calibrated **`SUPPORTED` / `REFUTED` / `UNKNOWN`** verdicts with walkable proof trees |

---

## 1. Add `local-runtime` and Connect a Small Local Model

By default, Kompile installs as a lightweight terminal and browser harness. To run open-weight models, local document crawling, local embeddings, and knowledge-graph reasoning completely offline on your own machine, you add one built-in add-on called **`local-runtime`**.

### What `local-runtime` unlocks

Once installed, `local-runtime` activates automatically every time you open Kompile — with no background server to configure or maintain:

- **Local open-weight chat models** managed and run directly by Kompile.
- **Local semantic and keyword search** over your crawled files.
- **Offline document crawling** across PDFs (including scanned PDFs via local vision OCR), spreadsheets, Office files, CSVs, and Markdown.
- **Local knowledge graphs (`.kgraph`) and hybrid reasoning** right inside your project folder.

### Installing `local-runtime`

Install the add-on with one command — Kompile automatically detects your machine and installs the right package for you:

```bash
kompile install local-runtime
```

### Picking a small local model (guided setup)

You do not need to memorize model flags or configuration files. Kompile walks you through choosing and downloading a local model interactively:

- **In the terminal:** Run Kompile's interactive setup wizard and select **Kompile local model** to browse, download, and activate a compact open-weight model:

  ```bash
  kompile chat --setup
  ```

- **In the browser:** Start Kompile's browser workspace and open **Sources → Local Models** (`/#/sources`) to search, download, start, stop, or adjust sizing for your local models visually:

  ```bash
  kompile chat --web
  ```

Once a local model is active, Kompile reuses a single warm serving worker across your chat turns and local extraction work so your machine does not load duplicate copies of the model into memory.

*(For detailed model management, caching, and sizing controls, see [Walkthrough: Local Runtime](./local-runtime-walkthrough.md) and [Local Models & `local-runtime`](/local-models/).)*

---

## 2. Crawl Your Files Into a Knowledge Graph (`.kgraph`)

You never draw a knowledge graph by hand. You point Kompile at a folder of your own documents — or upload them directly in the browser — and Kompile reads them into two project-local artifacts:

- **`data/crawls/`** — extracted text, preserved table headers, and a local keyword + semantic search index.
- **`.kompile/graph.kgraph`** — a single portable knowledge graph containing extracted entities, relationships, types, source pointers, confidence opinions, and learned weights.

*(If you initialize a managed Kompile project with `kompile project init`, Kompile also creates a standard `data/input_documents/` folder where you can drop files to crawl.)*

### How Kompile builds the graph from mixed files

Inside `kompile chat` (or `kompile chat --web`), you simply ask in plain English to preview or crawl a folder of files — or you add files inside a **Fact Sheet** in the browser (see Section 4).

- **With a frontier orchestrator (recommended):** Your frontier model inspects the folder, runs a dry-run preview to check how PDFs and tables will be routed, launches the crawl using your small local model for local extraction (or delegates crawl subtasks to a local worker configured via `/subagent-config`), and verifies the resulting graph quality before you rely on it.
- **With a small local model directly:** Depending on the local model you choose, you can ask it directly in chat to preview and run the crawl end-to-end with no frontier model involved at all.

Behind the scenes, Kompile automatically chooses the right path for each file type:

1. **Dry-run preview first:** Before writing anything to disk, you can ask Kompile for a preview crawl to verify how your documents and tables will be parsed.
2. **Spreadsheets and tables (deterministic, zero LLM calls):** CSV, Excel, Markdown, and structured tables are projected directly into typed table and row entities in seconds. No model tokens are spent reading raw cells, and row counts stay exact.
3. **Digital and scanned PDFs (automatic routing):** Pages with selectable text go through text and table extraction; scanned image pages automatically route through local vision OCR.
4. **Unstructured prose and policies:** Your local model extracts typed entities, relationships, and source citations guided by your type schema or ontology, while local embeddings index the text for hybrid search.

### Scoping your domain with Fact Sheets

A **Fact Sheet** is a named workspace for one decision domain (for example, a specific compliance review, product catalog, or operations dataset). Organizing crawls into Fact Sheets keeps reasoning scoped strictly to the files relevant to that decision, without unrelated documents leaking into answers.

*(For a step-by-step crawling guide, see [Walkthrough: Crawling PDFs & Querying Knowledge Graphs](./pdf-crawl-graph-walkthrough.md) and [Fact Sheets](/concepts/fact-sheets).)*

---

## 3. How the Small Model Queries and Reasons Over the Graph

Once your `.kgraph` exists, asking a question in Kompile chat works very differently from normal chat. Instead of trying to stuff entire documents into a small context window and guessing, your local model uses Kompile's built-in graph and reasoning tools step by step:

1. **Checks what is actually in the graph first:** The model inspects the active Fact Sheets and exact relation names so it never guesses field or predicate names.
2. **Pulls only relevant passages and multi-hop links:** Hybrid search finds matching passages, while 2-hop graph traversal bridges intermediate entities across separate documents without flooding context.
3. **Delegates table math:** Any row count, sum, average, or filtered rollup is computed deterministically over structured table rows rather than estimated by the language model.
4. **Delegates rigorous inference to hybrid reasoning engines:** Depending on your question, Kompile combines multiple mathematical reasoning layers over the same graph:

| What You Need to Know | How Hybrid Reasoning Solves It |
|---|---|
| **Is a claim actually proven by our files?** | **Deductive logic, ontologies & truth maintenance** return an explicit **`SUPPORTED`**, **`REFUTED`**, or **`UNKNOWN`** verdict — abstaining cleanly when evidence is missing instead of guessing. When a fact is updated or retracted, dependent conclusions revise automatically. |
| **How do messy or overlapping categories fit together?** | **Ontologies & fuzzy type schemas** combine clear inheritance hierarchies with graded membership scores ($\mu \in [0, 1]$) for ambiguous records that partially fit multiple categories. |
| **How do competing soft business rules balance out?** | **Probabilistic Soft Logic (PSL)** resolves weighted rules via convex optimization and reports which rules pushed a score up or down. |
| **What is the likelihood given partial evidence?** | **Bayesian networks and Multi-Entity Bayesian Networks (MEBN)** compute exact conditional probabilities and sensitivity analysis over linked entities. |
| **Multiple documents agree, one disagrees, and others are silent — how confident should we be?** | **Subjective Logic opinions $(b, d, u, a)$** track **belief ($b$)**, **disbelief ($d$)**, and **uncertainty ($u$)** separately ($b + d + u = 1$), so lack of evidence is never confused with evidence against a claim. |
| **Two files directly contradict each other — which side has stronger support?** | **Dialectical argumentation (QBAF)** weighs supporting arguments against rebuttals explicitly so contradictions surface clearly instead of vanishing behind a single retrieved snippet. |
| **What happens if a number changes, or what input hits a target?** | **Quantitative modeling and scenario simulation** propagate formulas deterministically for what-if checks, sensitivity rankings, and goal-seeking. |

*(For the full mathematical framework and exact MCP tool surface, see [Hybrid Reasoning](/concepts/hybrid-reasoning).)*

---

## 4. Decision Support, Reasoning Traces & Visual Inspection

For real decision support, getting an answer is only half the story — you need to see **why** the answer was reached, **which files** support or contradict it, and **what is missing** when the verdict is `UNKNOWN`.

### Inspectable Reasoning Traces & Gap Analysis

Every graph-backed verdict in Kompile produces a structured **Reasoning Trace**:

- **Step-by-step proof tree:** Shows every observed fact, source citation, ontological inference, weighted rule force, Bayesian factor, Subjective Logic fusion, and rebuttal that contributed to the conclusion.
- **Deterministic gap analysis:** When a claim cannot be verified (`UNKNOWN`), Kompile identifies the specific missing facts or links that would resolve the decision — turning a dead end into an actionable checklist.
- **Portable provenance:** Traces preserve source attribution so decisions can be reviewed or audited later.

*(See [Reasoning Traces & Explainability](/concepts/reasoning-traces) for proof-tree examples, step roles, and gap analysis details.)*

### Visual Decision Workbench: Contextual Intelligence (`:8083`)

If you want to visually inspect the graph, clean up ambiguous types, edit facts or rules, and watch your small local model reason in real time, add **Contextual Intelligence** — a browser workbench that runs directly on top of the `local-runtime` you already installed.

Install the companion app, then launch it in your browser:

```bash
kompile install contextual-intelligence
kompile web --app ci
```

Inside `http://localhost:8083`, you can:

- **Create Fact Sheets and crawl files directly from the browser** (upload PDFs, spreadsheets, CSVs, or point at local folders).
- **Explore the graph visually** — click any entity or edge to see its multi-hop neighborhood and exact source excerpt.
- **Filter ambiguous and conflicted records** — spot fuzzy multi-type items and source contradictions in one click, merge duplicate names, and inspect or edit logical rules.
- **Assert or update live operational facts** — immediately reflect new information in the graph without re-crawling everything, and watch your local model's next reasoning trace adapt right away.
- **Export or fork `.kgraph` archives** — share a clean knowledge graph across machines or fork it for what-if scenarios.

### Looking for a Dedicated Analyst Decision Workbench?

If your team's primary focus is operational decision support over messy catalogs, spreadsheets, PDFs, invoices, and operational records — without coding-agent features in the way — **[Krucible](/krucible/)** packages this exact local-runtime, knowledge graph, and hybrid reasoning workflow into a dedicated plain-English analyst harness.

---

## Relevant Guides to Read Next

### Local Models & `local-runtime`
- **[Walkthrough: Local Runtime (`local-runtime`)](./local-runtime-walkthrough.md)** — installation, activated capability groups, and troubleshooting
- **[Local Models & `local-runtime` Reference](/local-models/)** — managing local models, cache locations, and context sizing
- **[Embeddings, Serving & Pipelines](/local-models/workloads)** — local embeddings, OCR/vision pipelines, and local chat serving
- **[Import, Optimization & Fine-Tuning](/local-models/model-engineering)** — optimizing, quantizing, and adapting local models

### Crawling, Knowledge Graphs & Ontologies
- **[Walkthrough: Crawling PDFs & Querying Knowledge Graphs](./pdf-crawl-graph-walkthrough.md)** — step-by-step PDF + scanned-PDF OCR crawling and querying
- **[Knowledge Graphs & Grounded Reasoning](/concepts/graphs-and-reasoning)** — five-step golden path, portable `.kgraph` archives, and deployment tiers
- **[Ontologies, Type Schemas & Fuzzy Types](/concepts/ontologies-and-type-schemas)** — type hierarchies, OWL-RL axioms, fuzzy memberships, and conformance checks
- **[Ontology Governance & Interchange](/concepts/ontology-governance-and-interchange)** — evolving schemas safely and importing/exporting standard ontology formats
- **[Fact Sheets](/concepts/fact-sheets)** — organizing domain scopes, attaching `.kgraph` files, and deriving facts
- **[Portable Knowledge Bases (`.kgraph`)](/concepts/portable-knowledge-bases)** — packaging, sharing, and loading self-contained knowledge graphs

### Hybrid Reasoning, Traces & Benchmarks
- **[Hybrid Reasoning](/concepts/hybrid-reasoning)** — complete conceptual and mathematical framework plus MCP tool catalog
- **[Reasoning Traces & Explainability](/concepts/reasoning-traces)** — proof trees, step kinds, PSL forces, rebuttals, gap analysis, and provenance
- **[Graph & Grounded RAG Benchmarks (118 Suites)](/concepts/graph-benchmarks)** — measured accuracy gains across 11 domains and guidance on choosing the right retrieval/graph mode

### Decision Support Workbenches, Orchestration & Worked Examples
- **[Walkthrough: Contextual Intelligence (`:8083`)](./contextual-intelligence-walkthrough.md)** — hands-on browser walkthrough from messy files to a verified multi-hop reasoning trace
- **[Krucible (Messy Catalogs & Ops Decision Support)](/krucible/)** — dedicated plain-English analyst harness built on this local-runtime + graph + reasoning stack
- **[Hands-On Guide to Subagents](./subagent-walkthrough.md)** · **[Subagents](/concepts/subagents)** — pairing a frontier orchestrator with economical or local worker models via `/subagent-config`
- **[Import, Resume & Vendor Switching](/concepts/import-and-resume)** — switching models mid-session (`/model`) without losing conversation context or your `.kgraph`
- **[Large-Scale Data Wrangling & Catalogs](./data-wrangling-and-logistics.md)** — handling high-volume catalogs, spreadsheets, PDFs, and invoices with type sorting and traces
- **[Worked Examples & Test Cases](./worked-examples.md)** — end-to-end catalog and invoice reconciliation scenarios
- **[The Enforcer](/concepts/enforcer)** — mechanical guardrails that keep smaller models aligned with your project rules

# Large-Scale Data Wrangling & High-Volume Catalogs

> [!TIP]
> **Looking for the analyst-friendly overview?** See **[Krucible](/krucible/)** — our local-first workbench for organizing large product catalogs, parts/SKUs, spreadsheets, PDFs, and ERP exports with row-level citations (or **[Krucible for Developers](/krucible/developers)** for architecture and MCP tools).

Answering complex operational questions over **tons of messy, heterogeneous data** is one of the hardest jobs in enterprise AI. That challenge shows up everywhere teams manage **high volumes of items, records, SKUs, or transactions** — across **e-commerce storefronts, multi-seller marketplaces, retail merchandising, logistics & supply chains, procurement, manufacturing bills of materials (BOMs), invoices & AP/AR ledgers, and payment or bank transaction streams**.

In real-world high-volume datasets, records are scattered across merchant feeds, PIM/ERP exports, supplier spreadsheets, warehouse manifests, pricing sheets, vendor PDF invoices, payment settlements, compliance PDFs, support tickets, Slack threads, and email chains — and **types are ambiguous and inconsistent**:

- The same product, part, or vendor shows up under three aliases, bundle variants, regional SKU codes, or revised invoice IDs (`INV-8841` vs. `INV-8841-R1`).
- Items and transactions belong to **overlapping categories** (for example, an e-commerce item that is simultaneously a giftable bundle, a seasonal clearance item, and a cold-chain perishable — or a vendor charge that sits on the boundary between `CapEx`, `OpEx`, and `PassThroughFreight`).
- Half the source spreadsheets omit key attributes (material, varietal, hazard class, warranty tier, marketplace category, or cost center), while archived feeds or `"Do not use"` tabs quietly keep discontinued items or superseded POs alive.

Plain keyword search and vector RAG break down here: they retrieve paragraphs that *sound* relevant, cannot reconcile conflicting or uncertain types across records, cannot walk multi-hop relationships reliably, and leave the agent guessing without showing where an answer came from.

Kompile gives federated agents a structured pipeline to **pull messy data across systems, sort through ambiguous types, run multi-hop reasoning, and leave inspectable reasoning traces so every agent shows its references.**

> [!NOTE]
> **Live-verified on Claude Opus 5.5 (118 benchmarks across 11 domains, 0 errors):** Turning tables and documents into a `.kgraph` lifted unseen table counting & aggregation (`WikiTableQuestions`) from **`16.7%` (2/12) → `100%` (12/12)** via live `graph_aggregate` (beating `oracle-docs` `91.7%`), beat full-filing `oracle-docs` on `BizBench SEC-NUM` (**`93.8%` vs. `75.0%`**) and Freebase KGQA (`RoG-CWQ` **`73.8%` vs. `56.8%`**, `RoG-WebQSP` **`54.7%` vs. `45.3%`**, zero losses), lifted 2–4 hop multi-document bridging (`MuSiQue`) from **`0.0%` → `88.3%`** (`+45.8 pp` over chunk-only RAG), and lifted strict grounded verification (`Multi-Domain Grounding`) from **`10.0%` → `86.3%`** with **`100%` abstention** and **`0%` fabrication**. See **[Graph & Grounded RAG Benchmarks →](/concepts/graph-benchmarks)**.

---

## End-to-end flow: from messy data to cited multi-hop answers

```mermaid
flowchart LR
    SRC["Messy Sources Across Systems\nCatalogs & Merchant Feeds • Spreadsheets • PDFs\nPIM/ERP Exports • Invoices • Slack • Jira • Email"] --> CRAWL["1. Federated Ingestion\nkompile sources • crawl_source\nCrawl Manager (:8082) / local-runtime"]
    CRAWL --> TYPE["2. Sort Ambiguous Types\nType Schemas • Ontologies\nEntity Dedup • Fuzzy Type Memberships"]
    TYPE --> REASON["3. Multi-Hop Reasoning\nPortable .kgraph • Graph Queries\nVerification • Counterfactual Scenarios"]
    REASON --> TRACE["4. Inspectable Reasoning Traces\nRules Fired • Observed Facts • Source Citations\nRebuttals & Missing-Data Gaps"]
    TRACE --> AGENT["Agent Shows Its References\nVerified Answer + Exact Evidence Trail"]
```

---

## 1. Connect agents across disparate data systems

High-volume item and catalog data rarely lives in one clean database. Kompile lets agents access and ingest data across machines and systems without requiring a giant upfront ETL rewrite:

- **Unified Sources (`/sources`):** Connect local directories, network shares, team object stores (S3/R2), encrypted peer machines (`kompile peer`), and workspace/ERP integrations (Google Drive, OneDrive, Slack, Confluence, Jira, Notion, Email, ERP connectors) through one registry. See **[Peers & Sources](../concepts/peers-and-sources.md)**.
- **Folder-local or managed crawling:** Start right in a project folder by adding `local-runtime` (`kompile install local-runtime`) to parse 18+ formats (spreadsheets, CSVs, PDFs, scanned documents via OCR, Office files, Markdown, HTML) into a portable **`.kgraph` knowledge graph** — a self-contained archive storing entities, relationships, source excerpts, and reasoning models. When your corpus grows to continuous schedules or large multi-source pipelines, overlay **[Crawl Manager (`:8082`)](./crawl-manager-walkthrough.md)** or scale out with **[Kompile Server](/server/)**.
- **Parallel data-wrangling agents:** Dispatch governed worker agents (`multi_task`) across shards of product catalogs, seller feeds, regional supplier folders, or document batches — with built-in spend caps and mandatory progress reports — so agents normalize and cross-check messy inputs continuously. See **[Subagents](../concepts/subagents.md)**.

---

## 2. Sort through ambiguous types instead of forcing brittle buckets

In e-commerce catalogs, marketplaces, logistics networks, and large parts inventories, forcing every record into a single hard-coded category either drops edge-case items or silently misclassifies them. Kompile separates typing into three practical layers inside every `.kgraph` (see **[Ontologies, Type Schemas & Fuzzy Types](../concepts/ontologies-and-type-schemas.md)**):

1. **Type Schemas & Hierarchies:** Define or infer domain entity types (such as `Product`, `SKU`, `Variant`, `Bundle`, `Merchant`, `Supplier`, `Warehouse`, `Invoice`, `PurchaseOrder`, `PaymentTransaction`, `CreditMemo`, `PolicyRule`) with parent-child inheritance and expected relationship patterns — choosing `NONE`, `LENIENT`, or `STRICT` extraction modes depending on how messy the incoming feeds are.
2. **Entity Deduplication Across Messy Aliases:** Merge duplicate records (for example, `"Cab Sauv 750ml"`, `"Cabernet Sauvignon 750"`, and `"SKU-4410-CS"` across regional feeds — or duplicate vendor names and revised invoice postings like `INV-8841` and `INV-8841-R1`) into canonical entities while preserving every source reference and attribute.
3. **Crisp + Fuzzy Type Memberships:** Keep hard-asserted classifications (e.g., `SKU`, `Invoice`, `Beverage`) separate from **fuzzy (graded) memberships** carrying a confidence degree in `[0.0, 1.0]` and provenance — such as `ColdChainEligible: 0.88`, `LithiumBatteryRestricted: 0.79`, `FinalSalePromoEligible: 0.72`, `DuplicateInvoiceRisk: 0.91`, or `CapExCandidate: 0.78`.

Because fuzzy memberships propagate upward through type hierarchies and survive entity merges, agents can **sort and filter ambiguous items explicitly** ("show all active catalog items with `ColdChainEligible >= 0.7` or `FinalSalePromoEligible >= 0.7`, and separately list the 108 items missing a classification") rather than silently treating uncertainty as truth or zero. For a deep vertical walkthrough of SKU taxonomies, subclass inheritance, and multi-category rules, see **[SKUs, Logistics & Type Hierarchies](./sku-catalog-type-hierarchies.md)**.

---

## 3. Run multi-hop reasoning for complex catalog & operational questions

Once messy records are typed and linked, agents can answer questions that span multiple systems, policies, and hops — questions a single-chunk vector lookup cannot solve:

- **E-commerce & marketplaces:** *"Which active storefront listings and product bundles inherit a non-returnable or lithium-battery shipping restriction from one of their component SKUs, and which merchant feeds still advertise free 2-day air shipping on them?"*
- **Catalog normalization & merchandising:** *"How many distinct product categories or varietals do we carry across 1,800+ active SKUs once vendor aliases and duplicate listings are reconciled, which items lack a category tag, and which discontinued rows were excluded?"*
- **Logistics & supply chain:** *"Which active SKUs in our Northeast fulfillment centers depend on a single-source supplier affected by a port advisory, and which qualified alternate suppliers have compliant inventory?"*
- **Invoices, transactions & 3-way matching:** *"Which Q3 vendor invoices exceed their approved PO cap, duplicate an earlier posting, or miss a credit memo — which ones were already settled in the bank feed, and why does the stated Q3 spend email differ from the deduplicated ledger total?"*
- **Procurement & manufacturing BOMs:** *"If Component B's lead time slips by 10 days or a vendor price tier changes, which downstream assemblies, bundles, and open orders miss their margin or SLA targets?"*

Agents use plain-English graph and reasoning tools over the same `.kgraph` — no formal logic syntax required (see **[Knowledge Graphs & Grounded Reasoning](../concepts/graphs-and-reasoning.md)**):

| What the agent needs to do | Built-in MCP Tool |
|---|---|
| **Inspect active types, relations & counts** | `knowledge_graph` (`list_predicates`, `get_ontology`) or `graph_reasoning_query` (`SCHEMA`) |
| **Walk multi-hop patterns & shortest paths** | `ask_graph_query` (pattern matching across hops) and `graph_reasoning_query` (`PATH`, `NEIGHBORS`, `TIMELINE`) |
| **Verify a claim before stating it** | `ask_graph_verify` → returns `SUPPORTED`, `REFUTED`, or `UNKNOWN` with supporting and counter-evidence (and optional point-in-time filtering) |
| **Test "what-if" catalog, pricing, or supply interventions** | `graph_reasoning_query` (`CALCULATE`, `SCENARIO`, `SOLVE_TARGET`) and probabilistic what-if queries (`graph_psl`, `graph_bayes`, `ask_graph_mebn`) |
| **Inspect why a link holds — or fails** | `graph_reasoning_query` (`WHY` and `WHY_NOT` — showing which missing facts or paths would change the outcome) |

---

## 4. Leave reasoning traces so every agent shows its references

In high-volume catalog, e-commerce, and supply-chain operations, an answer without references is unusable — and a smooth LLM summary can hide conflicting feeds, stale listings, or missing rows.

Every reasoning engine in Kompile normalizes its work into a single, walkable proof tree called a **[Reasoning Trace](../concepts/reasoning-traces.md)**. Agents examine these traces directly (via `ask_graph_explain`, `ask_graph_explain_fused`, `graph_reason`, and `ask_graph_claim`) before reporting back to a user or taking action:

```text
INFERENCE  "requiresSpecialHandling(SKU-4410)"          [confidence=0.88]
├── RULE   "temp_or_restricted_handling_rule"           [w=2.0, dir=up]
│   ├── FACT  "fuzzyType(SKU-4410, ColdChainEligible)"  [degree=0.88, source="vendor-feed-q3.xlsx#row-142"]
│   └── FACT  "listedInBundle(SKU-4410, HolidayBox-12)" [source="ecommerce-pim-export.csv#row-4410"]
├── FACT   "fulfillmentZone(WH-NE-02, AmbientOnly)"     [source="warehouse-capabilities.pdf#p4"]
└── REBUTTAL "legacyCatalogTag(SKU-4410, StandardShip)" [source="2024-storefront-feed.xlsx#row-88"]
    └── GAP  CONTESTED_EVIDENCE: standard-ship vs. cold-chain conflict — verify latest product spec
```

Because the trace is structured and persisted inside the `.kgraph`:

- **Agents show their exact references:** Every derived claim links down to observed facts and source identifiers (catalog rows, merchant feeds, PDF pages, PIM/ERP exports, emails).
- **Conflicts and blind spots surface explicitly:** Supporting facts, rebutting counter-evidence (`REBUTTAL`), and automatic gap diagnostics (`CONTESTED_EVIDENCE`, `UNCERTAIN_OPINION`, `MISSING_PROVENANCE`, `MISSING_SUPPORT`) tell the agent — and your operations or merchandising team — exactly what is solid and what needs human follow-up.
- **Portable and audit-ready:** Export traces as bounded JSON or standard **W3C PROV** provenance records, or browse them visually in **[Contextual Intelligence (`:8083`)](./contextual-intelligence-walkthrough.md)** (Graph Explorer, Fact Sheets, and entailment traces).

---

> [!TIP]
> **Benchmark-Backed Configuration Defaults (With Disclaimer):** Across Kompile's **118-suite live evaluation** (`2026-12-17` baseline on Claude Opus 5.5 `--effort low`, `0` runtime errors), the highest-leverage defaults for messy catalogs, spreadsheets, and multi-file operations are:
> 1. **Keep `$0` header-preserving table chunking & deterministic table `.kgraph` ON** (`preserveHeadings`, `preserveTableHeaders`, `newlineAlignedOverlap`, `preserveRawTextForTables`, `deterministicTableGraphExtraction`) and use `graph_aggregate` for exact counts/sums — avoid pasting whole workbooks or 600 KB filings into prompts.
> 2. **Turn on semantic `.kgraph` + agentic `graph_search` / `ask_graph_verify`** when questions join entities across separate files, span `100 KB+` binders, omit literal entity anchors (pair with hybrid `VECTOR_INDEXING`, keeping `optimizerFp16: false`), or require strict `SUPPORTED`/`REFUTED`/`UNKNOWN` gating.
>
> *Disclaimer: Baseline results reflect a `2026-12-17` snapshot on Claude Opus 5.5 (`--effort low`) over stratified `N = 4–20` public RAG slices and full-dataset memory suites; re-validate on a slice of your own data via `evals/run.sh` before locking production settings.* See **[Practical Recommendations: Choosing the Right Mode →](../concepts/graph-benchmarks.md#practical-recommendations)** and **[Krucible →](/krucible/)**.

## 5. Quick recipe: wrangle messy catalogs into a reasoned `.kgraph`

Start locally in any data folder with zero server setup, then add visual exploration or scheduled multi-source crawls when your team needs them:

```bash
# 1. Install the Kompile runtime + local-runtime add-on
curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash
kompile install local-runtime

# 2. Optional: add the visual Graph Explorer, Fact Sheets & live reasoning UI (:8083)
#    and managed multi-source crawl pool (:8082)
kompile install contextual-intelligence
kompile install crawl-manager

# 3. Open your data workspace and start chatting (or launch the browser UI)
cd /path/to/catalog-workspace
kompile chat --web
```

Then ask your agent in plain English:
> *"Crawl the product feeds, spreadsheets, and vendor PDFs in `./data/`, inspect the discovered entity types and ambiguous item/SKU classifications, reconcile aliases, and answer which active listings or bundles have conflicting shipping or handling rules — include the reasoning trace and source row references for every claim."*

---

## Where to go next

- **[Vertical Guide: SKUs, Logistics, E-Commerce & Type Hierarchies](./sku-catalog-type-hierarchies.md)** — how item category hierarchies, subclass inheritance, multi-typing, and fuzzy memberships let agents classify messy SKUs and answer compliance/fulfillment questions
- **[Worked Example 1: Large-SKU Catalog & Logistics Test Case](./worked-examples.md#example-1-large-sku-catalog-logistics-test-case)** — concrete 1,870-SKU fixture layout, exact MCP tool calls, observed trace output, and pass/fail test assertions
- **[Worked Example 2: Invoices, Transactions & Reconciliation Test Case](./worked-examples.md#example-2-invoices-transactions-reconciliation-test-case)** — concrete 2,400-row ledger + PDF invoice + bank settlement fixture, 3-way matching, duplicate/superseded exclusion, and stated-vs-computed reconciliation trace
- **[Ontologies, Type Schemas & Fuzzy Types](../concepts/ontologies-and-type-schemas.md)** — how `GraphSchema`, hierarchies, and graded fuzzy memberships handle messy, overlapping types
- **[Knowledge Graphs & Grounded Reasoning](../concepts/graphs-and-reasoning.md)** — the 5-step golden path and all 21 `graph_reasoning_query` operations
- **[Reasoning Traces & Explainability](../concepts/reasoning-traces.md)** — step kinds, rebuttals, gap analysis, `.kgraph` trace storage, and W3C PROV export
- **[Walkthrough: Crawling PDFs & Querying Knowledge Graphs](./pdf-crawl-graph-walkthrough.md)** — hands-on local and remote crawl + verification tutorial
- **[Walkthrough: Contextual Intelligence (`:8083`)](./contextual-intelligence-walkthrough.md)** & **[Crawl Manager (`:8082`)](./crawl-manager-walkthrough.md)** — visual Graph Explorer, Fact Sheets, and managed multi-source crawling

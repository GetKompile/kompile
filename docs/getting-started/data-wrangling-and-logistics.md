# Large-Scale Data Wrangling & Large-SKU Logistics

Answering complex operational questions over **tons of messy, heterogeneous data** is one of the hardest jobs in enterprise AI. Nowhere is this sharper than in **large-SKU logistics** — where tens of thousands of products live across supplier spreadsheets, warehouse manifests, bills of materials, compliance PDFs, ERP exports, invoices, Slack threads, and email chains.

In real catalogs, **types are ambiguous and inconsistent**: the same product shows up under three supplier aliases, sits in overlapping categories (e.g., both a perishable food item and a temperature-controlled import), lacks a clean varietal or hazard code in half the source sheets, or was quietly discontinued in one warehouse while still listed in another.

Plain keyword search and vector RAG break down here: they retrieve paragraphs that *sound* relevant, cannot reconcile conflicting or uncertain types across records, cannot walk multi-hop relationships reliably, and leave the agent guessing without showing where an answer came from.

Kompile gives federated agents a structured pipeline to **pull messy data across systems, sort through ambiguous types, run multi-hop reasoning, and leave inspectable reasoning traces so every agent shows its references.**

---

## End-to-end flow: from messy data to cited multi-hop answers

```mermaid
flowchart LR
    SRC["Messy Sources Across Systems\nSpreadsheets • Supplier PDFs • Invoices\nERP Exports • Slack • Jira • Email • Drive"] --> CRAWL["1. Federated Ingestion\nkompile sources • crawl_source\nCrawl Manager (:8082) / local-runtime"]
    CRAWL --> TYPE["2. Sort Ambiguous Types\nType Schemas • Ontologies\nEntity Dedup • Fuzzy Type Memberships"]
    TYPE --> REASON["3. Multi-Hop Reasoning\nPortable .kgraph • Graph Queries\nVerification • Counterfactual Scenarios"]
    REASON --> TRACE["4. Inspectable Reasoning Traces\nRules Fired • Observed Facts • Source Citations\nRebuttals & Missing-Data Gaps"]
    TRACE --> AGENT["Agent Shows Its References\nVerified Answer + Exact Evidence Trail"]
```

---

## 1. Connect agents across disparate data systems

Operational data rarely lives in one clean warehouse. Kompile lets agents access and ingest data across machines and systems without requiring a giant upfront ETL rewrite:

- **Unified Sources (`/sources`):** Connect local directories, network shares, team object stores (S3/R2), encrypted peer machines (`kompile peer`), and workspace/ERP integrations (Google Drive, OneDrive, Slack, Confluence, Jira, Notion, Email, ERP connectors) through one registry. See **[Peers & Sources](../concepts/peers-and-sources.md)**.
- **Folder-local or managed crawling:** Start right in a project folder by adding `local-runtime` (`kompile install local-runtime`) to parse 18+ formats (spreadsheets, PDFs, scanned documents via OCR, Office files, Markdown, HTML) into a portable **`.kgraph` knowledge graph** — a self-contained archive storing entities, relationships, source excerpts, and reasoning models. When your corpus grows to continuous schedules or large multi-source pipelines, overlay **[Crawl Manager (`:8082`)](./crawl-manager-walkthrough.md)** or scale out with **[Kompile Server](/server/)**.
- **Parallel data-wrangling agents:** Dispatch governed worker agents (`multi_task`) across shards of catalogs, regional supplier folders, or document batches — with built-in spend caps and mandatory progress reports — so agents normalize and cross-check messy inputs continuously. See **[Subagents](../concepts/subagents.md)**.

---

## 2. Sort through ambiguous types instead of forcing brittle buckets

In large-SKU logistics, forcing every record into a single hard-coded category either drops edge-case products or silently misclassifies them. Kompile separates typing into three practical layers inside every `.kgraph` (see **[Ontologies, Type Schemas & Fuzzy Types](../concepts/ontologies-and-type-schemas.md)**):

1. **Type Schemas & Hierarchies:** Define or infer domain entity types (such as `SKU`, `Supplier`, `Warehouse`, `Carrier`, `Shipment`, `ComplianceRule`) with parent-child inheritance and expected relationship patterns — choosing `NONE`, `LENIENT`, or `STRICT` extraction modes depending on how messy the incoming feed is.
2. **Entity Deduplication Across Messy Aliases:** Merge duplicate records (for example, `"Cab Sauv 750ml"`, `"Cabernet Sauvignon 750"`, and `"SKU-4410-CS"` appearing across three regional spreadsheets) into one canonical entity while preserving every source reference and attribute.
3. **Crisp + Fuzzy Type Memberships:** Keep hard-asserted classifications (e.g., `SKU`, `Beverage`) separate from **fuzzy (graded) memberships** carrying a confidence degree in `[0.0, 1.0]` and provenance — such as `ColdChainEligible: 0.88`, `HazmatCandidate: 0.62`, or `DiscontinuedRisk: 0.74`.

Because fuzzy memberships propagate upward through type hierarchies and survive entity merges, agents can **sort and filter ambiguous SKUs explicitly** ("show all active SKUs with `ColdChainEligible >= 0.7`, and separately list the 108 SKUs missing a classification") rather than silently treating uncertainty as truth or zero.

---

## 3. Run multi-hop reasoning for complex logistics questions

Once messy records are typed and linked, agents can answer questions that span multiple systems and hops — questions a single-chunk vector lookup cannot solve:

- *"Which active SKUs in our Northeast fulfillment centers depend on a single-source supplier affected by the Rotterdam port advisory, and which qualified alternate suppliers have compliant inventory?"*
- *"How many distinct wine varietals do we carry across 1,800+ active SKUs once supplier aliases are reconciled, which SKUs lack a varietal classification, and which discontinued rows were excluded?"*
- *"If Supplier B's lead time slips by 10 days, which downstream assemblies and open customer orders miss their SLA?"*

Agents use plain-English graph and reasoning tools over the same `.kgraph` — no formal logic syntax required (see **[Knowledge Graphs & Grounded Reasoning](../concepts/graphs-and-reasoning.md)**):

| What the agent needs to do | Built-in MCP Tool |
|---|---|
| **Inspect active types, relations & counts** | `knowledge_graph` (`list_predicates`, `get_ontology`) or `graph_reasoning_query` (`SCHEMA`) |
| **Walk multi-hop patterns & shortest paths** | `ask_graph_query` (pattern matching across hops) and `graph_reasoning_query` (`PATH`, `NEIGHBORS`, `TIMELINE`) |
| **Verify a claim before stating it** | `ask_graph_verify` → returns `SUPPORTED`, `REFUTED`, or `UNKNOWN` with supporting and counter-evidence (and optional point-in-time filtering) |
| **Test "what-if" supply chain interventions** | `graph_reasoning_query` (`CALCULATE`, `SCENARIO`, `SOLVE_TARGET`) and probabilistic what-if queries (`graph_psl`, `graph_bayes`, `ask_graph_mebn`) |
| **Inspect why a link holds — or fails** | `graph_reasoning_query` (`WHY` and `WHY_NOT` — showing which missing facts or paths would change the outcome) |

---

## 4. Leave reasoning traces so every agent shows its references

In high-stakes logistics and data operations, an answer without references is unusable — and a smooth LLM summary can hide conflicting spreadsheets or missing rows.

Every reasoning engine in Kompile normalizes its work into a single, walkable proof tree called a **[Reasoning Trace](../concepts/reasoning-traces.md)**. Agents examine these traces directly (via `ask_graph_explain`, `ask_graph_explain_fused`, `graph_reason`, and `ask_graph_claim`) before reporting back to a user or taking action:

```text
INFERENCE  "requiresColdChain(SKU-4410)"               [confidence=0.88]
├── RULE   "temp_controlled_category_rule"             [w=2.0, dir=up]
│   ├── FACT  "fuzzyType(SKU-4410, ColdChainEligible)" [degree=0.88, source="supplier-feed-q3.xlsx#row-142"]
│   └── FACT  "suppliedBy(SKU-4410, AlpineFoods)"      [source="erp-sku-master-2026.csv#row-4410"]
├── FACT   "warehouseZone(WH-NE-02, AmbientOnly)"      [source="warehouse-capabilities.pdf#p4"]
└── REBUTTAL "legacyCatalogTag(SKU-4410, DryGoods)"    [source="2024-catalog-archive.xlsx#row-88"]
    └── GAP  CONTESTED_EVIDENCE: ambient vs. cold-chain tag conflict — verify latest spec sheet
```

Because the trace is structured and persisted inside the `.kgraph`:

- **Agents show their exact references:** Every derived claim links down to observed facts and source identifiers (spreadsheet rows, PDF pages, ERP exports, emails).
- **Conflicts and blind spots surface explicitly:** Supporting facts, rebutting counter-evidence (`REBUTTAL`), and automatic gap diagnostics (`CONTESTED_EVIDENCE`, `UNCERTAIN_OPINION`, `MISSING_PROVENANCE`, `MISSING_SUPPORT`) tell the agent — and your operations team — exactly what is solid and what needs human follow-up.
- **Portable and audit-ready:** Export traces as bounded JSON or standard **W3C PROV** provenance records, or browse them visually in **[Contextual Intelligence (`:8083`)](./contextual-intelligence-walkthrough.md)** (Graph Explorer, Fact Sheets, and entailment traces).

---

## 5. Quick recipe: wrangle messy data into a reasoned `.kgraph`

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
cd /path/to/logistics-workspace
kompile chat --web
```

Then ask your agent in plain English:
> *"Crawl the spreadsheets and supplier PDFs in `./data/`, inspect the discovered entity types and ambiguous SKU classifications, reconcile aliases, and answer which active cold-chain SKUs depend on single-region suppliers — include the reasoning trace and source sheet references for every claim."*

---

## Where to go next

- **[Ontologies, Type Schemas & Fuzzy Types](../concepts/ontologies-and-type-schemas.md)** — how `GraphSchema`, hierarchies, and graded fuzzy memberships handle messy, overlapping types
- **[Knowledge Graphs & Grounded Reasoning](../concepts/graphs-and-reasoning.md)** — the 5-step golden path and all 21 `graph_reasoning_query` operations
- **[Reasoning Traces & Explainability](../concepts/reasoning-traces.md)** — step kinds, rebuttals, gap analysis, `.kgraph` trace storage, and W3C PROV export
- **[Walkthrough: Crawling PDFs & Querying Knowledge Graphs](./pdf-crawl-graph-walkthrough.md)** — hands-on local and remote crawl + verification tutorial
- **[Walkthrough: Contextual Intelligence (`:8083`)](./contextual-intelligence-walkthrough.md)** & **[Crawl Manager (`:8082`)](./crawl-manager-walkthrough.md)** — visual Graph Explorer, Fact Sheets, and managed multi-source crawling

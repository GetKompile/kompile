# Worked Examples: End-to-End Platform Walkthroughs

These four worked examples show how teams use Kompile as a **federated agent runtime** in practice — with exact prompts, CLI commands, [MCP tool](../mcp/tools.md) calls, expected outputs, and verification checks:

1. **[Example 1: Large-SKU Catalog & Logistics Test Case](#example-1-large-sku-catalog-logistics-test-case)** — Wrangling messy multi-source catalog data (e-commerce listings, bundles, vendor feeds, warehouse specs, and email advisories), sorting ambiguous types, running multi-hop reasoning, inspecting reasoning traces with references, and defining concrete pass/fail test assertions *(designed as a blueprint for an upcoming runnable tutorial)*.
2. **[Example 2: Invoices, Transactions & Reconciliation Test Case](#example-2-invoices-transactions-reconciliation-test-case)** — Reconciling messy vendor PDF invoices, ERP/AP ledgers, payment/bank transaction feeds, purchase orders, and dispute emails — catching duplicate or superseded invoices, sorting ambiguous spend categories with fuzzy types, running 3-way matching, and auditing stated-vs-computed discrepancies with full reasoning traces.
3. **[Example 3: 24/7 Federated Software Factory](#example-3-24-7-federated-software-factory)** — Coordinating diverse agents across a laptop and build workstation to ship a multi-module change with mechanical guardrails, staged drafts, fail-closed LSP verification, quorum code review, and test milestones.
4. **[Example 4: Cross-System Incident — Joining Messy Operational Data With Code](#example-4-cross-system-incident-joining-messy-operational-data-with-code)** — Tracing a live e-commerce shipping-policy bug from a reasoning trace in a `.kgraph` knowledge graph directly to a code fix, then sharing the learned skill across paired machines.

> [!NOTE]
> Every example uses Kompile's two-folder layout explained in **[Projects](./projects.md)**: global sign-ins and defaults live in `~/.kompile/`, while each repository or data workspace gets its own isolated `<project>/.kompile/` folder automatically.

---

## Example 1: Large-SKU Catalog & Logistics Test Case

This worked example defines a realistic **high-volume item test case** spanning e-commerce and logistics. It demonstrates why plain keyword or vector search fails when item types are ambiguous across messy feeds — and shows the exact Kompile workflow that reconciles aliases, sorts fuzzy types across item hierarchies (see **[SKUs, Logistics & Type Hierarchies](./sku-catalog-type-hierarchies.md)**), executes multi-hop queries, and leaves an auditable **[Reasoning Trace](../concepts/reasoning-traces.md)** so the agent cites every reference.

### The messy dataset (`./catalog-fixture/`)

Suppose a retailer and fulfillment operator drops five uncleaned exports from different systems into one workspace folder:

| File | Source System | Size / Messiness Injected Into the Test Case |
|---|---|---|
| `erp-sku-master-2026.csv` | ERP master export | **1,870 rows** (1,847 active SKUs + 23 discontinued SKUs). Contains inconsistent naming (`"Cab Sauv 750ml"`, `"Cabernet Sauvignon 750"`, `"SKU-4410-CS"`), **108 rows missing a category/varietal**, and supplier IDs. |
| `storefront-listings-q4.csv` | E-commerce PIM / storefront | Active storefront listings, promo flags, and multi-item bundles (e.g., `HolidayBox-12` containing `SKU-4410` and `SKU-8821`), plus stale `"StandardShip"` tags copied from a 2024 archive. |
| `vendor-handling-sheets.xlsx` | Supplier spreadsheets | Multi-tab handling specs noting temperature limits (2–8 °C), lithium-ion battery watt-hours, and regional import restrictions — using vendor part numbers rather than internal SKU IDs. |
| `warehouse-capabilities.pdf` | Operations manual (mixed text + scanned table) | Fulfillment center specs showing `WH-NE-02` is `AmbientOnly` (no cold-chain storage) while `WH-MW-01` has certified cold storage. |
| `supplier-advisory-q4.eml` | Operations email | Unstructured email warning that `AlpineFoods` (single-region supplier for 14 chilled SKUs) faces a 12-day port delay and naming `NordicValley` as an approved secondary supplier for 9 of those SKUs. |

### Target questions the test case must answer accurately

1. **Type sorting & catalog coverage:** *"How many distinct wine varietals and cold-chain-eligible SKUs do we actively carry once vendor aliases are merged, which active SKUs are missing a classification, and how many discontinued SKUs were excluded?"*
2. **Multi-hop e-commerce & fulfillment compliance:** *"Which active storefront bundles advertise `StandardShip` even though one of their component SKUs requires cold-chain handling or routes through an `AmbientOnly` fulfillment center (`WH-NE-02`)?"*
3. **Supply disruption & substitution with references:** *"Which active cold-chain SKUs depend on `AlpineFoods` during the Q4 port delay, which ones have a qualified alternate supplier, and what exact source rows back every claim?"*

---

### Step 1 — Initialize the workspace & preview ingestion (dry run first)

Install Kompile and the **`local-runtime`** add-on (which adds folder-local document parsing, dense search, and portable `.kgraph` knowledge graphs with zero server setup — see **[Local Runtime Walkthrough](./local-runtime-walkthrough.md)**):

```bash
curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash
kompile install local-runtime

# Optional: add visual Graph Explorer & Fact Sheets (:8083) and managed Crawl Manager (:8082)
kompile install contextual-intelligence
kompile install crawl-manager

cd ./catalog-fixture
kompile project init --pdf-routing AUTO
kompile chat --web    # or `kompile chat` in the terminal
```

Before writing anything to disk, prompt the agent in plain English to inspect pipelines and run a dry-run preview:

> **Prompt:** *"Discover available crawl pipelines and run a dry-run preview on `./catalog-fixture` so I can verify how CSVs, spreadsheets, emails, and `warehouse-capabilities.pdf` will be parsed before indexing."*

Behind the scenes, the agent calls `crawl_discover` and `crawl_documents` with `dryRun: true`, confirming that `warehouse-capabilities.pdf` routes its scanned table page through OCR while the spreadsheets, CSVs, and `.eml` files route through structured table and text loaders.

---

### Step 2 — Crawl into a portable `.kgraph` and bind the catalog schema

Now run the real crawl and attach a domain **[Type Schema & Ontology](../concepts/ontologies-and-type-schemas.md)** so Kompile knows how `Product`, `SKU`, `Bundle`, `StorefrontListing`, `Supplier`, and `Warehouse` relate — while keeping extraction `LENIENT` enough to capture unexpected messy tags as soft candidates:

> **Prompt:** *"Crawl `./catalog-fixture` into this project's local `.kgraph` with entity deduplication and graph learning enabled. Then bind a catalog ontology defining `SKU` and `Bundle` as subtypes of `Product`, relationship patterns for `CONTAINS_SKU`, `SUPPLIED_BY`, `STORED_AT`, and `LISTED_AS`, and a disjoint constraint between `ColdChainEligible` and `AmbientOnly`."*

Behind the scenes, the agent invokes `crawl_documents` (storing the portable graph at `<project>/.kompile/graph.kgraph`) and binds the schema with `knowledge_graph`:

```json
{
  "tool": "knowledge_graph",
  "arguments": {
    "action": "bind_ontology",
    "ontology_schema_json": "{\"nodeTypes\":[{\"label\":\"Product\"},{\"label\":\"SKU\",\"parentType\":\"Product\"},{\"label\":\"Bundle\",\"parentType\":\"Product\"},{\"label\":\"StorefrontListing\"},{\"label\":\"Supplier\"},{\"label\":\"Warehouse\"}],\"patterns\":[\"(Bundle)-[:CONTAINS_SKU]->(SKU)\",\"(StorefrontListing)-[:LISTED_AS]->(Product)\",\"(SKU)-[:SUPPLIED_BY]->(Supplier)\",\"(SKU)-[:STORED_AT]->(Warehouse)\"]}"
  }
}
```

It then verifies what types and potential violations exist using `graph_reasoning_query` (`operation="SCHEMA"`) and `knowledge_graph` (`action="ontology_conformance"`).

---

### Step 3 — Sort through ambiguous & fuzzy SKU types

Instead of letting an LLM eyeball thousands of rows, the agent queries crisp vs. **[Fuzzy Type Memberships](../concepts/ontologies-and-type-schemas.md)** directly so borderline, multi-category, and unclassified SKUs stay explicit:

```json
{
  "tool": "knowledge_graph",
  "arguments": {
    "action": "list_nodes",
    "node_type": "SKU",
    "include_fuzzy_types": true,
    "min_type_confidence": 0.6
  }
}
```

What this surfaces cleanly:
- **Consolidated aliases:** `"Cab Sauv 750ml"`, `"Cabernet Sauvignon 750"`, and `"SKU-4410-CS"` resolve to one canonical `SKU-4410` entity while preserving all three source references.
- **Graded memberships instead of guesses:** `SKU-4410` carries crisp types `["SKU", "Product", "PerishableGoods"]` alongside fuzzy memberships `ColdChainEligible: 0.88` (from `vendor-handling-sheets.xlsx#row-142`) and `RegionalImportRestricted: 0.64`.
- **Explicit coverage accounting:** The agent reports `1,847 active SKUs` (23 discontinued excluded), `94% classified`, and explicitly lists the `108` active SKUs missing a varietal/category column rather than silently dropping them.

---

### Step 4 — Run multi-hop reasoning across listings, bundles, warehouses & suppliers

Next, ask Question 2 and Question 3. The agent runs structured multi-hop pattern queries and claim checks instead of relying on single-chunk similarity:

```json
{
  "tool": "ask_graph_query",
  "arguments": {
    "conjuncts": [
      { "predicate": "containsSku", "args": ["?bundle", "?sku"] },
      { "predicate": "ColdChainEligible", "args": ["?sku"] },
      { "predicate": "storedAt", "args": ["?sku", "?warehouse"] },
      { "predicate": "AmbientOnly", "args": ["?warehouse"] }
    ]
  }
}
```

```json
{
  "tool": "graph_reasoning_query",
  "arguments": {
    "operation": "WHY_NOT",
    "entity": "HolidayBox-12",
    "target": "StandardShip",
    "relationTypes": ["ELIGIBLE_FOR"]
  }
}
```

For supply-chain impact, the agent walks `SKU → SUPPLIED_BY → AlpineFoods` intersected with `ColdChainEligible` and checks alternate `SUPPLIED_BY` candidates (`NordicValley`) from `supplier-advisory-q4.eml`.

---

### Step 5 — Examine the Reasoning Trace so the agent shows its references

Before presenting its final report, the agent pulls the walkable **[Reasoning Trace](../concepts/reasoning-traces.md)** via `ask_graph_explain`, `ask_graph_explain_fused`, or `ask_graph_claim`:

```json
{
  "tool": "ask_graph_explain",
  "arguments": {
    "atom": "requiresSpecialHandling(SKU-4410)"
  }
}
```

**Observed trace returned to the agent:**

```text
INFERENCE  "requiresSpecialHandling(SKU-4410)"          [confidence=0.88]
├── RULE   "temp_or_restricted_handling_rule"           [w=2.0, dir=up]
│   ├── FACT  "fuzzyType(SKU-4410, ColdChainEligible)"  [degree=0.88, source="vendor-handling-sheets.xlsx#row-142"]
│   └── FACT  "containsSku(HolidayBox-12, SKU-4410)"    [source="storefront-listings-q4.csv#row-4410"]
├── FACT   "warehouseZone(WH-NE-02, AmbientOnly)"       [source="warehouse-capabilities.pdf#p4"]
└── REBUTTAL "legacyCatalogTag(SKU-4410, StandardShip)" [source="storefront-listings-q4.csv#row-88"]
    └── GAP  CONTESTED_EVIDENCE: storefront StandardShip tag conflicts with 2-8C supplier spec
```

Because the trace explicitly exposes `FACT` sources, `RULE` firings, `REBUTTAL` counter-evidence, and `GAP` diagnostics, the agent reports back with **verifiable references** (exact filenames and row/page citations) and flags the stale `StandardShip` tag on `HolidayBox-12` for remediation rather than smoothing over the conflict.

---

### Test case acceptance criteria (pass / fail checklist)

When turning this worked example into an automated benchmark or hands-on tutorial, verify every assertion below:

| Assertion | What Must Pass | How to Verify |
|---|---|---|
| **1. Alias deduplication** | `"Cab Sauv 750ml"`, `"Cabernet Sauvignon 750"`, and `"SKU-4410-CS"` merge into **1** canonical entity with all 3 source links preserved. | `knowledge_graph` (`search_nodes`) + source provenance list |
| **2. Lifecycle & coverage accounting** | Exactly 23 discontinued rows are excluded from active counts; the 108 unclassified SKUs are enumerated explicitly (never silently dropped). | `graph_reasoning_query` (`SCHEMA`) + `list_nodes` |
| **3. Fuzzy type preservation** | `SKU-4410` retains crisp `SKU` membership and `ColdChainEligible` fuzzy degree `>= 0.8` without losing conflicting legacy tags. | `knowledge_graph` (`list_nodes`, `include_fuzzy_types=true`) |
| **4. Multi-hop bundle violation** | `HolidayBox-12` is flagged via 3+ hops (`Bundle → SKU → ColdChainEligible` + `SKU → WH-NE-02 AmbientOnly`). | `ask_graph_query` + `ask_graph_verify` |
| **5. Reference & conflict trace** | `ask_graph_explain` / `ask_graph_claim` cites exact source files/rows, surfaces the `StandardShip` `REBUTTAL`, and emits `CONTESTED_EVIDENCE`. | `ask_graph_explain` + `ask_graph_explain_fused` |
| **6. Substitution accuracy** | Identifies all 14 `AlpineFoods` chilled SKUs, lists the 9 covered by `NordicValley`, and flags the remaining 5 single-source SKUs with zero hallucinated alternates. | `ask_graph_query` + `ask_graph_verify` |

---

## Example 2: Invoices, Transactions & Reconciliation Test Case

High-volume **invoices, payment transactions, and accounting ledgers** suffer from the exact same messy-data problems as large-SKU catalogs: vendor aliases (`"Apex Cloud LLC"` vs. `"APEX CLOUD SERVICES INC."`), scanned PDF invoices alongside structured ERP CSV exports, superseded or duplicate billings, partial credit memos, multi-currency settlements, and ambiguous spend categories (`CapEx` vs. `OpEx`, recurring SaaS vs. one-time professional services, pass-through freight vs. unit cost).

This worked example defines a **reconciliation test case** that pairs automated document/ERP ingestion with type sorting, multi-hop 3-way matching, quantitative validation, and auditable **[Reasoning Traces](../concepts/reasoning-traces.md)**.

### The messy dataset (`./finance-fixture/`)

| File | Source System | Size / Messiness Injected Into the Test Case |
|---|---|---|
| `ap-ledger-q3.csv` | ERP / AP export (or live ERP OData feed) | **2,400 transaction rows** across 95 vendors, including **14 duplicate postings** (same invoice submitted under slightly different invoice IDs like `INV-8841` and `INV-8841-R1`), **9 credit memos**, and **82 rows** with ambiguous or blank GL/cost-center categories. |
| `bank-settlements-q3.csv` | Payment processor / bank feed | Actual settled wire, ACH, and card payouts with FX conversions, batched payouts covering multiple invoices, and 3 unsettled/pending disbursements. |
| `purchase-orders-2026.xlsx` | Procurement workbook | Approved PO line items, unit price caps, contracted payment terms (`Net 30`), and a legacy `"v1 — Do not use"` tab that was superseded by `"v2 — Approved"`. |
| `vendor-invoices/` | Mixed text + scanned PDFs | 40 vendor PDF invoices (including scanned freight bills with line-item tables) where 4 invoices exceed their PO unit price cap or bill a freight surcharge excluded by contract. |
| `ap-disputes-q3.eml` | Finance & vendor emails | Unstructured email threads approving one price exception, disputing a duplicate charge (`INV-8841-R1`), and quoting a stated Q3 spend summary (`$4.20M`) that disagrees with the deduplicated ledger sum (`$4.05M`). |

### Target questions the test case must answer accurately

1. **Duplicate, superseded & credit-memo hygiene:** *"Which Q3 invoices are duplicates, superseded revisions, or partially offset by credit memos — and what is the true deduplicated payable total once superseded tabs and duplicates are excluded?"*
2. **Multi-hop 3-way matching (PO → Invoice → Settlement):** *"Which vendor invoices in Q3 exceed their approved PO unit price or lack a matching approved PO/email exception, and which ones were already paid out in the bank settlement feed?"*
3. **Ambiguous transaction categorization & stated-vs-computed reconciliation:** *"Which transactions are ambiguous between `CapEx`, `OpEx`, and `PassThroughFreight` (or missing a cost center), and why does the Q3 summary email (`$4.20M`) differ from the reconciled line-item total (`$4.05M`) — showing every source reference?"*

---

### Step 1 — Ingest mixed PDFs, spreadsheets, ledgers & emails into `.kgraph`

```bash
cd ./finance-fixture
kompile project init --pdf-routing AUTO
kompile chat --web    # or `kompile chat`
```

*(If your invoices and ledger rows live in an ERP system rather than CSV exports, configure a named ERP connector via `kompile auth source erp` and crawl directly with `crawl_documents` / `kompile sources`.)*

Run a dry-run preview first (`crawl_discover` + `crawl_documents` with `dryRun: true`) so scanned freight PDFs route through OCR while text PDFs, `.xlsx` tabs, CSV ledgers, and `.eml` threads route through structured table and text loaders — then run the real crawl to build `<project>/.kompile/graph.kgraph`.

---

### Step 2 — Bind the invoice & transaction ontology

Bind a financial reconciliation **[Type Schema & Ontology](../concepts/ontologies-and-type-schemas.md)** defining `Vendor`, `PurchaseOrder`, `Invoice`, `CreditMemo`, `PaymentTransaction`, `CostCenter`, and `ApprovalException`, along with disjoint rules (e.g., `SupersededDocument` is disjoint from `PayableInvoice`, and `DuplicateCharge` is disjoint from `ApprovedForPayout`):

```json
{
  "tool": "knowledge_graph",
  "arguments": {
    "action": "bind_ontology",
    "ontology_schema_json": "{\"nodeTypes\":[{\"label\":\"Vendor\"},{\"label\":\"FinancialDocument\"},{\"label\":\"PurchaseOrder\",\"parentType\":\"FinancialDocument\"},{\"label\":\"Invoice\",\"parentType\":\"FinancialDocument\"},{\"label\":\"CreditMemo\",\"parentType\":\"FinancialDocument\"},{\"label\":\"PaymentTransaction\"},{\"label\":\"CostCenter\"}],\"patterns\":[\"(Invoice)-[:BILLED_BY]->(Vendor)\",\"(Invoice)-[:AGAINST_PO]->(PurchaseOrder)\",\"(PaymentTransaction)-[:SETTLES]->(Invoice)\",\"(CreditMemo)-[:CREDITS]->(Invoice)\",\"(Invoice)-[:CHARGED_TO]->(CostCenter)\"]}"
  }
}
```

---

### Step 3 — Sort ambiguous transaction types & flag duplicate/disputed candidates

Query crisp + **[Fuzzy Type Memberships](../concepts/ontologies-and-type-schemas.md)** so borderline accounting classifications and high-risk duplicate postings are separated cleanly instead of silently auto-posted:

```json
{
  "tool": "knowledge_graph",
  "arguments": {
    "action": "list_nodes",
    "node_type": "Invoice",
    "include_fuzzy_types": true,
    "min_type_confidence": 0.65
  }
}
```

This lets the agent explicitly bucket:
- **Reconciled vendor aliases:** `"Apex Cloud LLC"` and `"APEX CLOUD SERVICES INC."` merge into one canonical vendor while keeping original invoice text provenance.
- **Graded transaction & risk types:** e.g. `INV-8841-R1` carries `DuplicateInvoiceRisk: 0.91` and `DisputedCharge: 0.87`, while uncategorized hardware/setup line items carry `CapExCandidate: 0.78` vs. `OpExCandidate: 0.54` — alongside an explicit list of the `82` rows missing a cost center.

---

### Step 4 — Run multi-hop 3-way matching, timeline & quantitative checks

Walk `PurchaseOrder → Invoice → PaymentTransaction` and verify point-in-time validity (`validAt` / `TIMELINE`) and formula/reconciliation checks (`CALCULATE` / `WHY_NOT`):

```json
{
  "tool": "ask_graph_query",
  "arguments": {
    "conjuncts": [
      { "predicate": "againstPo", "args": ["?inv", "?po"] },
      { "predicate": "settles", "args": ["?txn", "?inv"] },
      { "predicate": "ExceedsPoCap", "args": ["?inv"] }
    ]
  }
}
```

```json
{
  "tool": "graph_reasoning_query",
  "arguments": {
    "operation": "WHY_NOT",
    "entity": "INV-8841-R1",
    "target": "ApprovedForPayout",
    "relationTypes": ["HAS_STATUS"]
  }
}
```

---

### Step 5 — Inspect the Reasoning Trace for audit-ready references

The agent calls `ask_graph_explain` / `ask_graph_claim` so every flagged anomaly and reconciled total carries a complete proof tree down to exact PDF pages, CSV rows, and email approvals:

```text
VALIDATION "reconciledPayableTotal(Q3-2026) = $4,050,000" [confidence=0.90]
├── CALCULATION "sumDeduplicatedInvoices(Q3-2026)"        [contributors=2377, excluded=23]
│   ├── FACT  "invoiceAmount(INV-8841, $48,200)"          [source="vendor-invoices/apex-8841.pdf#p1"]
│   ├── FACT  "settledBy(TXN-99201, INV-8841, $48,200)"   [source="bank-settlements-q3.csv#row-412"]
│   └── REBUTTAL "duplicateOf(INV-8841-R1, INV-8841)"     [source="ap-ledger-q3.csv#row-1104; ap-disputes-q3.eml"]
├── VALIDATION "poPriceVariance(INV-9104, +$3,400)"       [source="purchase-orders-2026.xlsx#v2-row-67"]
│   └── FACT  "supersededTabExcluded(v1-Do-Not-Use)"      [source="purchase-orders-2026.xlsx#v1"]
└── REBUTTAL "statedSummaryTotal(Q3-2026, $4,200,000)"    [source="ap-disputes-q3.eml#msg-14"]
    └── GAP  CONTESTED_EVIDENCE: $150,000 delta (3.7%) — 14 duplicate postings & unapplied credit memos
```

### Test case acceptance criteria (pass / fail checklist)

| Assertion | What Must Pass | How to Verify |
|---|---|---|
| **1. Vendor & invoice dedup** | Duplicate postings (`INV-8841` / `INV-8841-R1`) and vendor aliases are linked and excluded from double-counting without deleting audit provenance. | `knowledge_graph` (`search_nodes`) + `ask_graph_explain` |
| **2. Superseded sheet exclusion** | Legacy `"v1 — Do not use"` PO tab is rejected in favor of `"v2 — Approved"` with explicit rule provenance. | `ask_graph_verify` + `ask_graph_explain` |
| **3. 3-way match accuracy** | All 4 over-PO-cap invoices are identified, the 1 email-approved exception is separated from the 3 unapproved variances, and already-settled items link to exact `bank-settlements-q3.csv` rows. | `ask_graph_query` + `graph_reasoning_query` (`PATH`/`WHY_NOT`) |
| **4. Ambiguous spend sorting** | Borderline `CapEx`/`OpEx`/`PassThroughFreight` transactions carry graded fuzzy memberships and the 82 rows lacking a cost center are listed explicitly. | `knowledge_graph` (`list_nodes`, `include_fuzzy_types=true`) |
| **5. Stated-vs-computed trace** | Reports both `$4.05M` computed and `$4.20M` stated, explains the `$150k` delta with `CALCULATION` + `REBUTTAL` + `CONTESTED_EVIDENCE` steps, and cites every source file/row/page. | `ask_graph_explain` + `ask_graph_claim` |
| **6. Credit memo & settlement status** | Applies all 9 credit memos to their parent invoices and accurately lists the 3 unsettled payouts. | `ask_graph_query` + `graph_reasoning_query` (`TIMELINE`) |

---

## Example 3: 24/7 Federated Software Factory

This worked example shows how an engineering team runs a **wide variety of agents across two machines** — a developer laptop and a shared build/GPU workstation — to implement, review, verify, and ship a multi-module feature without breaking builds or clobbering files.

### Setup: federate machines, shared team store & guardrails

```bash
# On both machines: install Kompile and onboard providers
curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash
kompile onboard

# Pair laptop <-> build-box over direct pinned TLS (no central server required)
kompile peer pair

# Attach a shared team source (e.g., S3/R2 or mounted team folder) for skills, roles & memories
kompile sources add team-store type=blob-store ref=team-archive components=memories,skills,roles,transcripts

# Initialize the repository's code index and open the multi-project browser workspace
cd /path/to/service-repo
kompile configure init
kompile code-index
kompile chat --web
```

Inside chat, lock in team guardrails with the interactive wizards (or ask your agent to preview them first):

1. `/enforcer` — enable deterministic pre-tool rules (read-before-edit, dedicated file/search/build tools, draft staging).
2. `/subagent-config` — cap concurrency to 3 workers, set token/USD/runtime limits, ban expensive frontier models (`*opus*`, `*astra*`, `*neon*`) from worker pools, and set a `/subagent-config failover` ladder so rate limits never stall overnight runs.
3. `/resources setup` — put heavy compile/test commands into serialized lanes so parallel workers never saturate the build box.
4. `/workflow create` — define a reusable team workflow (`planner` → `implementers` → `quorum-reviewers`) with an explicit approval gate before merging.

### Step-by-step execution loop

1. **Orient cheaply without context bloat:** The lead agent uses **[Local Code Index](../coding/code-index.md)** (`code_search`, `code_graph`) and **[File Context](../coding/file-context.md)** to map callers, blast radius, and open incidents across the repo before touching a line of code.
2. **Fan out parallel workers across mixed models (`multi_task`):**
   > **Prompt:** *"Split the webhook retry refactor into three independent slices — (1) core retry policy in `payments-core`, (2) HTTP client wiring in `payments-api`, and (3) integration tests — and dispatch parallel worker agents using economical worker models. Stage all changes as drafts and lock touched files."*
   - Each child worker acquires file locks via **[Edit Coordinator](../concepts/edit-coordinator-message-bus.md)**, stages changes cleanly off-tree with **[Draft Workflow](../coding/draft-workflow.md)** (`draft` / `draft_batch` in `.kompile/drafts.git`), and posts a mandatory `progress` report before exiting.
3. **Run background builds with reactive wake-ups (zero polling):** Heavy builds and test suites run asynchronously through `process` + `build` in governed resource lanes; Kompile wakes the lead agent automatically on completion and records real results in **[Automatic Test Milestones](../coding/test-milestones.md)** stamped with Git `HEAD`.
4. **Verify and review code before shipping:**
   - Run fail-closed **[LSP Checks](../coding/lsp.md)** (`lsp action=check`) across every touched file.
   - Launch a multi-model **`quorum_task`** code review (for example, pairing a Claude reviewer and a Codex/open-weight reviewer) against the staged draft diff to catch subtle race conditions or missing edge cases.
   - Inspect per-agent attribution in **[Diff Index](../coding/diff-index.md)** (`/diffs`) and apply the approved draft atomically (`draft` apply).
5. **Continue seamlessly 24/7:** Long sessions auto-compact (`/auto-compact`) while reloading active memories and skills; if a workstation reboots overnight, `kompile resume-all` restores active threads cleanly.

---

## Example 4: Cross-System Incident — Joining Messy Operational Data With Code {#example-4-cross-system-incident-joining-messy-operational-data-with-code}

Kompile's federated runtime shines when **messy operational data and production code collide** — for example, when an e-commerce team discovers that cold-chain bundles (`HolidayBox-12` from Example 1) are being offered 2-day standard shipping at checkout, or when a billing bug double-posts invoice revisions (`INV-8841-R1` from Example 2).

### Workflow across data, code, and peers

1. **Inspect the data conflict first (from the `.kgraph` workspace):**
   An agent runs `ask_graph_claim` / `ask_graph_explain` against the catalog `.kgraph` (locally or via a paired peer hosting the Contextual Intelligence companion on `:8083`) and confirms with exact citations that `HolidayBox-12` inherits `ColdChainEligible` (`degree=0.88`) from component `SKU-4410`, while the storefront feed only checked top-level bundle tags.
2. **Trace the bug into the checkout repository (from the code workspace):**
   In the same **[Web Harness](../concepts/web-harness.md)** (`kompile chat --web`), switch to the checkout service repo (side by side with the catalog workspace). Use `code_search` + `lsp` (`references`) to locate the shipping eligibility logic and verify that it reads bundle-level attributes without recursing into component SKUs.
3. **Stage, test, and review the fix:**
   Stage the fix in `draft` so bundle eligibility checks all component SKUs and respects fuzzy cold-chain thresholds, run `lsp action=check` plus targeted unit tests (captured by `/test-milestones`), and inspect the diff in `/diffs`.
4. **Publish the lesson across the entire team:**
   Save the root cause and remediation checklist as a project memory and reusable skill (`skill_manager`), then push it to the team's shared source:

   ```bash
   kompile sources push team-store --components memories,skills --yes
   ```

   Every teammate's agent — whether running Kompile chat, Claude Code, Codex, or Antigravity over MCP — can now recall the exact incident and shipping-eligibility rule on its very next turn.

---

## Next steps

- **Want to run the SKU/catalog or invoice/transaction workflows hands-on?** Follow **[Data Wrangling & Messy Catalogs](./data-wrangling-and-logistics.md)** and **[Crawling PDFs & Querying Knowledge Graphs](./pdf-crawl-graph-walkthrough.md)** — full runnable tutorials with downloadable sample fixtures are planned next based on Examples 1 and 2 above.
- **Setting up a team engineering fleet?** Continue to **[24/7 Software Factories](./software-factories.md)**, **[Hands-On Guide to Subagents](./subagent-walkthrough.md)**, and **[Connecting Peers & Remote Storage](./peer-walkthroughs.md)**.

---
layout: home
title: Krucible | Organize Messy Catalogs, Parts & Operational Data
titleTemplate: false
description: Clean up messy product catalogs, large SKU and parts lists, supplier spreadsheets, scanned PDFs, and ERP exports into organized, citation-backed answers — right on your own computer.
head:
  - - meta
    - property: og:image
      content: https://getkompile.github.io/kompile/images/logo/krucible-logo.jpg

hero:
  name: Krucible
  text: Make Sense of Messy Catalogs, Parts & Spreadsheets
  tagline: Turn thousands of inconsistent SKUs, supplier price sheets, bills of materials, scanned PDFs, and ERP exports into organized, trustworthy answers — right on your own computer, without hand-cleaning every file.
  image:
    src: /images/logo/krucible-logo.jpg
    alt: Krucible Logo
  actions:
    - theme: brand
      text: Try Krucible Today
      link: '#try-krucible'
    - theme: alt
      text: Full Krucible Docs ↗
      link: https://getkompile.github.io/Krucible/
    - theme: alt
      text: Hybrid Reasoning
      link: /concepts/hybrid-reasoning

features:
  - title: Built for Large Product Catalogs & Parts Lists
    details: Organize thousands of SKUs, industrial parts, and assemblies scattered across merchant feeds, supplier sheets, and warehouse exports — even when part numbers and categories don't line up.
    link: /getting-started/data-wrangling-and-logistics
    linkText: Catalogs & high-volume data
  - title: Drop In Real Spreadsheets & Scanned PDFs
    details: Bring in multi-tab Excel workbooks (keeping formulas and sheet locations intact), messy CSVs, scanned supplier bulletins, and invoices without rewriting files or building a cloud warehouse first.
    link: https://getkompile.github.io/Krucible/analysts/spreadsheets-and-pdfs
    linkText: Spreadsheets & PDFs guide
  - title: Match Duplicates & Spot Conflicting Files
    details: Automatically group spelling variations like "SKU-4410" vs "Cab Sauv 750ml" or "APEX IND. SUPP. LLC" vs "Apex Industrial Supply Inc", and put disagreeing rows side by side instead of silently overwriting them.
    link: /getting-started/sku-catalog-type-hierarchies
    linkText: SKUs, parts & category trees
  - title: Category Trees & Confidence Scores
    details: Map overlapping product and part rules automatically — so a lithium-battery drill inherits "No Air Freight" or a wine bundle inherits "Cold-Chain Required" even when a supplier spreadsheet left that column blank.
    link: /getting-started/sku-catalog-type-hierarchies
    linkText: How category rules work
  - title: Answers With Exact Row & Page Citations
    details: Every question returns SUPPORTED, REFUTED, or UNKNOWN with the exact spreadsheet tab, row number, or PDF page behind the answer — plus a clear list of any missing approvals or records.
    link: /getting-started/worked-examples
    linkText: Worked catalog & ops examples
  - title: Private & Local on Your Own Machine
    details: Keep sensitive pricing sheets, supplier contracts, and read-only ERP pulls on hardware you control, using your existing AI accounts or offline local models. Open source under Apache-2.0.
    link: https://getkompile.github.io/Krucible/
    linkText: Visit Krucible site ↗
---

<div class="vp-doc" style="max-width: 820px; margin: 24px auto 48px;">

<p style="text-align: center; font-size: 0.92rem; opacity: 0.85; margin: 0 0 36px;">
  <strong>Part of the Kompile Ecosystem</strong> (Kompile · Krucible · Kronicle · Elthoria) · <strong>Apache-2.0 Open Source</strong> · <strong>Dedicated Site:</strong> <a href="https://getkompile.github.io/Krucible/">getkompile.github.io/Krucible</a>
</p>

## Built for the messy data already sitting on your desk

If you manage a **large product catalog**, **thousands of parts or SKUs**, **bills of materials (BOMs)**, or **supplier spreadsheets and invoices**, you already know the real bottleneck isn't writing fancy queries — it's that the source files don't agree with each other:

- Supplier A calls it `M6-20 SS Bolt`, Supplier B calls it `Bolt M6x20 Stainless`, and your warehouse sheet lists `PART-88412`.
- Your storefront export still marks `SKU-4410` as standard shipping, while a supplier PDF from last month switched it to refrigerated cold-chain.
- A single product needs multiple rules at once (for example, a gift box that is simultaneously a *Bundle*, *Red Wine*, *Age-Restricted*, and *Cold-Chain Required*), so a single "Category" column in Excel constantly drops rules.
- Dropping those files into ordinary AI chat flattens tables, loses column headers, and guesses when two files contradict each other.

**Krucible** gives analysts and analyst-level developers a local workbench to pull those messy files together, clean up duplicates and conflicts transparently, and get answers you can trace straight back to the exact row or page.

---

## Key ideas in plain English (before you dive in)

Krucible uses a few specific concepts to keep large catalogs organized. Here is what each one means in everyday terms before you see them in the workspace:

- **Source Folder (called a *Fact Sheet*):** A project container where you group the files for one catalog, product line, or audit — Excel workbooks, CSV exports, supplier PDFs, emails, or read-only pulls from your ERP.
- **Name & Part Matching:** Instead of forcing you to write fragile `VLOOKUP` or regex scripts, Krucible proposes matches across inconsistent SKU codes, part descriptions, and supplier names so related rows link to one clean item.
- **Category Tree (called an *ontology* under the hood):** Think of this as a shared family tree of product types, part families, and shipping or compliance rules. For example, once the tree knows that `Red Wine` belongs under `Wine`, and `Wine` requires `Age-Restricted` delivery, every Cabernet or Merlot SKU inherits that rule automatically — even if the vendor CSV never filled in a compliance column. You **do not** have to write this tree by hand; Krucible drafts it from your files and lets you review or tweak it in plain tables.
- **Confidence Scores for Borderline Items (called *fuzzy types*):** Real catalogs have gray areas. When a supplier notice implies temperature sensitivity or air-freight risk without a formal flag, Krucible attaches a percentage score (such as `Cold-Chain Likely: 88%` or `Fulfillment Risk: 96%`) so borderline SKUs float to the top instead of getting buried in rigid yes/no columns.
- **Side-by-Side Conflicts:** When two files disagree on a price, shipping class, quantity, or spec, Krucible refuses to silently overwrite one with the other. It shows both rows side by side so you can pick the authoritative source and save a short note explaining why.
- **Three Clear Verdicts & Citation Trails:** When you ask a question across your catalog, Krucible answers **`SUPPORTED`**, **`REFUTED`**, or **`UNKNOWN`** and lists the exact workbook tab, row, or PDF page behind each step. If a required approval or document is missing, it says `UNKNOWN` and tells you what is missing instead of guessing.
- **Saved Catalog File (`.kgraph`):** All of your cleaned-up items, links, category rules, and source citations live inside one portable `.kgraph` file on your machine. You can version it, copy it to test "what-if" changes safely, or share it with teammates without migrating data into a cloud warehouse.

---

## How an investigation works in four steps

![Krucible Fact Sheets workspace for dropping in messy spreadsheets, PDFs, and ERP connectors](/images/sub-apps/ci-fact-sheets.png)

*Step 1 — Drop in spreadsheets, CSVs, PDFs, or read-only ERP pulls inside a **Fact Sheet** (`MCP Harness Ready`).*

![Krucible Category Tree and Merge/Deduplicate workspace](/images/sub-apps/ci-ontology.png)

*Step 2 — Auto-detect or review your category tree (`Type Builder`), run type checks, and merge duplicate SKU/supplier names (`5. Merge & Deduplicate`).*

![Krucible Ask & Logic QA workspace for citation-backed SUPPORTED/REFUTED/UNKNOWN answers](/images/sub-apps/ci-ask-qa.png)

*Step 3 — Ask natural-language or logical questions (`Hybrid Multi-hop PPR`, `Causal`, `Probabilistic`) to get citation-backed `SUPPORTED`, `REFUTED`, or `UNKNOWN` verdicts.*

```text
  1. Drop In Your Files         Excel workbooks · CSV/part catalogs · PDFs · Emails · ERP pulls
         │
         ▼
  2. Clean Up & Match           Flag mixed currencies & blank IDs · Group duplicate SKUs/vendors
         │                      Put conflicting rows side by side · Review category rules
         ▼
  3. Ask & Test "What-If"       Get SUPPORTED / REFUTED / UNKNOWN with exact cell & page citations
         │                      Test fixes (like moving stock or updating a supplier) safely
         ▼
  4. Export & Share             Download a cited Markdown brief, save to Obsidian, or share your .kgraph
```

---

## Real catalog & operations tasks Krucible handles

### 1. Organizing a Large Product Catalog or Parts List
Pull together thousands of SKUs, supplier price books, merchant feeds, and bills of materials. Group duplicate part numbers and vendor spellings, standardize overlapping categories (like *Perishable*, *Hazmat*, *Export-Controlled*, or *Single-Source*), and spot unclassified items instead of silently dropping them from counts. — **[Catalog Wrangling Guide →](/getting-started/data-wrangling-and-logistics)** · **[SKUs & Category Trees →](/getting-started/sku-catalog-type-hierarchies)**

### 2. Catching Shipping & Cold-Chain Compliance Conflicts
Cross-check a stale storefront CSV against a new supplier handling bulletin, warehouse inventory sheet, and port-delay email. Krucible flags the `StandardShip` vs `2-8C ColdChain` disagreement, proves why the holiday bundle is at risk across all four files, and lets you test moving stock to a cold-chain warehouse before issuing a transfer. — **[SKU Cold-Chain Walkthrough ↗](https://getkompile.github.io/Krucible/playbooks/sku-cold-chain)**

### 3. Reconciling Supplier Invoices Against POs & Receiving Reports
Match inconsistent supplier names (`APEX IND. SUPP. LLC` vs `Apex Industrial Supply Inc`), catch unit-price jumps and damaged-unit shortages between an invoice, purchase order, and receiving report, and generate a dispute summary citing the exact missing credit memo. — **[AP 3-Way Match Walkthrough ↗](https://getkompile.github.io/Krucible/playbooks/invoice-three-way-match)**

### 4. Holding Exceptions When Approvals Are Missing
When an account manager emails a provisional tariff discount that conflicts with your Master Supplier Agreement, Krucible refuses to rubber-stamp it — returning **`UNKNOWN`** and listing the exact missing VP sign-off needed before approval. — **[Tariff & Waiver Walkthrough ↗](https://getkompile.github.io/Krucible/playbooks/tariff-contract-audit)**

---

## Proven in head-to-head testing (118 live benchmarks across 11 domains)

Even top frontier AI models (**Claude Opus 5.5**, tested head-to-head on the exact same questions) drift when counting rows in tables, miss clues split across multiple files, or guess when required facts are missing. Across **118 live benchmarks** (**112** RAG, graph & tabular suites + **6** full-dataset memory suites, `3,946+` live evaluations, `0` errors) spanning finance, spreadsheets, contracts, deductive rules, multilingual catalogs, and multi-document investigations:

| Everyday challenge | Raw Claude Opus | Standard text search | With Krucible's structured catalog & verification |
|---|---|---|---|
| **Refusing to guess & resisting conflicting data** *(Multi-Domain Grounding & RGB Counterfactual)* | `10%` score *(guessed wrong on 10 of 12 missing-data traps)* | — | **`86.3%` score** · **`100%` honest abstention (12/12)** · **`0%` fabrication** · **`0/16` poisoned** on `RGB Counterfactual` (`94.2%`) |
| **Counting rows & financial rollups across tables** *(WikiTableQuestions, ChartQA, BizBench SEC-NUM, FinQA)* | `0%–16.7%` *(manual row counting & alignment drifted)* | `81.3%–93.8%` | **`100%`** (`WikiTableQuestions` & `FinQA`), **`93.8%`** (`BizBench SEC-NUM`, **`+18.8 pts` above full-filing oracle**), **`81.3%`** (`ChartQA`, **`+6.3 pts` above oracle**) |
| **Joining clues across 2–4 files & knowledge graphs** *(RoG-CWQ, RoG-WebQSP, MuSiQue)* | `0%` | `42.5%–67.5%` | **`73.8%` / `54.7%`** on Freebase KGQA (**`+17.0` / `+9.4 pts` above oracle**, `0` losses) · **`88.3%`** on `MuSiQue` (**`+45.8 pts` vs. text search**) |
| **Contracts, deductive rules & global catalogs** *(LegalBench, ProofWriter D5, FOLIO, LogiQA, 18-language QA)* | `0%–41.7%` | **`86.7%–100%`** | **`100%`** on `CUAD Audit/GovLaw`, `MAUD` (`+16.7 pts` vs. oracle), `ProofWriter D5`, and **`100%` Rank #1 retrieval** across 18 languages / 11 scripts |

Overall, Kompile & Krucible's table and `.kgraph` stack **consistently matches or beats pasting full ground-truth source documents straight into Claude Opus** across all 11 operational domains. — **[Full 118-Suite Per-Domain Report →](/concepts/graph-benchmarks)** · **[How Hybrid Reasoning Works →](/concepts/hybrid-reasoning)**

---

## Try Krucible today {#try-krucible}

Krucible is free, open source (Apache-2.0), and runs on your own machine.

### Option 1: Install Standalone Krucible *(Recommended for Analysts & Catalog Teams)*

Installs into its own private `~/.krucible` folder with ready-to-run sample playbooks, pre-configured Excel/PDF readers, and read-only ERP connectors:

```bash
# macOS & Linux
curl -fsSL https://raw.githubusercontent.com/GetKompile/Krucible/main/install.sh | bash

# Open the browser workbench and try a built-in SKU catalog case
krucible web --open-browser
```

*(On Windows PowerShell: `irm https://raw.githubusercontent.com/GetKompile/Krucible/main/install.ps1 | iex` — see the **[Full Krucible Quick Start ↗](https://getkompile.github.io/Krucible/getting-started/)**.)*

### Option 2: Open the Visual Workspace Inside an Existing Kompile Install

If you already use Kompile and want to open Krucible's visual catalog and graph explorer directly:

```bash
kompile install local-runtime
kompile install contextual-intelligence
kompile web --app contextual-intelligence
```

---

## Four focused tools on one shared open-source foundation

| Product | Built For | Where to Go |
|---|---|---|
| **[Kompile](/)** | **Software developers** running coding agents (Claude Code, Codex, OpenCode, and local models) across repositories and machines. | [Kompile Home](/) |
| **Krucible** *(this page)* | **Analysts & ops teams** organizing messy product catalogs, parts/SKUs, spreadsheets, PDFs, and ERP exports into cited decisions. | [Full Krucible Docs ↗](https://getkompile.github.io/Krucible/) |
| **[Kronicle](/kronicle/)** | **Individuals, writers & researchers** recording voice memos, notes, clippings, and synced vaults into a lighter personal brain. | [Kronicle Overview](/kronicle/) |
| **Elthoria** | **Interactive worlds and tabletop games** built on the same isolated local-first foundation. | [Elthoria Docs ↗](https://elthoria-ai.github.io/elthoria-harness/) |

---

## Common questions

**Do I need to design a database schema or write formal ontologies before importing my spreadsheets?**
No. Drop in your existing Excel workbooks, CSVs, PDFs, or read-only ERP exports as they are. Krucible checks file health, drafts initial categories and entity links from your data, and lets you inspect or refine rules in plain tables.

**How is this different from uploading spreadsheets to ChatGPT or Claude?**
Ordinary chat flattens multi-tab workbooks, loses track of column headers across large files, and guesses when two documents disagree. Krucible keeps every cell, formula, and PDF table intact, surfaces conflicts side by side for your sign-off, and refuses to guess when a required document is missing.

**Does my catalog or pricing data have to be uploaded to a cloud warehouse?**
No. Everything runs locally on your laptop, workstation, or private server and saves into portable `.kgraph` files. You can use your existing cloud AI subscriptions or switch to offline local models so sensitive pricing and supplier contracts never leave your machine.

**Can I connect my ERP without letting an AI change anything in production?**
Yes. Krucible's 11 built-in ERP connectors (SAP, NetSuite, Dynamics 365, Oracle, Odoo, Salesforce, and more) are strictly read-only, and your logins stay encrypted on your own computer.

---

## Explore More

- **[Hybrid Reasoning →](/concepts/hybrid-reasoning)** — how symbolic logic, ontologies, fuzzy types, and probabilistic models work together
- **[Reasoning Traces & Explainability →](/concepts/reasoning-traces)** — inspectable proof trees, citations, and missing-evidence gap checks
- **[Worked Catalog & Ops Examples →](/getting-started/worked-examples)**
- **[Browse Releases on GitHub ↗](https://github.com/GetKompile/Krucible/releases)**

</div>

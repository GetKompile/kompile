# Using Contextual Intelligence (`:8083`): A Real-World Walkthrough

If you have never built a knowledge graph before, it is easy to wonder: *when do I actually need one, how does a graph get created from messy files, and what changes for my AI agent once it exists?*

This guide walks through **Contextual Intelligence (`:8083`)** from a real user's perspective — starting from a messy real-world problem where normal chat breaks down, building a graph in a few minutes, inspecting and editing its facts and rules in the browser, and watching a **smaller, fast model** in the Kompile harness answer a multi-hop question with exact references.

---

## 1. First: when should you create a graph (and when shouldn't you)?

You do **not** need a knowledge graph for every task.

- **Skip the graph** when a single document holds the answer (*"Summarize our refund policy"* or *"Find the error handling function in `auth.ts`"*). Plain search and normal chat are faster and simpler.
- **Create a graph** when any of these are true:
  1. **The answer isn't written in any single file.** You have to connect facts across 3+ messy sources — a product catalog CSV, a supplier PDF, a warehouse spec sheet, and an email update.
  2. **Your data has messy names, overlapping types, or contradictions.** The same item is called `"Cab Sauv 750ml"` in one spreadsheet and `"SKU-4410"` in another; an old storefront feed still says `StandardShip` while a newer supplier PDF says `2–8 °C cold chain`.
  3. **You want a smaller, cheaper, or local model to answer reliably — and show its references.** Instead of cramming thousands of raw rows into a small model's prompt and hoping it doesn't hallucinate, the graph engine does the multi-hop join deterministically and hands the model a proof trace citing exact files and rows.

### What actually happens when you create a graph?

You **do not** draw nodes and arrows by hand. You hand Kompile your messy files (CSVs, spreadsheets, PDFs, notes, URLs, or live connectors like Slack/Drive/Jira/ERP). Kompile reads them and builds a portable **`.kgraph` file** containing four things:

1. **Entities & relationships** — the real things in your files (`HolidayBox-12`, `SKU-4410`, `WH-NE-02`, `AlpineFoods`) and how they connect (`CONTAINS_SKU`, `STORED_AT`, `SUPPLIED_BY`).
2. **Types (both clear and uncertain)** — crisp categories (`SKU`, `Warehouse`) plus graded **fuzzy types** (`ColdChainEligible: 0.88`) when a record is ambiguous or belongs to multiple categories.
3. **Facts & source pointers** — every extracted fact remembers the exact file, row, or PDF page it came from, including when two files disagree.
4. **Rules & reasoning traces** — logical rules (such as *"if any SKU in a bundle needs cold chain, the bundle needs special handling"*) so every multi-hop conclusion leaves a step-by-step trail you and your agents can inspect.

---

## 2. The scenario: why plain chat fails without a graph

Imagine you run operations for an online retailer. Across your desk are three messy pieces of information from different teams:

1. **Storefront & supplier notes:** `HolidayBox-12` is a promotional bundle containing `SKU-4410` (`Cab Sauv 750ml`) and `SKU-8821`. The supplier handling sheet says `SKU-4410` requires 2–8 °C cold-chain storage and comes from `AlpineFoods`. An older 2024 storefront feed still tags `SKU-4410` as `StandardShip`.
2. **Warehouse capabilities:** Fulfillment center `WH-NE-02` is `AmbientOnly` (no cold storage), and `SKU-4410` is currently stored at `WH-NE-02`.
3. **Today's operations email:** `AlpineFoods` just hit a Q4 port delay.

Now suppose you ask a **small, fast model** (a local open-weight model or an economical worker model) in plain chat:

> *"Which promotional bundles on our storefront have a shipping or fulfillment problem right now, and which files prove it?"*

**What usually goes wrong without a graph:**
- If you rely on vector search, it grabs whichever paragraph mentions `"promotional bundle"` or `"StandardShip"` — often missing `WH-NE-02` in the warehouse PDF completely.
- If you paste everything into a small model's context, it frequently gets fooled by the stale `StandardShip` tag, misses the 3-hop chain (`HolidayBox-12 → SKU-4410 → WH-NE-02 AmbientOnly`), or invents a plausible-sounding explanation without pointing to the conflict.

Let's solve this properly with **Contextual Intelligence (`:8083`)** and the **Kompile harness (`:8081`)**.

---

## 3. Step-by-step walkthrough

### Step 1: Install and open Contextual Intelligence (`:8083`)

If you already have Kompile installed (`install.sh` / `install.ps1`), add local graph compute (`local-runtime`) and the Contextual Intelligence app, then launch it:

```bash
kompile install local-runtime
kompile install contextual-intelligence
kompile web --app ci
```

Your browser opens to `http://localhost:8083`.

> [!TIP]
> **Two ways graphs enter Contextual Intelligence:**
> - **Build one right inside the app** using **Fact Sheets** (`/#/fact-sheets`) — best when you are starting from raw files, notes, URLs, or connectors (Steps 2–4 below).
> - **Open an existing `.kgraph` built by an agent or CLI** (`kompile crawl` or `crawl_documents` in chat) — go straight to **`/#/kgraph`**, pick `<project>/.kompile/graph.kgraph` from the left sidebar, and click **Use Across All Pages**.

---

### Step 2: Create your first graph from messy sources (`/#/fact-sheets`)

In Contextual Intelligence, a **Fact Sheet** is a named workspace for one domain or project (e.g., `Q4 Fulfillment`, `Vendor Invoices`, `Customer Contracts`). Creating a graph starts by creating a Fact Sheet and giving it sources:

1. Click **Fact Sheets** in the top navigation (`http://localhost:8083/#/fact-sheets`) and click **New**.
2. Name it **`Q4 Fulfillment Demo`**, click **Create**, and click **Set Active**.
   - Look at the badge under the title: **`MCP Harness Ready`** confirms `:8083` is connected to your local `kompile` CLI harness (no separate Crawl Manager server needed).
3. On the **Sources** tab, add your messy inputs (in real projects you can **Upload** PDFs/CSVs/spreadsheets, point at a local **Path**, add a **URL**, or connect & **Test** Slack/Drive/Jira/Confluence/Email/ERP — for this quick run, click **Text** twice and paste these two snippets):
   - **Title:** `Supplier & Bundle Notes`
     ```text
     HolidayBox-12 is a promotional storefront bundle containing SKU-4410 (Cab Sauv 750ml) and SKU-8821.
     Vendor handling sheet states SKU-4410 requires 2-8C cold-chain storage (ColdChainEligible) and is supplied by AlpineFoods.
     Legacy 2024 storefront feed still tags SKU-4410 as StandardShip.
     ```
   - **Title:** `Warehouse Capabilities`
     ```text
     Fulfillment center WH-NE-02 is AmbientOnly and has no cold-chain storage.
     SKU-4410 is currently stored at WH-NE-02.
     ```
4. Click the **Crawl** tab:
   - Run a **dry-run preview** first if you want to verify how PDFs vs. tables will be parsed, then click **Start Crawl**.
   - As the job runs, you will see the **Live Refresh Dock** in the bottom-right corner flash and update its counts (`1 sheets · 1 .kgraph`).
   - Once finished, the **Linked `.kgraph` Artifact Bar** turns active — your messy text is now a queryable, portable graph on disk.

![Kompile Contextual Intelligence Fact Sheets workspace](/images/sub-apps/ci-fact-sheets.png)

*Fact Sheets (`/#/fact-sheets`): add sources via Upload Files, Plain Text / Markdown, Local Path, Web URL, or live Connectors (`MCP Harness Ready`), then crawl directly into a portable `.kgraph`.*

---

### Step 3: Look at what Kompile built — and clean up messy types (`/#/explore`, `/#/kgraph`, `/#/ontology`)

Before letting an agent query the graph, spend 60 seconds inspecting what was extracted. This is where a human adds judgment that raw prompts cannot replace:

1. **See the graph visually (`/#/explore`):**
   - Click **Explore Graph**. You can click `HolidayBox-12` and visually trace the hops out to `SKU-4410`, `AlpineFoods`, and `WH-NE-02`, and click any edge to see the exact excerpt it came from.

![Kompile Contextual Intelligence Graph Explorer](/images/sub-apps/ci-explore.png)

*Graph Explorer (`/#/explore`): switch between Visualizer, Hierarchy, Overview, and Communities views with node-type filtering and the KB Context / Details / Relations / Reasoning inspector.*

2. **Spot ambiguous and conflicting records (`/#/kgraph`):**
   - Click **`.kgraph`** in the top bar and select your active archive (if you ever switch to another `.kgraph`, click **Use Across All Pages** — or switch anytime using the **Active Graph** dropdown at the top).
   - Toggle **`Fuzzy / Multi-Type`**: you immediately see `SKU-4410` carrying a crisp `SKU` type alongside a soft/fuzzy `ColdChainEligible` score (e.g., `0.88`) instead of being forced into one rigid bucket.
   - Toggle **`Conflicted`**: Kompile highlights where your sources disagree (`StandardShip` from the legacy feed vs. cold-chain from the supplier sheet).

![Kompile Contextual Intelligence Portable Knowledge Graphs (.kgraph)](/images/sub-apps/ci-kgraph.png)

*Portable Knowledge Graphs (`/#/kgraph`): discover or open any `.kgraph` archive directly to inspect topology, fuzzy type memberships, Subjective Logic opinions, and reasoning artifacts.*

3. **Merge duplicate names & tighten rules (`/#/ontology`):**
   - If `"Cab Sauv 750ml"` and `"SKU-4410"` were extracted as two separate items across different sheets, open **`/#/ontology`** → tab **`5. Merge & Deduplicate`** to unify them into one canonical entity while keeping both source references.
   - Use **`2. Type Builder`** if you want to explicitly declare class rules (for example, `SKU` and `Bundle` inherit from `Product`, and `ColdChainEligible` is disjoint from `AmbientOnly`) and **`1. Setup & Verify`** to check conformance.

![Kompile Contextual Intelligence Ontology and Type Schema Builder](/images/sub-apps/ci-ontology.png)

*Ontology & Type Schemas (`/#/ontology`): auto-detect or build a type schema (`1. Setup & Verify` → `2. Type Builder` → `3. Type Explorer` → `4. Categories` → `5. Merge & Deduplicate`) and run Type Check & Auto-Classify.*

*(Need to fix a single wrong node or edge manually? Open **`/#/build`** → **Data Patch** to edit it directly without re-crawling.)*

---

### Step 4: Inspect and set logic & facts directly in the app (`/#/reasoning` & `/#/ask`)

This is what separates a knowledge graph from a black-box vector database: you can **see the exact facts and logical rules**, and **assert new operational facts yourself** in seconds.

Open **`http://localhost:8083/#/reasoning`**:

![Kompile Contextual Intelligence Grounding Console and Hybrid Reasoning](/images/sub-apps/ci-reasoning.png)

*Reasoning & Grounding Console (`/#/reasoning`): explore Grounding, Live Reasoning, Causal & Fuzzy Logic, Simulator, Rules, FOL Rules, Rule & Link Weights, Belief & Uncertainty, Confidence Tiers, Causal Analysis, and Event Observation.*

1. **See what came from files vs. what was inferred (`Facts by Tier`):**
   - **Tier 0** lists base facts observed directly from your sources or manually asserted by you.
   - **Higher tiers** list facts Kompile derived via rules, along with their confidence scores.
2. **See the rules and weights (`Rules`, `FOL Rules`, `KB Weights`, `Opinions`):**
   - Click **Rules** / **FOL Rules** to read the active Datalog and first-order rules (for example, how a bundle inherits handling constraints from its component SKUs).
   - Click **Opinions** to inspect support vs. counter-evidence (`belief`, `disbelief`, `uncertainty`) rather than a single opaque score, and **KB Weights** if you want to adjust how strongly a rule weighs.
3. **Add today's email update as a live fact (`Grounding Console` → `Assert`):**
   - Remember that port delay email about `AlpineFoods`? You don't have to re-crawl everything to add a known operational fact.
   - In the **Grounding Console**, open the **`Assert`** tab (the guided composer autocompletes existing predicates and entities) and assert:
     ```text
     portDelayAffected(AlpineFoods, Q4-2026)
     ```
   - It immediately enters **Tier 0** with your assertion as provenance.
4. **Test a multi-hop question yourself (`Grounding Console` → `Query` & `Explain`, or `/#/ask`):**
   - Switch to **`Query`**, enter conjunct rows connecting `containsSku(?bundle, ?sku)`, `storedAt(?sku, ?wh)`, and `AmbientOnly(?wh)`, and run it — Kompile immediately binds `?bundle = HolidayBox-12`, `?sku = SKU-4410`, `?wh = WH-NE-02`.
   - Switch to **`Explain`** on the derived claim to inspect the interactive proof tree right in the browser, or open **`/#/ask`** (**Ask & Logic QA**) for natural-language Hybrid Multi-hop PPR, Causal, and Probabilistic / PSL queries.

![Kompile Contextual Intelligence Ask & Logic QA](/images/sub-apps/ci-ask-qa.png)

*Ask & Logic QA (`/#/ask`): ask natural-language questions over MCP-built graphs with selectable strategies (`Hybrid (Multi-hop PPR)`, `Local`, `Causal`, `Probabilistic`), verify logical claims, or open a one-off Harness Chat.*

---

### Step 5: Now ask a smaller model in the harness — and watch the reasoning trace

Now let's go back to the **smaller, fast model** that struggled in Section 2 — this time with Contextual Intelligence (`:8083`) running alongside the Kompile harness.

1. **Launch Web Chat (`:8081`) with a small/fast model:**
   - Either click **Start Chat** right in Contextual Intelligence's top header bar (one-click launch via `/api/interop`), or launch from your terminal:
     ```bash
     # Local small model via local-runtime:
     kompile chat --web --provider kompile-local

     # Or a fast economical worker model (e.g., Fireworks, Together, OpenRouter, Luna, Hydrogen, Haiku):
     kompile chat --web --provider fireworks --model <fast-open-weight-model>
     ```
   - Web Chat (`:8081`) automatically discovers `:8083` — no URLs or config files to edit.

2. **Ask the exact same question:**
   > *"Which promotional bundles on our storefront have a shipping or fulfillment problem right now? Check our active knowledge graph, show any conflicting tags, and cite the exact source for every claim."*

3. **What happens behind the scenes (why the smaller model nails it):**
   Instead of reading raw documents and guessing, the small model executes three compact, bounded MCP calls against `:8083`:
   - `knowledge_graph(action="list_predicates")` → learns the exact relations in your active graph (no guessing).
   - `ask_graph_query(...)` → asks the graph engine to do the 3-hop join (`Bundle → SKU → Warehouse` + `Supplier → PortDelay`).
   - `ask_graph_explain(...)` → pulls the deterministic **[Reasoning Trace](../concepts/reasoning-traces.md)**:

   ```text
   INFERENCE  "requiresSpecialHandling(HolidayBox-12)"     [confidence=0.88]
   ├── RULE   "bundle_inherits_component_handling"         [w=2.0, dir=up]
   │   ├── FACT  "containsSku(HolidayBox-12, SKU-4410)"    [source="Supplier & Bundle Notes"]
   │   └── FACT  "fuzzyType(SKU-4410, ColdChainEligible)"  [degree=0.88, source="Supplier & Bundle Notes"]
   ├── FACT   "storedAt(SKU-4410, WH-NE-02)"               [source="Warehouse Capabilities"]
   ├── FACT   "AmbientOnly(WH-NE-02)"                      [source="Warehouse Capabilities"]
   ├── FACT   "portDelayAffected(AlpineFoods, Q4-2026)"    [source="UI Tier-0 Assertion"]
   └── REBUTTAL "legacyCatalogTag(SKU-4410, StandardShip)" [source="Supplier & Bundle Notes"]
       └── GAP  CONTESTED_EVIDENCE: StandardShip tag conflicts with 2-8C cold-chain spec
   ```

4. **What you see as the user:**
   - **In Web Chat (`:8081`):** The small model writes a clear, accurate answer flagging `HolidayBox-12` for **three concrete reasons** (ambient-only warehouse `WH-NE-02`, supplier `AlpineFoods` port delay, and stale `StandardShip` tag) — and right underneath its message, you can expand the **live MCP reasoning trace** to verify every hop, rule, conflict, and source citation yourself.
   - **In Contextual Intelligence (`:8083`):** Open **`/#/reasoning` → `Live Reasoning`** to watch the harness's grounding queries execute in real time against your graph.

---

### Step 6: Update a fact in the app and watch the agent adapt immediately

Suppose your warehouse team moves `SKU-4410` from ambient warehouse `WH-NE-02` to cold-chain warehouse `WH-MW-01`:

1. In Contextual Intelligence (`:8083`), open **`/#/reasoning` → `Grounding Console` → `Assert`** (or **`/#/build` → `Data Patch`**) and update `storedAt(SKU-4410, WH-MW-01)` alongside `ColdChainCertified(WH-MW-01)`.
2. Re-ask the exact same question in Web Chat (`:8081`).
3. Without re-prompting, fine-tuning, or re-ingesting files, the smaller model's next reasoning trace **immediately drops the ambient-warehouse violation** while continuing to flag the stale `StandardShip` tag and `AlpineFoods` port delay until those are resolved too.
4. When your graph is in a clean state you want to share with teammates or load offline on another machine, go back to **`/#/fact-sheets`** and click **Export `.kgraph`** (or **Fork** to run what-if experiments without touching the main Fact Sheet).

---

## 4. Quick Reference: Where everything lives in `:8083`

| Need | Where to click in Contextual Intelligence (`:8083`) |
|---|---|
| **Create a graph from files, URLs, or connectors** | **`/#/fact-sheets`** → **New** → **Sources** (`Upload` / `Text` / `Path` / `URL` / `Connector`) → **Crawl** |
| **Load, switch, fork, or export a `.kgraph`** | Top **Active Graph** dropdown, **`/#/kgraph`** → **Use Across All Pages**, or **`/#/fact-sheets`** → **Attach / Fork / Export** |
| **Inspect entities, fuzzy types & conflicts** | **`/#/explore`** (visual topology) and **`/#/kgraph`** (**`Fuzzy / Multi-Type`** & **`Conflicted`** toggles) |
| **Edit types, hierarchies & merge aliases** | **`/#/ontology`** (5-step tabs: **Setup & Verify** → **Type Builder** → **Type Explorer** → **Categories** → **Merge & Deduplicate**) |
| **View/edit rules, weights, opinions & assert facts** | **`/#/reasoning`** (**Grounding Console**, **Facts by Tier**, **Rules**, **FOL Rules**, **KB Weights**, **Opinions**, **Live Reasoning**) |
| **Ask questions directly in `:8083` or run what-ifs** | **`/#/ask`** (GraphRAG QA with citations) and **`/#/audit`** / **`/#/graph-simulator`** |
| **Jump to Web Chat, Coding Tools, Crawl, or Models** | Top-right **`/api/interop`** header bar (**Harness**, **Start Chat**, **Start Code**, **Start Crawl**, **Start Models**) |

### Connecting to a remote host or Crawl Manager (`:8082`)

- **Shared workstation:** If `:8083` runs on another machine, laptops only need `export KOMPILE_CONTEXTUAL_INTELLIGENCE_URL=http://workstation.local:8083` before running `kompile chat --web`.
- **Scheduled large-scale crawls:** Pair with **[Crawl Manager (`:8082`)](./crawl-manager-walkthrough.md)** pointing at the same `dataDir` and `indexPath`; `:8083` automatically attaches to Crawl Manager's shared `:8096` graph-matrix authority.

### Troubleshooting

- **Missing local compute:** Run `kompile install local-runtime` and restart `kompile web --app ci`.
- **Fact Sheet shows Built-in Catalog instead of `MCP Harness Ready`:** Make sure `kompile` is on your `PATH` (or in `~/.kompile/bin/kompile`) and run `kompile explain` to verify the harness is reachable.
- **Starting with an empty graph:** Use the banner's **Load `<archive>.kgraph`** or **Launch Graph Simulator (Demo)** button, or pick an archive in the top **Active Graph** dropdown.
- **Port `8083` in use:** Start on another port (`kompile web --app ci --port 8085`) and export `KOMPILE_CONTEXTUAL_INTELLIGENCE_URL=http://localhost:8085`.

---

## Next steps

- **[Vertical Guide: SKUs, Logistics, E-Commerce & Type Hierarchies](./sku-catalog-type-hierarchies.md)** — deep dive into how item category taxonomies, subclass inheritance, and fuzzy memberships help agents understand what type an item is
- **[Worked Examples & Test Cases (Large SKUs & Invoices)](./worked-examples.md)** — scale this exact pattern to 1,870-SKU catalogs and 2,400-row invoice/transaction ledgers with pass/fail acceptance checklists
- **[Ontologies, Type Schemas & Fuzzy Types](../concepts/ontologies-and-type-schemas.md)** & **[Reasoning Traces & Explainability](../concepts/reasoning-traces.md)** — deeper reference on the typing and trace contracts
- **[Hybrid Reasoning](../concepts/hybrid-reasoning.md)** & **[Reasoning Traces](../concepts/reasoning-traces.md)** — how verification verdicts, opinions, and proof trees work in Contextual Intelligence

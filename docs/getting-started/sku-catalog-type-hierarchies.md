# Vertical Guide: SKUs, Logistics, E-Commerce & Type Hierarchies

Across **e-commerce storefronts, multi-seller marketplaces, logistics & cold-chain fulfillment, retail merchandising, and industrial parts catalogs**, one pattern drives almost every hard question: **items belong to type hierarchies — and the raw data almost never labels every level of the hierarchy.**

A supplier spreadsheet says `"Cab Sauv 750ml"`. A merchant feed says `"24V Li-Ion Impact Driver Kit"`. A warehouse manifest says `"SKU-4410"`. None of those rows explicitly write `"AgeRestricted"`, `"AirShipProhibited"`, or `"ColdChainRequired"` — yet shipping rules, fulfillment routing, compliance checks, promo eligibility, and assortment counts all depend on **knowing what type something is (and every parent type it inherits)**.

This guide explains how Kompile uses **knowledge graphs and type hierarchies** to classify messy items, reconcile conflicting feeds, and help agents answer complex catalog and logistics questions with exact reasoning traces.

---

## 1. Why item categories need a graph, not flat tags

In high-volume catalogs, categories are **hierarchical** and **overlapping** — one SKU often inherits rules from multiple branches at once:

```mermaid
flowchart TD
    P["Product"] --> BEV["Beverage"]
    P --> PER["PerishableGoods"]
    P --> REG["RegulatedGoods"]
    P --> ELEC["Electronics"]

    BEV --> WINE["Wine"]
    WINE --> RED["RedWine\n(Cabernet Sauvignon, Merlot)"]
    WINE --> WHT["WhiteWine\n(Chardonnay, Sauvignon Blanc)"]

    PER --> COLD["ColdChainRequired (2–8 °C)"]
    PER --> FRZ["FrozenGoods (-18 °C)"]

    REG --> AGE["AgeRestricted\n(21+ Adult Signature)"]
    REG --> HAZ["Hazmat / LithiumBattery\n(No Air Freight)"]
    REG --> IMP["RegionalImportRestricted"]

    WINE -.->|"inherits rule"| AGE
    ELEC --> BATT["BatteryPoweredTool"]
    BATT -.->|"inherits rule"| HAZ
    RED --> SKU1["SKU-4410 ('Cab Sauv 750ml')\nCrisp: RedWine, SKU\nFuzzy: ColdChainRequired (0.88)"]
    BATT --> SKU2["SKU-9022 ('24V Li-Ion Drill Kit')\nCrisp: BatteryPoweredTool, SKU\nFuzzy: AirShipProhibited (0.94)"]
```

Without a graph-backed type hierarchy:
- **Flat keyword search misses inherited types.** Searching for `"AgeRestricted"` or `"RegulatedGoods"` misses `SKU-4410` because the spreadsheet only says `"Cab Sauv 750ml"`.
- **Flat category columns break on multi-category items.** A chilled sparkling wine gift box is simultaneously a `Bundle`, a `Wine` (`AgeRestricted`), and `ColdChainRequired` — forcing one single category column drops at least two operational rules.
- **Messy vendor names fracture counts.** `"Cab Sauv"`, `"Cabernet"`, and `"Cabernet Sauvignon"` get counted as three separate categories, while rows with blank category columns silently disappear from totals.

With a Kompile `.kgraph` and **[Ontologies, Type Schemas & Fuzzy Types](../concepts/ontologies-and-type-schemas.md)**:
1. **Upward inheritance works automatically.** Asking for `Wine`, `Beverage`, or `AgeRestricted` automatically finds every `RedWine` and `WhiteWine` SKU underneath it — even when the source row only named the leaf varietal.
2. **Fuzzy memberships keep uncertain items visible.** When a supplier PDF implies temperature sensitivity without an explicit code, Kompile stores a graded **fuzzy type** (`ColdChainRequired: 0.88`) alongside crisp types and propagates that degree upward through parent classes.
3. **Disjoint constraints catch real-world violations.** Declaring `ColdChainRequired` disjoint from `AmbientOnly` (or `AirShipProhibited` disjoint from `ExpressAirEligible`) lets the graph flag impossible fulfillment or storefront tags mechanically.
4. **Coverage stays honest.** Enumeration and roll-ups count canonicalized subtypes, exclude discontinued SKUs, and explicitly list unclassified rows so nothing is silently dropped.

---

## 2. Real vertical questions type hierarchies unlock

| Vertical | Question an agent needs to answer | How the type hierarchy resolves it |
|---|---|---|
| **E-Commerce & Marketplaces** | *"Which active storefront bundles advertise 2-day air shipping even though a component SKU is restricted?"* | Walks `Bundle → containsSku → SKU → BatteryPoweredTool ⊆ LithiumBattery ⊆ AirShipProhibited`, catching restrictions never written on the bundle listing. |
| **Logistics & Cold-Chain** | *"Which open orders routed to ambient warehouse `WH-NE-02` contain any perishable or chilled item?"* | Queries parent type `PerishableGoods` (with fuzzy types enabled) so `ColdChainRequired` and `FrozenGoods` SKUs surface even when labeled only by product name. |
| **Assortment & Merchandising** | *"How many distinct wine types do we actively carry across 1,847 SKUs?"* | Folds supplier aliases (`"Cab Sauv"`, `"Cabernet"`) into subtypes under `Wine`, excludes discontinued rows, and reports exact coverage plus the unclassified SKUs. |
| **Industrial Parts & BOMs** | *"Which finished assemblies depend on any single-source or export-controlled electronic component?"* | Walks `Assembly → requiresPart → Component → HighLeadTimeComponent / ExportControlled` across nested bills of materials. |
| **Invoices & Spend Operations** | *"Roll up Q3 spend by parent category (`CloudInfrastructure → Compute / Storage / GPU`) and flag ambiguous `CapEx` vs. `OpEx` items."* | Aggregates child spend categories upward while isolating fuzzy `CapExCandidate` / `OpExCandidate` transactions for finance review. |

---

## 3. How to build and use a SKU type hierarchy in Kompile

### Option A — Visually in Contextual Intelligence (`:8083`)

If you prefer a browser workspace (see **[Using Contextual Intelligence (`:8083`)](./contextual-intelligence-walkthrough.md)**):

1. **Build the graph** in **`/#/fact-sheets`** by uploading your catalog CSVs, supplier spreadsheets, storefront feeds, and warehouse PDFs, then clicking **Crawl**.
2. **Shape your category hierarchy** in **`/#/ontology`** using the 5-step workflow:
   - **1. Setup & Verify** — inspect the inferred schema and check for undeclared types or rule conflicts.
   - **2. Type Builder** — define parent-child hierarchies (`RedWine → Wine → Beverage`, `Wine → AgeRestricted`, `Bundle → Product`) and disjoint rules (`ColdChainRequired` disjoint from `AmbientOnly`).
   - **3. Type Explorer** & **4. Categories** — browse the induced taxonomy tree and verify which SKUs roll up under each parent type.
   - **5. Merge & Deduplicate** — fold duplicate vendor labels (`"Cab Sauv 750ml"`, `"Cabernet Sauvignon 750"`, `"SKU-4410-CS"`) into canonical entities and types.
3. **Spot ambiguous & conflicted SKUs** in **`/#/kgraph`** using the **`Fuzzy / Multi-Type`** and **`Conflicted`** filter toggles, then click **Use Across All Pages**.

### Option B — Directly via MCP tools (from any agent in the harness)

An agent can declare or bind your catalog hierarchy directly onto a project's `.kgraph` with `knowledge_graph`:

```json
{
  "tool": "knowledge_graph",
  "arguments": {
    "action": "bind_ontology",
    "ontology_schema_json": "{\"nodeTypes\":[{\"label\":\"Product\"},{\"label\":\"SKU\",\"parentType\":\"Product\"},{\"label\":\"Bundle\",\"parentType\":\"Product\"},{\"label\":\"Beverage\",\"parentType\":\"Product\"},{\"label\":\"Wine\",\"parentType\":\"Beverage\"},{\"label\":\"RedWine\",\"parentType\":\"Wine\"},{\"label\":\"RegulatedGoods\",\"parentType\":\"Product\"},{\"label\":\"AgeRestricted\",\"parentType\":\"RegulatedGoods\"},{\"label\":\"ColdChainRequired\",\"parentType\":\"Product\"},{\"label\":\"Warehouse\"}],\"patterns\":[\"(Bundle)-[:CONTAINS_SKU]->(SKU)\",\"(SKU)-[:STORED_AT]->(Warehouse)\"]}"
  }
}
```

Once bound, Kompile materializes inferred parent types and fuzzy memberships automatically. Any agent — including a small local or fast economical model — can query at **any level of the hierarchy**:

```json
{
  "tool": "knowledge_graph",
  "arguments": {
    "action": "list_nodes",
    "node_type": "RegulatedGoods",
    "include_fuzzy_types": true,
    "min_type_confidence": 0.6
  }
}
```

And when the agent verifies a multi-hop shipping or fulfillment question (`ask_graph_query` + `ask_graph_explain`), the returned **[Reasoning Trace](../concepts/reasoning-traces.md)** explicitly shows **how the type hierarchy drove the conclusion** alongside every source file and row:

```text
INFERENCE  "requiresComplianceCheck(HolidayBox-12)"     [confidence=0.88]
├── RULE   "bundle_inherits_component_type_rules"       [w=2.0, dir=up]
│   ├── FACT  "containsSku(HolidayBox-12, SKU-4410)"    [source="storefront-listings-q4.csv#row-4410"]
│   ├── RULE  "subclass_entailment(RedWine -> Wine -> AgeRestricted)"
│   │   └── FACT "type(SKU-4410, RedWine)"              [source="erp-sku-master-2026.csv#row-142"]
│   └── FACT  "fuzzyType(SKU-4410, ColdChainRequired)"  [degree=0.88, source="vendor-handling-sheets.xlsx#row-142"]
├── FACT   "warehouseZone(WH-NE-02, AmbientOnly)"       [source="warehouse-capabilities.pdf#p4"]
└── REBUTTAL "legacyCatalogTag(SKU-4410, StandardShip)" [source="storefront-listings-q4.csv#row-88"]
    └── GAP  CONTESTED_EVIDENCE: StandardShip conflicts with AgeRestricted + ColdChainRequired
```

---

## 4. How type hierarchies help agents reason faster and cheaper

- **No prompt bloat:** Instead of stuffing a 50-page category handbook or thousands of catalog rows into every prompt, the taxonomy lives in the `.kgraph` and is queried on demand.
- **Small models stop guessing:** A fast local or economical worker model doesn't need to know from pretraining whether `"SKU-4410"` is age-restricted or cold-chain — it asks the graph what types and parent rules apply and reads the deterministic reasoning trace.
- **One fix helps every agent:** When an operations lead merges a vendor alias or adds a new subtype rule in Contextual Intelligence (`/#/ontology`), every federated agent across CLI chat, Web Chat, and external MCP clients immediately inherits that taxonomy on its very next turn.

---

## Next steps

- **[Large-Scale Data Wrangling & High-Volume Catalogs](./data-wrangling-and-logistics.md)** — full multi-system ingestion, reasoning, and trace overview across e-commerce, logistics, procurement, and invoices
- **[Worked Examples & Test Cases (1,870 SKUs & 2,400 Invoices)](./worked-examples.md)** — complete test fixtures, exact MCP calls, and pass/fail verification checklists
- **[Using Contextual Intelligence (`:8083`)](./contextual-intelligence-walkthrough.md)** — step-by-step browser walkthrough for building a graph, editing types/logic/facts, and watching a smaller model reason over it
- **[Ontologies, Type Schemas & Fuzzy Types](../concepts/ontologies-and-type-schemas.md)** — technical reference on `GraphSchema`, OWL-RL (`ontology.ttl`), Gödel upward propagation, and fuzzy queries

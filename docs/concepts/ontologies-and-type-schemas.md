# Ontologies, Type Schemas & Fuzzy Types

When agents wrangle **tons of messy operational data** — across **e-commerce catalogs, marketplaces, logistics, procurement, invoices & payment transaction ledgers, or any system with thousands of items and records** spread across merchant feeds, vendor spreadsheets, PIM/ERP exports, bank feeds, PDF invoices, and compliance docs — the hardest obstacle to answering complex questions is **ambiguous, overlapping, or inconsistent typing**. A single product, SKU, or transaction may show up under three vendor aliases, fit multiple overlapping categories (giftable bundle, cold-chain, hazmat-candidate, `CapEx` vs. `OpEx`, duplicate-invoice risk), or carry missing attributes in half the source files.

Kompile treats typing as a **first-class, portable layer** inside every `.kgraph` knowledge graph — connecting extraction type schemas, OWL-RL ontologies, multi-type hierarchies, entity deduplication, and graded (**fuzzy**) memberships across search, verification, deductive logic, PSL, and MEBN so agents can sort through messy types before running multi-hop **[Hybrid Reasoning](./hybrid-reasoning.md)**. *(See **[Data Wrangling & Messy Catalogs](../getting-started/data-wrangling-and-logistics.md)** for the end-to-end operational workflow.)*

---

## 1. The three typing layers

Kompile separates typing into three composable layers so extraction stays flexible while formal reasoning stays rigorous:

| Layer | Representation | Role |
|---|---|---|
| **1. Type Schema** | Structured JSON (`nodeTypes`, `relationshipTypes`, `patterns`) | Guides extraction (`NONE` / `LENIENT` / `STRICT`), defines parent-subtype inheritance and typed attributes, and supplies valid relationship endpoint patterns. |
| **2. OWL-RL Ontology** | Standard OWL / Turtle (`.ttl`) | Declares formal axioms — subclass (`rdfs:subClassOf`), class equivalence (`owl:equivalentClass`), disjointness (`owl:disjointWith`), and object/data property constraints (`domain`, `range`, `transitive`, `functional`) — for entailment and conformance checking. |
| **3. Entity Memberships (Crisp & Fuzzy)** | Per-entity primary type, additional crisp types, and graded fuzzy memberships | Separates **crisp assertions** ($\mu = 1.0$) from **soft/probabilistic candidates** ($\mu \in (0, 1]$) while preserving provenance for every label. |

### Effective ontology precedence

Whenever a `.kgraph` is queried, verified, or checked for conformance, the active ontology resolves in strict precedence order:

```text
1. Explicitly declared OWL/Turtle ontology   (bound via knowledge_graph bind_ontology)
        │  (if absent)
        ▼
2. Canonical type schema                     (derived during crawl and compiled to OWL axioms)
        │  (if absent)
        ▼
3. Graph-derived taxonomy                    (inferred directly from observed entity & edge types)
```

Calling `knowledge_graph` with `action="get_ontology"` reports which tier is active (`declared-artifact`, `canonical-graph-schema`, or `graph-derived`), along with class hierarchies, object properties, and crisp vs. fuzzy member counts per class.

---

## 2. Type schemas & baseline hierarchy

### Baseline vocabulary

Every crawl-derived or custom type schema builds on 14 stable, domain-neutral baseline entity types (with built-in hierarchy `LAW ⊆ DOCUMENT ⊆ CREATIVE_WORK`) and 16 connection families:

| Category | Built-in Values |
|---|---|
| **Baseline entity types (14)** | `PERSON`, `ORGANIZATION`, `GROUP`, `SOFTWARE_AGENT`, `LOCATION`, `EVENT`, `ACTIVITY`, `PRODUCT`, `SERVICE`, `CREATIVE_WORK`, `DOCUMENT` (`parentType: CREATIVE_WORK`), `LAW` (`parentType: DOCUMENT`), `LANGUAGE`, `CONCEPT` |
| **Connection families (16)** | `IDENTITY`, `HIERARCHY`, `PART_WHOLE`, `AFFILIATION`, `SOCIAL`, `PARTICIPATION`, `ATTRIBUTION`, `OWNERSHIP`, `SPATIAL`, `COMMUNICATION`, `TRANSFER`, `REFERENCE`, `DERIVATION`, `DEPENDENCY`, `CAUSATION`, `TEMPORAL` |

Connection families classify specific predicates at a high level without replacing domain-specific relation names. Baseline entity types keep their canonical hierarchy so custom schemas cannot accidentally invert core relationships.

### Declarative type schema format

A type schema specifies `nodeTypes` (with optional `parentType` and typed `properties`), `relationshipTypes`, and endpoint `patterns`:

```json
{
  "nodeTypes": [
    {
      "label": "Organization",
      "description": "A formal collective actor"
    },
    {
      "label": "Subsidiary",
      "description": "A company controlled by a parent organization",
      "parentType": "Organization",
      "properties": [
        { "name": "jurisdiction", "type": "STRING" },
        { "name": "ownershipPct", "type": "FLOAT" }
      ]
    },
    {
      "label": "Person",
      "description": "A named individual"
    }
  ],
  "relationshipTypes": [
    { "type": "SUBSIDIARY_OF", "description": "Corporate ownership hierarchy" },
    { "type": "WORKS_FOR", "description": "Employment relationship" }
  ],
  "patterns": [
    "(Subsidiary)-[:SUBSIDIARY_OF]->(Organization)",
    "(Person)-[:WORKS_FOR]->(Organization)"
  ]
}
```

When you pass a type schema to `bind_ontology`, Kompile automatically compiles it into formal OWL-RL axioms:
- Each node type becomes a class with closed ancestor chains through `parentType`.
- Each typed property becomes a datatype property with its value domain.
- Endpoint patterns such as `(Person)-[:WORKS_FOR]->(Organization)` generate object-property `domain` and `range` constraints.
- Built-in structural predicates (`PART_OF`, `IS_PART_OF`, `COMPONENT_OF`, `MEMBER_OF`, `CONTAINS`, `SUBCLASS_OF`, `LOCATED_IN`, `ANCESTOR_OF`, `PARENT_OF`) are automatically marked transitive (`owl:TransitiveProperty`).

### Extraction enforcement modes & presets

Configure how strictly document extraction enforces your schema (`kompile graph config set --schema-mode=...`):

| Mode | Behavior |
|---|---|
| `NONE` | No schema enforcement — extraction records any entity and relation types discovered in source documents. |
| `LENIENT` | Schema-guided extraction — prefers declared types while still accepting novel types encountered in messy data. |
| `STRICT` | Only types declared in the schema are accepted; undeclared types are discarded. |

Schema presets live in `~/.kompile/config/schema-presets/` and can be inspected or applied with `kompile graph config presets` / `kompile graph config apply-preset --id=<preset>` (or via `knowledge_graph` actions `list_presets` and `apply_preset`).

---

## 3. Multi-typing & first-class fuzzy types

Real-world entities — especially across e-commerce catalogs, marketplaces, logistics feeds, and large parts or SKU inventories — rarely belong to a single crisp bucket. A product might be asserted cleanly as a `SKU` (inheriting from `PRODUCT`), while extraction from merchant feeds, supplier PDFs, and warehouse sheets assigns graded candidate memberships like `ColdChainEligible: 0.88`, `FinalSalePromoEligible: 0.72`, `RegionalImportRestricted: 0.64`, or `DiscontinuedRisk: 0.74`.

Keeping crisp and fuzzy memberships distinct lets agents **sort ambiguous records explicitly** — filtering by confidence thresholds, rolling up counts across hierarchies, and calling out unclassified or borderline items instead of forcing brittle hard-coded buckets.

### Crisp vs. fuzzy memberships

Every entity cleanly distinguishes two membership sets:
- **Crisp memberships ($\mu_C(e) = 1.0$)**: Explicitly asserted primary and secondary types plus entailed superclasses. Only crisp assertions feed deterministic OWL-RL entailment.
- **Fuzzy memberships ($\mu_C(e) \in (0, 1]$)**: Soft candidate labels carrying both a membership degree and a provenance source tag:

```json
{
  "id": "ent-sku-4410",
  "name": "SKU-4410 Alpine Reserve 750ml",
  "type": "SKU",
  "additionalTypes": ["Product", "PerishableGoods"],
  "fuzzyTypes": [
    { "type": "ColdChainEligible", "degree": 0.88, "confidence": 0.88, "source": "llm" },
    { "type": "RegionalImportRestricted", "degree": 0.64, "confidence": 0.64, "source": "owl-fuzzy" }
  ]
}
```

### Mathematical invariants for inheritance & deduplication

1. **Monotonic upward propagation**: Whenever class $A$ is a subclass of $B$ ($A \sqsubseteq B$), an entity's membership in $B$ is at least its membership in $A$:
   $$\mu_B(e) \ge \mu_A(e)$$
   So a `SKU` with `ColdChainEligible: 0.88` automatically inherits $\ge 0.88$ for any parent class of `ColdChainEligible`.
2. **Lossless entity merging**: When entity resolution merges duplicate alias records (such as `"Cab Sauv 750ml"` and `"SKU-4410-CS"`), crisp types take the set union and fuzzy memberships take the maximum degree per type:
   $$\mu_C(e_1 \cup e_2) = \max\bigl(\mu_C(e_1),\; \mu_C(e_2)\bigr)$$
   so stronger type evidence is never overwritten by a noisier record.

---

## 4. How every reasoning & query tool uses ontologies & fuzzy types

| Harness Capability | Ontology & Fuzzy-Type Behavior |
|---|---|
| **Search & Node Listing** (`knowledge_graph` `list_nodes` / `search_nodes`, `graph_search`) | Matches entities across the full subclass hierarchy (querying `Organization` returns `Subsidiary` members). Set `include_fuzzy_types=true` and optional `min_type_confidence` (defaults to `0.3` when fuzzy matching is enabled, `1.0` when crisp) to include graded matches. |
| **Pattern Queries** (`ask_graph_query`) | Supports unary entity-type conjuncts (for example `{"predicate": "Organization", "args": ["?x"]}`) with subclass subsumption and Łukasiewicz conjunction $T_{\L}(x, y) = \max(0, x + y - 1)$ across crisp and fuzzy memberships. |
| **Claim Verification** (`ask_graph_verify`) | Verifies crisp, subclass-entailed, and fuzzy type claims; enforces functional property uniqueness (`owl:FunctionalProperty`) and emits `REFUTED` with counter-evidence on `owl:disjointWith` violations. |
| **Conformance & Contradictions** (`knowledge_graph` `ontology_conformance`) | Audits the entire graph against OWL consistency, undeclared types, functional/disjoint violations, and endpoint/cardinality constraints — without penalizing valid subclass entailments. |
| **Schema Discovery & Aggregation** (`graph_reasoning_query` `SCHEMA`, `graph_aggregate`, `graph_forecast`) | `SCHEMA` reports both crisp and fuzzy entity types; aggregations and forecasts honor subclass subsumption and fuzzy thresholds. |
| **Deductive Rules, PSL & MEBN** (`ask_graph_explain`, `graph_psl`, `ask_graph_mebn`, `ask_graph_synthesize`) | Subclass hierarchies, domain/range constraints, disjointness rules, and graded type degrees propagate consistently into deductive entailment, PSL soft constraints, MEBN type signatures, and answer synthesis. |

---

## 5. Practical workflows (MCP & CLI)

### Bind an OWL/Turtle ontology to a knowledge graph

```json
{
  "tool": "knowledge_graph",
  "arguments": {
    "action": "bind_ontology",
    "ontology_turtle": "@prefix : <urn:kompile:finance#> .\n@prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .\n@prefix owl: <http://www.w3.org/2002/07/owl#> .\n:Subsidiary rdfs:subClassOf :Organization .\n:Competitor owl:disjointWith :Subsidiary .\n:worksFor a owl:ObjectProperty ; rdfs:domain :Person ; rdfs:range :Organization ."
  }
}
```

Or bind directly from a declarative type-schema JSON payload (automatically compiled to OWL axioms):

```json
{
  "tool": "knowledge_graph",
  "arguments": {
    "action": "bind_ontology",
    "ontology_schema_json": "{\"nodeTypes\":[{\"label\":\"Subsidiary\",\"parentType\":\"Organization\"}],\"patterns\":[\"(Person)-[:WORKS_FOR]->(Organization)\"]}"
  }
}
```

`bind_ontology` attaches the ontology, materializes inferred subclass memberships, updates crisp and fuzzy memberships atomically, and returns class/property counts, inferred counts, and consistency status.

### Inspect active ontology & audit conformance

```json
{ "tool": "knowledge_graph", "arguments": { "action": "get_ontology" } }
```

```json
{ "tool": "knowledge_graph", "arguments": { "action": "ontology_conformance" } }
```

`ontology_conformance` reports overall conformance score, conforming vs. violating entity counts, undeclared type violations, constraint violations, and entities with inferred types.

### Query with subclass subsumption & fuzzy types

```json
{
  "tool": "knowledge_graph",
  "arguments": {
    "action": "list_nodes",
    "node_type": "Organization",
    "include_fuzzy_types": true,
    "min_type_confidence": 0.6
  }
}
```

```json
{
  "tool": "ask_graph_verify",
  "arguments": { "atom": "Organization(Acme Pay)" }
}
```

```json
{
  "tool": "graph_reasoning_query",
  "arguments": { "operation": "SCHEMA" }
}
```

### Remove a declared ontology

```json
{ "tool": "knowledge_graph", "arguments": { "action": "unbind_ontology" } }
```

Removing a declared ontology falls back cleanly to the crawl-derived canonical type schema (if present) or graph-derived types.

### Manage presets from the CLI

```bash
kompile graph config presets
kompile graph config apply-preset --id=technology
kompile graph config set --schema-mode=LENIENT
```

---

## Related pages

- **[Hybrid Reasoning](./hybrid-reasoning.md)** — how ontologies and fuzzy types combine with Datalog, PSL, MEBN, Subjective Logic, and dialectical adjudication
- **[Knowledge Graphs & Grounded Reasoning](./graphs-and-reasoning.md)** — five-step golden path and deployment tiers
- **[Reasoning Traces & Explainability](./reasoning-traces.md)** — unified proof trees, gap analysis, and W3C PROV export
- **[Ontology Governance & Interchange](./ontology-governance-and-interchange.md)** — expert certification, governed metrics, PII redaction, and standards interchange
- **[Graph CLI Commands](../cli/graph-commands.md)** — `kompile graph` terminal commands

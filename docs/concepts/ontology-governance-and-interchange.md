# Ontology Governance, Metrics, Portability & SQL Auto-Derivation

An **ontology** maps business concepts (such as *Customer*, *Order*, or *Net Revenue*) to the underlying graph entities, database tables, relationships, and calculation rules. Automated derivation drafts the first version quickly; Kompile's governance, semantic exploration, and interchange tools let domain experts review, certify, share, and validate that layer before agents depend on it.

For the underlying `.kgraph` typing, subclass inheritance, and fuzzy-type mechanics, see **[Ontologies, Type Schemas & Fuzzy Types](./ontologies-and-type-schemas.md)**.

---

## 1. Expert certification & edit preservation

Automated schema induction and relation resolution are great for drafting concepts from raw documents or databases, but human-reviewed business meanings must never be silently overwritten on the next pass.

- **Certification metadata**: Every entity type, field, relationship, and metric carries certification fields (`certified`, `nameCertified`, `descriptionCertified`, `generationStatus` of `GENERATED` / `FALLBACK` / `MANUAL`, `certifiedBy`, `certifiedAt`, `ownerGroup`, and `note`).
- **Versioned audit trail**: Toggling certification via `PATCH /api/process/ontology/{id}/certify`, `kompile app ontology certify`, or the Contextual Intelligence UI creates a new ontology version and records a `ChangeRecord`.
- **Incremental preservation**: Subsequent automated type-induction and relation-resolution runs keep certified names, descriptions, and relationship definitions intact.

```bash
kompile app ontology certify sales-v1 \
  --kind=ENTITY_TYPE \
  --target=Order \
  --by=alice \
  --note="Reviewed with finance"
```

---

## 2. Field profiles, PII tagging & governed metrics

### Field profiles & PII protection

Each field in an ontology can store data-profiling statistics and lineage (`distinctRatio`, `nullRatio`, `unique`, `allNull`, `detectedDateFormat`, non-PII `sampleValues`, and `physicalColumnRef`) alongside PII sensitivity tags (`pii`, `piiCategory`).

When a field is tagged as PII (for example `EMAIL`, `PHONE`, `SSN`, `FINANCIAL_ACCOUNT`, `IP_ADDRESS`, or `DATE_OF_BIRTH`):
- Its sample values are omitted from semantic exploration responses (`get_term`).
- Its values are excluded from answerability value-matching (`check_answerable`).

### Governed derived metrics & deterministic SQL validation

Instead of letting agents invent ad-hoc arithmetic on every turn, teams define reusable **metrics** (`SQL`, `CYPHER`, or `CEL`) with explicit `unit`, `grain`, optional `numerator`/`denominator` contracts, and `sourceBindings`:

| Endpoint | Purpose |
|---|---|
| `GET /api/process/ontology/{id}/metrics` | List governed metrics on the latest ontology version |
| `POST /api/process/ontology/{id}/metrics` | Validate and add a governed metric (returns HTTP `422` on syntax or catalog errors, `409` on duplicate name/ID) |
| `PUT /api/process/ontology/{id}/metrics/{metricId}` | Validate and update an existing metric |
| `DELETE /api/process/ontology/{id}/metrics/{metricId}` | Remove a metric (increments ontology version) |
| `POST /api/process/ontology/{id}/metrics/validate` | Dry-run validate a metric definition without saving |
| `POST /api/process/ontology/{id}/sql/validate` | Validate any SQL query against the ontology catalog |

The deterministic SQL validator enforces three checks before a query or metric is accepted:
1. **Read-only full query**: Rejects mutating statements (`INSERT`, `UPDATE`, `DELETE`, `DROP`, etc.), unbalanced parentheses, and bare expressions without `SELECT ... FROM ...`.
2. **Catalog resolution**: Verifies referenced tables and qualified columns against the ontology's entity types and fields, returning closest-name suggestions for typos.
3. **Aggregate join-fanout guard**: Emits a `FANOUT_RISK` warning when an aggregate (`SUM`, `COUNT`, `AVG`, `MIN`, `MAX`) joins two keys whose profiles prove non-uniqueness (`unique = false` or `distinctRatio < 0.95` and not a primary key).

---

## 3. Readiness, semantic glossary, concept paths & answerability pre-flight

Agents and operators can inspect semantic coverage before paying for full query or reasoning loops. The five read operations work both against a running Kompile server (`/api/graph-ontology/...`) and **offline against a project-local `.kgraph` archive** through the `knowledge_graph` MCP tool.

| MCP Action (`knowledge_graph`) | REST Endpoint | CLI Command | Offline `.kgraph` | What it returns |
|---|---|---|---|---|
| `ontology_readiness` | `GET /api/graph-ontology/readiness?factSheetId=...` | `kompile app ontology readiness --fact-sheet=1` | Yes | Single `ready` verdict combining bound ontology, term/metric counts, OWL consistency, certification ratio, and actionable `blockers`/`warnings`. |
| `search_terms` | `GET /api/graph-ontology/terms?factSheetId=...&query=...` | `kompile app ontology terms --fact-sheet=1 --query=order` | Yes | Ranked glossary terms matching names, aliases, descriptions, physical tables, fields, or metrics. |
| `get_term` | `GET /api/graph-ontology/terms/{term}?factSheetId=...` | `kompile app ontology describe Order --fact-sheet=1` | Yes | Concept description, aliases, fields (with PII samples redacted), owned metrics, and incoming/outgoing relationships with join evidence. |
| `find_concept_path` | `GET /api/graph-ontology/terms/{from}/path/{to}?factSheetId=...` | `kompile app ontology path Order Region --fact-sheet=1` | Yes | Shortest semantic/join hop chain between two concepts, preferring certified, declared, and live-verified join edges. |
| `check_answerable` | `POST /api/graph-ontology/answerable` | `kompile app ontology check-answerable "..." --fact-sheet=1` | Yes | Cheap pre-flight coverage grade (`ANSWERABLE`, `PARTIALLY_ANSWERABLE`, `UNANSWERABLE`), `coverageScore`, `matchedTerms`, `matchedMetrics`, and `uncoveredConcepts`. |

Additional server-mode MCP actions on `knowledge_graph`: `certify_ontology`, `list_metrics`, `validate_sql`, `export_ontology`, `import_ontology`, and `derive_sql_ontology`.

---

## 4. Portable standards interchange (Apache Ossie, Auto-Ontology YAML & OWL Turtle)

Kompile imports and exports ontologies in four formats without vendor lock-in:

| Format flag | Standard / Dialect | Round-trip contents |
|---|---|---|
| `ossie` | **Apache Ossie YAML** | `datasets`, `relationships`, `metrics`, field profiles, PII tags, join evidence, and certification metadata |
| `auto_ontology` | **NVIDIA Auto-Ontology YAML** | `data_layer` (databases, schemas, tables, columns, declared FKs) + `semantic_layer` (`terms`, `semantic_fks`, `sql_attributes`) |
| `owl_turtle` | **OWL 2 / RDFS / SKOS Turtle** | `owl:Ontology`, `owl:Class`, `rdfs:subClassOf`, `skos:altLabel`, `owl:ObjectProperty`, `owl:TransitiveProperty`, `owl:DatatypeProperty` |
| `kompile_json` | **Kompile JSON** | Canonical `OntologySchema` document |

### Pre-write conflict detection & dry-run previews

Imports (`POST /api/process/ontology/import` or `kompile app ontology import`) auto-detect the format when omitted, support `dryRun: true` diff previews and non-destructive merge (`replace: false`), and fail closed with HTTP `409 Conflict` (`detail.code = "model_import_conflict"`) whenever any of these conditions occur:

- `DUPLICATE_PAYLOAD_ID` — duplicate entity or metric identifiers within the incoming file
- `NATURAL_NAME_CONFLICT` — conflicting definitions for an existing entity when `replace=false`
- `IDENTITY_PATH_MISMATCH` — an entity maps to a different `physicalTableRef` than in the target ontology
- `CERTIFIED_OVERWRITE` — the import would modify or remove an expert-certified concept (requires explicit `allowCertifiedOverwrite: true` after review)

```bash
# Export as Apache Ossie YAML
kompile app ontology export sales-v1 --format=ossie --output=sales.ossie.yaml

# Preview diffs and conflict checks before writing
kompile app ontology import sales.ossie.yaml --target-id=sales-v1 --dry-run

# Apply once conflicts are resolved
kompile app ontology import sales.ossie.yaml --target-id=sales-v1 --replace
```

---

## 5. Auto-deriving an ontology from a SQL database

Point Kompile at any relational database reachable via JDBC (`POST /api/process/ontology/derive/sql` or `kompile app ontology derive-sql`) to draft an ontology grounded in real schemas and sampled data:

1. **Scoped metadata extraction**: Reads tables, views, columns, primary keys, and declared foreign keys, filtered by `schemaAllowlist`, `tableAllowRegex`, and `tableDenyRegex` (deny always wins).
2. **Bounded data profiling**: Samples up to `sampleLimit` rows per table (default `1000`, capped at `5000`) to measure `distinctRatio`, `nullRatio`, key uniqueness (`>= 0.95`), full-table `allNull` verification, low-cardinality enum values, date formats (`yyyy-MM-dd`, `ISO-8601`, `MM/dd/yyyy`), and PII tags (redacting PII samples).
3. **Term families & junction tables**: Groups prefixed schema copies (such as `OLD_PRODUCTS` and `NEW_PRODUCTS`) into a shared `termFamily` so foreign-key matching never crosses mismatched copies, flags junction/bridge tables, and generates bridge count metrics.
4. **Live-verified semantic foreign keys**: Matches undeclared FK-like columns (`*_id`, `*_key`, `*_code`) against candidate target primary keys and verifies them with a bounded live SQL join + containment calculation (`method = VALUE_CONFIRMED`, `joinVerified = true`).

```bash
kompile app ontology derive-sql \
  --jdbc-url="jdbc:postgresql://localhost:5432/sales" \
  --name="Sales SQL Ontology" \
  --schemas="sales,warehouse" \
  --deny-regex="^(tmp_|internal_).*"
```

---

## 6. Using it in Contextual Intelligence (`:8083`)

In the Contextual Intelligence web app (**`/#/ontology` → `1. Setup & Verify`**), **Step 5: Governance, Metrics, Answerability & Portability** surfaces all of these workflows directly in the browser:

- Click **Check Readiness** to inspect term/metric counts, certification coverage, and any blockers.
- Use **Question Answerability Pre-Flight** to test sample business questions and immediately see matched terms, matched metrics, and uncovered gaps.
- Toggle **Certify / Uncertify** on any entity type to protect human-reviewed meanings.
- Add, validate, or delete SQL **Governed Metrics** with inline catalog and fanout feedback.
- **Export** the active ontology as Apache Ossie YAML, Auto-Ontology YAML, OWL 2 Turtle, or JSON, and run **Dry-Run Check** or **Import** with structured conflict diagnostics.

---

## Related pages

- **[Ontologies, Type Schemas & Fuzzy Types](./ontologies-and-type-schemas.md)** — `.kgraph` typing, OWL-RL classification, and fuzzy types
- **[App Commands (`kompile app ontology`)](../cli/app-commands.md#ontology)** — complete CLI command reference
- **[MCP Tool Catalog](../mcp/tools.md)** — `knowledge_graph` ontology actions
- **[Contextual Intelligence Walkthrough](../getting-started/contextual-intelligence-walkthrough.md)** — end-to-end UI guide

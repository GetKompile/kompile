# Ontology Governance, Metrics, Portability & Database Auto-Derivation

An **ontology** maps business concepts (such as *Customer*, *Order*, or *Net Revenue*) to underlying graph entities, structured tables, relationships, and calculation rules. Automated derivation drafts the first version quickly; Kompile's governance, semantic exploration, and interchange tools let domain experts review, certify, share, and validate that layer before agents depend on it.

For the underlying `.kgraph` typing, subclass inheritance, and fuzzy-type mechanics, see **[Ontologies, Type Schemas & Fuzzy Types](./ontologies-and-type-schemas.md)**.

---

## 1. Expert certification & edit preservation

Automated schema induction and relation resolution draft concepts rapidly from raw documents or databases, but human-reviewed business meanings must never be silently overwritten on the next crawl.

- **Certification metadata**: Every entity type, field, relationship, and metric records whether its name and description are human-certified, how it was created (`GENERATED`, `FALLBACK`, or `MANUAL`), who certified it, when, which owner group is responsible, and any review notes.
- **Versioned audit trail**: Certifying a concept through `kompile app ontology certify`, the `knowledge_graph` MCP tool (`action="certify_ontology"`), or the Contextual Intelligence (`:8083`) UI increments the ontology version and logs a permanent audit entry.
- **Incremental preservation**: Subsequent automated type-induction and relation-resolution passes preserve certified names, descriptions, and relationship definitions untouched.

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

Each ontology field can store data-profiling statistics (distinctness ratio, null ratio, uniqueness, all-null checks, detected date format, and non-sensitive sample values) alongside PII sensitivity tags (such as `EMAIL`, `PHONE`, `SSN`, `FINANCIAL_ACCOUNT`, `IP_ADDRESS`, or `DATE_OF_BIRTH`).

When a field is tagged as PII:
- Its sample values are automatically redacted from semantic glossary responses (`get_term`).
- Its values are excluded from pre-flight answerability value matching (`check_answerable`).

### Governed derived metrics & deterministic query validation

Instead of letting agents invent ad-hoc arithmetic on every turn, teams define reusable **governed metrics** (`SQL`, `CYPHER`, or `CEL`) with explicit units, aggregation grain, optional numerator/denominator contracts, and source bindings. Manage and validate metrics directly through the Contextual Intelligence (`:8083`) UI or the `knowledge_graph` MCP tool (`list_metrics`, `validate_sql`).

Before a metric or analytical query is accepted, Kompile's deterministic validator enforces three safety checks:
1. **Read-only full query**: Rejects any mutating statement (`INSERT`, `UPDATE`, `DELETE`, `DROP`), malformed syntax, or bare fragments without a complete read query.
2. **Catalog resolution**: Verifies every referenced table and column against the ontology's entity types and fields, suggesting closest matches for typos.
3. **Aggregate join-fanout guard**: Emits a `FANOUT_RISK` warning whenever an aggregate (`SUM`, `COUNT`, `AVG`, `MIN`, `MAX`) joins two keys whose field profiles indicate non-uniqueness (distinct ratio $< 0.95$ and not a primary key) — preventing silent double-counting in financial or operational rollups.

---

## 3. Readiness, semantic glossary, concept paths & answerability pre-flight

Agents and operators can inspect semantic coverage before paying for full reasoning loops. All five read-only exploration actions work both against a running Kompile workspace and **offline against a project-local `.kgraph` archive** through the `knowledge_graph` MCP tool and CLI:

| MCP Action (`knowledge_graph`) | CLI Command | Works Offline? | What It Returns |
|---|---|---|---|
| `ontology_readiness` | `kompile app ontology readiness --fact-sheet=1` | Yes | Coverage summary: declared entities, relationships, metrics, certification percentage, and active ontology tier. |
| `list_terms` | `kompile app ontology terms --fact-sheet=1` | Yes | Searchable business glossary of entity types, synonyms/aliases, and owned metrics. |
| `get_term` | `kompile app ontology describe Order --fact-sheet=1` | Yes | Concept description, aliases, fields (with PII samples redacted), owned metrics, and incoming/outgoing relationships with join evidence. |
| `find_concept_path` | `kompile app ontology path Order Region --fact-sheet=1` | Yes | Shortest semantic/join hop chain between two concepts, preferring certified, declared, and verified join edges. |
| `check_answerable` | `kompile app ontology check-answerable "..." --fact-sheet=1` | Yes | Cheap pre-flight coverage grade (`ANSWERABLE`, `PARTIALLY_ANSWERABLE`, `UNANSWERABLE`), coverage score, matched terms, matched metrics, and uncovered concepts. |

Additional connected-workspace MCP actions on `knowledge_graph`: `certify_ontology`, `list_metrics`, `validate_sql`, `export_ontology`, `import_ontology`, and `derive_sql_ontology`.

---

## 4. Portable standards interchange

Kompile imports and exports ontologies in four open and portable formats without vendor lock-in:

| Format Flag | Standard / Dialect | Round-Trip Contents |
|---|---|---|
| `ossie` | **Apache Ossie YAML** | Datasets, relationships, governed metrics, field profiles, PII tags, join evidence, and certification metadata |
| `auto_ontology` | **NVIDIA Auto-Ontology YAML** | Data layer (databases, schemas, tables, columns, foreign keys) + semantic layer (terms, semantic links, attributes) |
| `owl_turtle` | **OWL 2 / RDFS / SKOS Turtle** | Classes, subclass hierarchies, alternative labels, object properties, transitive properties, and datatype properties |
| `kompile_json` | **Kompile Ontology JSON** | Canonical portable ontology document |

### Pre-write conflict detection & dry-run previews

Imports (`kompile app ontology import` or `knowledge_graph action=import_ontology`) auto-detect the format when omitted, support dry-run diff previews and non-destructive merges, and fail closed whenever any of these safety conflicts arise:

- `DUPLICATE_PAYLOAD_ID` — duplicate entity or metric identifiers within the incoming file
- `NATURAL_NAME_CONFLICT` — conflicting definitions for an existing entity during a non-destructive merge
- `IDENTITY_PATH_MISMATCH` — an entity maps to a different underlying table reference than in the target ontology
- `CERTIFIED_OVERWRITE` — the import would modify or remove an expert-certified concept (requires explicit opt-in after review)

```bash
# Export as Apache Ossie YAML
kompile app ontology export sales-v1 --format=ossie --output=sales.ossie.yaml

# Preview diffs and conflict checks before writing
kompile app ontology import sales.ossie.yaml --target-id=sales-v1 --dry-run

# Apply once conflicts are resolved
kompile app ontology import sales.ossie.yaml --target-id=sales-v1 --replace
```

---

## 5. Auto-deriving an ontology from a relational database

Point Kompile at a relational database via `kompile app ontology derive-sql` (or `knowledge_graph action=derive_sql_ontology`) to draft an ontology grounded in real schemas and sampled data:

1. **Scoped metadata extraction**: Reads tables, views, columns, primary keys, and declared foreign keys, filtered by schema allowlists and table allow/deny patterns (deny rules always take precedence).
2. **Bounded data profiling**: Samples a bounded number of rows per table (default `1,000`, capped at `5,000`) to measure distinctness ratios, null ratios, key uniqueness ($\ge 0.95$), full-table null checks, low-cardinality value domains, date formats, and PII sensitivity tags (automatically redacting PII samples).
3. **Term families & bridge tables**: Groups versioned or prefixed table copies (such as `OLD_PRODUCTS` and `NEW_PRODUCTS`) into separate families so inferred relationships never cross mismatched table generations, detects many-to-many bridge tables, and drafts bridge count metrics.
4. **Verified semantic links**: Matches undeclared identifier columns (`*_id`, `*_key`, `*_code`) against candidate target primary keys and verifies containment with a bounded read-only join check before marking the relationship verified.

```bash
kompile app ontology derive-sql \
  --url="postgresql://localhost:5432/sales" \
  --name="Sales SQL Ontology" \
  --schemas="sales,warehouse" \
  --deny-regex="^(tmp_|internal_).*"
```

---

## Related pages

- **[Ontologies, Type Schemas & Fuzzy Types](./ontologies-and-type-schemas.md)** — three-layer typing, OWL-RL entailment, fuzzy memberships, and conformance
- **[Hybrid Reasoning](./hybrid-reasoning.md)** — how certified ontologies ground multi-hop verification and quantitative queries
- **[Reasoning Traces & Explainability](./reasoning-traces.md)** — inspectable derivation chains, gap analysis, and W3C PROV export

# Reasoning Traces & Explainability

When an agent answers a complex multi-hop question over messy, high-volume data — reconciling product categories and fulfillment rules across e-commerce storefronts, 3-way matching vendor invoices against purchase orders and bank settlements, routing around a supplier delay across thousands of SKUs, or auditing compliance across conflicting feeds — an unreferenced answer cannot be trusted.

Every conclusion produced by Kompile's **[Hybrid Reasoning](./hybrid-reasoning.md)** engines — deductive Datalog and First-Order Logic rules, OWL-RL ontologies, Probabilistic Soft Logic (PSL), Bayesian and MEBN inference, Subjective Logic fusion, dialectical claim adjudication, quantitative formulas, and process mining — is normalized into a single, walkable, portable proof tree: a **Reasoning Trace**.

Instead of exposing opaque scores, reasoning traces leave a durable evidence chain that **agents inspect before answering** and **humans review alongside the answer**: **why** a multi-hop conclusion holds, **which exact records, documents, or facts support or rebut it**, **what evidence is missing or contested**, and **how to export provenance in W3C PROV format**. *(See **[Data Wrangling & Messy Catalogs](../getting-started/data-wrangling-and-logistics.md)** for an operational walkthrough.)*

---

## 1. The unified proof-tree model

A reasoning trace is a rooted tree of immutable reasoning steps. The **root** states the top-level conclusion; each step lists the **premises** (child steps) that derived, supported, or attacked it, recursively down to observed **fact** or explicit **assumption** leaves.

### What every step records

| Attribute | Meaning |
|---|---|
| **Kind** | The semantic role of the step in the proof tree (11 categories below) |
| **Conclusion** | The claim, logical atom, relation, or numeric value established by this step |
| **Operation** | The rule identifier, inference operation, or solver diagnostic (for example `observed`, `psl-map value=0.72`, `w=2.0 d=0.05 dir=up`) |
| **Confidence** | Calibrated scalar confidence in $[0.0, 1.0]$ |
| **Opinion** *(optional)* | Full Subjective Logic epistemic opinion $\omega = (b, d, u, a)$ — belief, disbelief, uncertainty, and base rate with $b + d + u = 1$ |
| **Source** *(optional)* | Provenance identifier pointing back to the originating document, chunk, fact, graph element, or run |
| **Premises** | Supporting, deriving, or rebutting child steps (empty for leaf steps) |
| **Annotations** *(optional)* | Structured metadata such as learned model scores, revision status, or rule diagnostics |

### The 11 step kinds

| Step Kind | Role in the Proof Tree |
|---|---|
| `FACT` | Observed base fact grounded in the knowledge graph or source corpus (leaf) |
| `ASSUMPTION` | Hypothesized or counterfactual input supplied for scenario testing (leaf) |
| `RULE` | Crisp logical or ontological rule application (Datalog, FOL, OWL-RL) |
| `FUSION` | Multi-signal or Subjective Logic evidence combination across modalities |
| `INFERENCE` | Probabilistic inference step (PSL / HL-MRF, MEBN, or Bayesian network) |
| `QUERY` | Structured retrieval or graph lookup step |
| `CALCULATION` | Deterministic numeric calculation or table/graph aggregation |
| `VALIDATION` | Unit, dimensional, replay, schema, or reconciliation verification check |
| `OPTIMIZATION` | Constrained goal-seek (`SOLVE_TARGET`) or optimization step |
| `REBUTTAL` | Counter-evidence or argument that attacks or weakens the parent conclusion |
| `REVISION` | Belief-revision event where a prior conclusion was updated or retracted after defeating evidence |

---

## 2. How each reasoning paradigm produces traces

Every engine in Kompile's hybrid reasoning stack maps its native mathematical output onto the exact same proof-tree grammar:

| Reasoning Paradigm | What the Trace Captures |
|---|---|
| **Deductive Logic, OWL-RL & Truth Maintenance** | Complete rule-firing derivation chain from the target conclusion down to observed `FACT` leaves, preserving source provenance and surfacing explicit `REBUTTAL` and `REVISION` steps whenever defeating evidence triggers belief revision or fact retraction. |
| **Probabilistic Soft Logic (PSL / HL-MRF)** | **KKT rule-force decomposition**: a root `INFERENCE` step (`psl-map value=...`) backed by the strongest contributing `RULE` premises ranked by weighted potential (reporting rule weight $w$, distance to satisfaction $d$, push direction `dir=up` or `dir=down`, and potential), grounded in observed `FACT` leaves with source provenance. |
| **Subjective Logic Evidence Fusion** | Preserves per-step opinions $(b, d, u, a)$ across contributing modalities rather than collapsing conflicting signals into a single averaged float — distinguishing *high uncertainty* from *active conflict*. |
| **Dialectical Claim Adjudication (QBAF / DF-QuAD)** | Organizes a multi-signal claim dossier into `PRO` supporting arguments and `CON` attacking arguments scored under DF-QuAD semantics, surfacing every refuting finding as a first-class `REBUTTAL` step. |
| **Quantitative Models & Scenarios** | Deterministic `CALCULATION`, `VALIDATION`, and `OPTIMIZATION` steps recording input values, unit checks, baseline-vs-intervention deltas (`SCENARIO`), and target convergence (`SOLVE_TARGET`). |
| **Process Mining** | Event-log process discovery, conformance checks, and workflow suggestions captured as structured traces streamed to the chat and Contextual Intelligence UI. |

### Example: reading a PSL rule-force trace

```text
INFERENCE  "isActive(alice)"  "psl-map value=0.72"  confidence=0.72
  RULE     "worksFor(x, org) & activeOrg(org) -> isActive(x)"  "w=2.0 d=0.05 dir=up pot=0.10"  confidence=0.95
    FACT   "worksFor(alice, acme)"  "observed"  confidence=0.90  source=doc:hr-roster#chunk-4
    FACT   "activeOrg(acme)"        "observed"  confidence=1.00  source=doc:filing-2026#chunk-1
  REBUTTAL "onLeave(alice)"         "observed"  confidence=0.40  source=doc:calendar#chunk-9
```

Reading this trace immediately tells both an agent and a human reviewer:
1. Why the posterior truth value is `0.72` rather than `1.00`: the employment rule pushes `isActive(alice)` **up** with weight `2.0`, backed by two cited documents (`hr-roster#chunk-4` and `filing-2026#chunk-1`).
2. Why uncertainty remains: an observed `REBUTTAL` (`onLeave(alice)` from `calendar#chunk-9`) pulls against the conclusion.
3. Exactly which source passages to open if a reviewer wants to verify the claim manually.

---

## 3. Compact rendering, citeable attribution & gap analysis

A raw proof tree can span dozens of nested steps. Kompile provides three distinct views over the exact same trace so agents stay within context budgets while preserving full auditability:

### Bounded context rendering
Traces render into concise, bounded plain text (defaulting to at most 20 lines and 280 characters per line) that preserves target conclusions, calibrated confidences, Subjective Logic opinions, modality breakdowns, active rules, and derivation hierarchy without flooding the agent's context window.

### Citeable attribution index
Alongside the rendered tree, every step receives a stable step identifier and structured provenance references linking directly to source documents, chunks, graph nodes, graph edges, fact sheets, reasoning runs, rules, and modalities. Downstream agents and UIs use these references to cite exact evidence inline.

### Deterministic gap analysis (*"what should we verify next?"*)
Before stating an answer, Kompile analyzes the trace deterministically and emits bounded, step-addressable **gap records** (capped at 12 per trace), each with a gap category, severity, follow-up verification question, reason, and related step IDs:

| Gap Category | Mathematical / Structural Trigger |
|---|---|
| `UNCERTAIN_OPINION` | A step carries a Subjective Logic opinion with uncertainty $u \ge 0.60$ (thin evidence; takes precedence over scalar low-confidence warnings). |
| `CONTESTED_EVIDENCE` | A step carries an opinion with both belief $b \ge 0.30$ and disbelief $d \ge 0.30$, or sibling premises exhibit pairwise conflict $\ge 0.25$. |
| `LOW_CONFIDENCE` | A scalar-only root conclusion (no full opinion) has confidence $< 0.60$ (`HIGH` severity below `0.40`, `MEDIUM` otherwise). |
| `MODALITY_DISAGREEMENT` | Multiple reasoning modalities disagree on the same target by $\ge 0.35$. |
| `MISSING_PROVENANCE` | A step lacks citeable source, document, or chunk references. |
| `MISSING_SUPPORT` / `MISSING_SUPPORT_FINDINGS` | A derived conclusion or entailment lacks grounded base observations. |
| `UNCERTAIN_EVIDENCE` | Step content contains explicit uncertainty or fallback markers (`unknown`, `unavailable`, `no signal`, `missing`, `failed`). |
| `MISSING_TRACE` / `MISSING_CONFIDENCE` | A trace payload or confidence score is absent. |
| `MISSING_MODALITIES` / `MISSING_MODALITY_DETAIL` | A composite multi-modality trace is missing expected per-modality breakdowns. |

When a trace surfaces `UNCERTAIN_OPINION` or `MISSING_SUPPORT`, the agent knows to either fetch the missing documents or abstain with an `UNKNOWN` verdict rather than guessing. When it surfaces `CONTESTED_EVIDENCE` or `MODALITY_DISAGREEMENT`, the agent presents both sides with their exact citations.

---

## 4. Portable traces, strict scoping & W3C PROV lineage

### Bounded portable format
Reasoning traces travel in a strict, bounded portable format (`kompile.reasoning-trace` v1) with hard safety limits — at most **1 MiB** payload, **512** steps, tree depth **64**, **64** premises per step, **64** annotations per step, and **4,096** bytes per text field — preserving step IDs, Subjective Logic opinions $(b, d, u, a)$, and annotations cleanly inside `.kgraph` bundles.

### Strict grounding hygiene in chat context
When grounded graph context is injected into chat, Kompile enforces strict scoping:
- Only the immediate graph neighborhood around retrieved seed entities is included (bounded at 32 nodes, 96 relations, 4 traces, and 16 trace steps).
- A stored reasoning trace is included **only if it directly references at least one retrieved entity**.
- Learned model scores are kept explicitly separate from raw extraction confidences so an inferred score is never mistaken for an observed fact.

### W3C PROV export for compliance & audit pipelines
For external compliance, audit logs, and enterprise lineage pipelines, any reasoning trace can be exported to standard **W3C PROV-N** or **PROV-JSON**:

| Reasoning Trace Element | W3C PROV-DM Mapping |
|---|---|
| `FACT` (leaf) | `prov:Entity` (deduplicated by conclusion) |
| `ASSUMPTION` (leaf) | `prov:Entity` annotated as an explicit assumption |
| `RULE` / `INFERENCE` / `FUSION` / `QUERY` / derived step | `prov:Entity` (conclusion) + `prov:Activity` (operation), linked via `prov:wasGeneratedBy`, `prov:used`, and `prov:wasDerivedFrom` |

---

## 5. Inspecting reasoning traces via MCP tools

Agents and users inspect reasoning traces directly through Kompile's MCP tools — working both **folder-locally** over a `.kgraph` archive and against a **Contextual Intelligence (`:8083`)** or full server deployment:

| MCP Tool | What It Returns | Example Call |
|---|---|---|
| `ask_graph_explain` | Step-by-step derivation tree showing which rules fired and which observed facts produced the verdict. | `ask_graph_explain atom="worksFor(Alice, Acme)"` |
| `ask_graph_explain_fused` | Fused Subjective Logic breakdown (`belief`, `disbelief`, `uncertainty`, support vs. counter-evidence) across reasoning modalities. | `ask_graph_explain_fused target="worksFor(Alice, Acme)"` |
| `graph_reason` | One-call verdict or entity dossier combining supporting evidence, learned scores, and rendered reasoning trace. | `graph_reason target="worksFor(Alice, Acme)"` |
| `graph_reasoning_query` | Typed `VERIFY`, `WHY` (why a relation holds), and `WHY_NOT` (why it fails and what missing facts or paths would change it) with compact trace output, opinions, and learned scores. | `graph_reasoning_query operation="WHY_NOT" entity="Alice" target="Acme" relationTypes=["WORKS_FOR"]` |
| `ask_graph_claim` | Multi-signal claim dossier with dialectical QBAF adjudication surfacing `PRO` supporters and `CON` `REBUTTAL` steps. | `ask_graph_claim claim="Alice leads Platform Engineering"` |
| `process_mining` | Process discovery and conformance results linked to a inspectable reasoning trace ID. | `process_mining action="discover" fact_sheet_id=1` |

In the browser, the **Contextual Intelligence (`:8083`)** companion UI renders the same traces visually in its **Reasoning**, **Ontologies**, and **GraphRAG QA** views — and streams live MCP reasoning traces directly into the Web Harness (`:8081`).

---

## Related pages

- **[Hybrid Reasoning](./hybrid-reasoning.md)** — the conceptual and mathematical framework combining LLMs with symbolic, probabilistic, evidential, dialectical, and quantitative reasoning
- **[Knowledge Graphs & Grounded Reasoning](./graphs-and-reasoning.md)** — five-step golden path, portable `.kgraph` bundles, deployment tiers, and benchmark highlights
- **[Ontologies, Type Schemas & Fuzzy Types](./ontologies-and-type-schemas.md)** — type schemas, OWL-RL axioms, fuzzy memberships, and conformance checking
- **[Auditing & Provenance](./auditing.md)** — harness-level audit trails and tool provenance

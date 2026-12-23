# Hybrid Reasoning

Large language models are fluent at interpreting messy questions, drafting plans, and reading unstructured prose — yet on their own they struggle to verify multi-hop facts, enforce strict domain constraints, weigh conflicting sources, compute exact numeric rollups, or abstain cleanly when evidence is missing. Conversely, classical symbolic reasoners and probabilistic graphical models are mathematically rigorous, but rigid when faced with raw documents, ambiguous phrasing, or open-ended questions.

**Hybrid reasoning** in Kompile combines both worlds inside the harness: language models handle natural-language understanding, hypothesis formulation, and synthesis, while formal symbolic, probabilistic, evidential, dialectical, and quantitative reasoning engines check claims over a structured knowledge graph and return walkable **[Reasoning Traces](./reasoning-traces.md)** before an answer is stated.

---

## 1. The neuro-symbolic verification loop

Rather than asking a model to retrieve a handful of text chunks and guess in a single pass, Kompile runs a **bidirectional verification loop** between the agent and the knowledge graph:

```text
  User Question
       │
       ▼
  ┌──────────────────────────────────────────────────────────┐
  │  1. Formulate & Plan (Language Model / Agent)            │
  │     • Discover schema & predicates                       │
  │     • Retrieve candidate passages & graph neighborhoods  │
  │     • Propose claims, relation paths, or scenarios       │
  └──────────────────────────┬───────────────────────────────┘
                             │  MCP reasoning tools
                             ▼
  ┌──────────────────────────────────────────────────────────┐
  │  2. Formal Evaluation (Hybrid Reasoning Engines)         │
  │     • Deductive logic, OWL-RL ontologies & fuzzy types   │
  │     • Probabilistic Soft Logic (PSL / HL-MRF)            │
  │     • Relational Bayesian networks (MEBN & Bayes)        │
  │     • Subjective Logic evidence fusion                   │
  │     • Dialectical argumentation (QBAF / DF-QuAD)         │
  │     • Quantitative formulas, scenarios & goal-seeking    │
  └──────────────────────────┬───────────────────────────────┘
                             │  Verdict + calibrated confidence + trace + gaps
                             ▼
  ┌──────────────────────────────────────────────────────────┐
  │  3. Inspect, Refine & Answer (Faithful Grounding)        │
  │     • Inspect fired rules, counter-evidence & open gaps  │
  │     • Request additional evidence if uncertainty is high │
  │     • Answer with exact citations — or abstain cleanly   │
  └──────────────────────────────────────────────────────────┘
```

This loop synthesizes four core ideas from neuro-symbolic AI:

1. **External verification over self-critique**: Autoregressive models are unreliable verifiers of their own chains of thought. Offloading verification to formal solvers provides an external, repeatable ground-truth check whose structured verdict feeds back into the model's context.
2. **Solver diagnostics as refinement signals**: When a rule is violated, a constraint is inconsistent, or a required premise is missing, the reasoner reports exact rule distances and gap questions rather than an opaque score — allowing the agent to gather missing facts or revise its hypothesis.
3. **Path-grounded graph reasoning**: Multi-hop questions are answered along explicit relation chains and graph neighborhoods rather than disconnected text fragments, preventing hop-skipping and false entity merges.
4. **Faithful external traces**: Instead of relying on post-hoc natural-language explanations invented by the LLM, every conclusion is backed by an externally constructed **[Reasoning Trace](./reasoning-traces.md)** recording which facts, rules, weights, and rebuttals actually produced the result.

---

## 2. The six reasoning paradigms over one knowledge graph

Hybrid reasoning in Kompile is not a single monolithic algorithm. Different questions require different mathematics — strict deduction for compliance rules, soft logic for noisy catalog signals, Bayesian conditioning for causal what-ifs, Subjective Logic for conflicting sources, dialectical scoring for contested claims, and exact arithmetic for financial or operational rollups.

All six paradigms operate over the same portable `.kgraph` knowledge graph and surface results through a unified MCP tool interface:

| Paradigm | Mathematical Foundation | Best Used For | Primary MCP Tools |
|---|---|---|---|
| **1. Deductive & Ontological Logic** | Datalog, First-Order Logic (FOL), OWL-RL entailment, Truth Maintenance & Belief Revision | Multi-hop rule entailment, taxonomy inheritance, disjointness & functional uniqueness checks, retraction cascades | `ask_graph_query`, `ask_graph_verify`, `ask_graph_explain`, `ask_graph_assert`, `ask_graph_retract`, `knowledge_graph` |
| **2. Fuzzy Type Systems** | Graded membership $\mu_C(e) \in (0, 1]$, monotonic subclass propagation, Łukasiewicz conjunction | Ambiguous or overlapping categories across messy catalogs, risk flags, and borderline classifications | `knowledge_graph`, `ask_graph_query`, `ask_graph_verify`, `graph_reasoning_query` |
| **3. Probabilistic Soft Logic (PSL)** | Hinge-Loss Markov Random Fields (HL-MRF), convex MAP inference, KKT rule-force decomposition | Continuous truth values in $[0, 1]$ under noisy evidence, soft rule weighting, counterfactual evidence clamping | `graph_psl` |
| **4. Relational & Causal Bayesian Networks** | Multi-Entity Bayesian Networks (MEBN / SSBN), Bayesian belief propagation, MPE & sensitivity analysis | Conditional probability queries, diagnosing root causes, what-if interventions, most probable explanations | `ask_graph_mebn`, `graph_bayes`, `graph_reason` |
| **5. Subjective Logic Evidence Fusion** | Four-tuple epistemic opinions $\omega = (b, d, u, a)$ with $b + d + u = 1$, cumulative & averaging fusion | Combining independent or conflicting evidence modalities without losing the distinction between ignorance and contradiction | `ask_graph_verify`, `ask_graph_explain_fused`, `ask_graph_synthesize` |
| **6. Dialectical Argumentation & Quantitative Models** | Quantitative Bipolar Argumentation (QBAF) under DF-QuAD semantics; deterministic formula evaluation & constrained optimization | Weighing `PRO` supporters against `CON` attackers on complex claims; exact calculations, scenario deltas, and target goal-seeking | `ask_graph_claim`, `graph_reasoning_query` (`MODELS`, `CALCULATE`, `SCENARIO`, `SOLVE_TARGET`), `graph_aggregate` |

Complementing these six engines, **hybrid retrieval** fuses lexical scoring (BM25), dense semantic similarity, 2-hop graph traversal (Personalized PageRank), and Knowledge Graph Embeddings (**TransE** / **RotatE**) via `knowledge_search`, `rag_search`, `graph_search`, and `graph_embeddings`.

---

## 3. Mathematical foundations

### 3.1 Crisp logic, OWL-RL entailment & truth maintenance

Given a set of observed facts (ground atoms $p(c_1, \dots, c_k)$) and Horn / First-Order rules of the form:

$$B_1 \land B_2 \land \dots \land B_m \rightarrow H$$

forward-chaining materializes entailed conclusions while recording the exact derivation tree for every derived atom. Ontological axioms extend deduction automatically:

- **Subclass subsumption**: $C_1 \sqsubseteq C_2$ and $C_1(x) \models C_2(x)$
- **Class equivalence**: $C_1 \equiv C_2$ propagates memberships bidirectionally
- **Disjointness**: $C_1 \sqcap C_2 \sqsubseteq \bot$ flags a contradiction whenever the same entity is asserted in both classes
- **Property axioms**: domain, range, transitivity ($R(x,y) \land R(y,z) \rightarrow R(x,z)$), and functional uniqueness ($R(x,y_1) \land R(x,y_2) \rightarrow y_1 = y_2$)

When new evidence defeats an earlier claim or a base fact is retracted via `ask_graph_retract`, truth maintenance propagates the revision to every dependent conclusion rather than leaving stale inferences behind.

### 3.2 Fuzzy type membership & soft conjunction

In messy real-world domains, an entity often has both crisp memberships ($\mu_C(e) = 1.0$) and graded candidate memberships ($\mu_C(e) \in (0, 1]$). Kompile maintains two invariants:

- **Upward monotonic inheritance**: If $C_1 \sqsubseteq C_2$, then $\mu_{C_2}(e) \ge \mu_{C_1}(e)$ — an entity's membership in a supertype is never weaker than its membership in any subtype.
- **Łukasiewicz conjunction**: Multi-condition queries combine truth degrees via:

$$T_{\L}(x, y) = \max(0,\; x + y - 1)$$

so conjunctive confidence degrades smoothly and never overstates certainty when multiple uncertain premises are chained together.

### 3.3 Probabilistic Soft Logic (PSL / HL-MRF)

Probabilistic Soft Logic relaxes Boolean ground atoms to continuous truth values $y_i \in [0, 1]$ and defines a **Hinge-Loss Markov Random Field** over ground logical rules $r \in \mathcal{R}$ with non-negative weights $w_r$:

$$P(Y \mid X) = \frac{1}{Z} \exp\!\left(-\sum_{r \in \mathcal{R}} w_r \cdot \phi_r(Y, X)^{p_r}\right)$$

where $p_r \in \{1, 2\}$ and the hinge-loss potential $\phi_r(Y, X) = \max(0,\; d_r(Y, X))$ measures the **distance to satisfaction** of rule $r$ under Łukasiewicz logic. For an implication $B_1 \land \dots \land B_m \rightarrow H$:

$$d_r(Y, X) = \max\!\left(0,\; \sum_{j=1}^{m} I(B_j) - (m - 1) - I(H)\right)$$

Because the negative log-density is convex, MAP inference finds the globally optimal assignment $Y^*$ via bounded optimization, optionally clamping observed or hypothetical `evidence` atoms. At the optimum, the KKT optimality conditions reveal each rule's **weight** $w_r$, **distance** $d_r$, **push direction** (`up` or `down`), and **weighted potential** — turning continuous optimization into an interpretable rule-by-rule trace.

### 3.4 Multi-Entity Bayesian Networks (MEBN) & structural Bayes

Where PSL models soft logical constraints globally, Bayesian networks model directed conditional dependencies:

$$P(X_1, \dots, X_n) = \prod_{i=1}^{n} P\!\left(X_i \mid \mathrm{Pa}(X_i)\right)$$

- **MEBN (`ask_graph_mebn`)** stores reusable probabilistic templates (fragments) parameterized by entity types. At query time, Kompile instantiates a situation-specific Bayesian network around the target anchor entity, conditions on any supplied `evidence`, and computes posterior distributions.
- **Structural Bayesian networks (`graph_bayes`)** support four query families directly from graph topology:
  - **Marginals**: posterior probability of target states given evidence
  - **MPE (Most Probable Explanation)**: joint state assignment maximizing $P(X \mid E)$
  - **Sensitivity analysis**: which upstream evidence variables most strongly shift the target posterior
  - **What-if interventions**: counterfactual probability shifts when clamping a variable to a hypothetical state

### 3.5 Subjective Logic opinions & multi-modality fusion

A single scalar probability (such as `0.50`) is ambiguous: it could mean *"we have zero evidence either way"* or *"ten reliable documents say yes and ten equally reliable documents say no."*

Kompile resolves this ambiguity using **Subjective Logic**. Every evidential assessment is represented as an opinion tuple:

$$\omega = (b,\; d,\; u,\; a), \qquad b + d + u = 1, \quad b, d, u, a \in [0, 1]$$

where:
- **$b$ (belief)**: positive evidence supporting the claim
- **$d$ (disbelief)**: counter-evidence refuting the claim
- **$u$ (uncertainty)**: vacuity — lack of sufficient evidence
- **$a$ (base rate)**: prior expectation in the absence of evidence

The scalar **projected probability** is:

$$P(\omega) = b + a \cdot u$$

When combining signals across independent reasoning modalities (for example, deductive rules, PSL, MEBN, graph embeddings, and textual retrieval), fusion preserves all four components. High uncertainty ($u \ge 0.6$) tells the agent to gather more evidence or abstain, whereas simultaneous belief and disbelief ($b \ge 0.3$ and $d \ge 0.3$) explicitly surfaces an active contradiction instead of averaging it away into a misleading neutral score.

### 3.6 Dialectical claim adjudication (QBAF / DF-QuAD)

For complex multi-source claims evaluated via `ask_graph_claim`, Kompile organizes evidence into a **Quantitative Bipolar Argumentation Framework (QBAF)**:
- Each supporting finding acts as a **`PRO`** argument with base strength $v_0 \in [0, 1]$.
- Each contradicting finding acts as a **`CON`** attacker with base strength $v_0 \in [0, 1]$.

Under **DF-QuAD (Discontinuity-Free Quantitative Argumentation Debate)** semantics, supporters and attackers aggregate separately into combined support $v_+$ and combined attack $v_-$ via the product aggregation $F(S) = 1 - \prod_{s \in S} (1 - v(s))$, and adjust the claim's base score $v_0$ smoothly:

$$\sigma(v_0, v_-, v_+) = \begin{cases} v_0 - v_0 \cdot |v_+ - v_-| & \text{if } v_- \ge v_+ \\ v_0 + (1 - v_0) \cdot |v_+ - v_-| & \text{if } v_+ > v_- \end{cases}$$

Every attacking item surfaces explicitly as a **`REBUTTAL`** step in the resulting reasoning trace so neither the agent nor the human reader can miss counter-evidence.

### 3.7 Quantitative formulas, counterfactual scenarios & goal-seeking

Numeric calculations and policy math should never be guessed by a language model. When executable formulas are attached to a knowledge graph, `graph_reasoning_query` evaluates them deterministically:
- **`MODELS`**: discover available formulas, inputs, and units
- **`CALCULATE`**: evaluate an exact formula from graph facts and return step-by-step calculation and unit-validation steps
- **`SCENARIO`**: override one or more inputs to compare baseline vs. counterfactual outcomes
- **`SOLVE_TARGET`**: run bounded constrained optimization to find the input value that achieves a target output measure

---

## 4. Three-valued verdicts, calibration & abstention

Every verification query resolves to an explicit **three-valued verdict**:

| Verdict | Meaning | Expected Agent Behavior |
|---|---|---|
| **`SUPPORTED`** | Grounded positive evidence and/or valid logical derivation establish the claim without defeating contradiction. | State the conclusion and cite the supporting provenance from the trace. |
| **`REFUTED`** | Explicit negative evidence, disjointness/uniqueness violation, or defeating counter-evidence contradicts the claim. | Reject the claim and cite the specific rebutting facts or violated constraints. |
| **`UNKNOWN`** | Required facts, paths, or rules are absent or epistemic uncertainty remains high ($u$ dominant). | Abstain rather than speculating, and report the exact missing-data gaps (`WHY_NOT` / gap questions). |

To prevent language models from misreading raw decimals, hybrid reasoning pairs numeric scores with **calibrated confidence anchors** and **prior-to-posterior deltas**, and explicitly flags **hard constraint violations** whenever observed evidence is in tension with a declared rule or ontology axiom.

---

## 5. Using hybrid reasoning from the harness

You do not need to author formal logic programs or probabilistic models manually to benefit from hybrid reasoning. From the CLI, Web Harness, Contextual Intelligence companion (`:8083`), or any connected external coding agent, the harness exposes the entire stack through MCP tools:

### Core MCP workflow

1. **Discover the graph vocabulary and capabilities**:
   - `knowledge_graph` (`action="list_predicates"`, `action="get_ontology"`, `action="ontology_conformance"`)
   - `graph_reasoning_query` (`operation="CAPABILITIES"`, `operation="SCHEMA"`, `operation="OVERVIEW"`)
2. **Verify and explain claims**:
   - `ask_graph_verify` (`atom="worksFor(Alice, Acme)"`) — crisp + ontological + evidential three-valued verification
   - `ask_graph_explain` (`atom="worksFor(Alice, Acme)"`) — full derivation tree
   - `ask_graph_explain_fused` (`target="worksFor(Alice, Acme)"`) — Subjective Logic $(b, d, u, a)$ breakdown across modalities
   - `graph_reason` (`target="..."`) — one-call verdict or entity dossier with evidence and trace
   - `graph_reasoning_query` (`operation="WHY"` / `operation="WHY_NOT"`) — explain why a relation holds, or what missing facts/paths would make it hold
3. **Adjudicate contested claims & query patterns**:
   - `ask_graph_claim` (`claim="..."`) — multi-signal dialectical adjudication with `PRO` support and `CON` rebuttals
   - `ask_graph_query` (`conjuncts=[...]`) — pattern matching with `?variable` bindings, subclass subsumption, and fuzzy conjunction
   - `ask_graph_synthesize` — multi-signal answer synthesis grounded in graph and corpus evidence
4. **Run probabilistic, counterfactual & quantitative analysis**:
   - `graph_psl` — Probabilistic Soft Logic MAP inference with optional evidence clamping
   - `ask_graph_mebn` — Multi-Entity Bayesian Network inference around an anchor entity
   - `graph_bayes` — structural Bayesian marginals, MPE, sensitivity, and what-if queries
   - `graph_reasoning_query` (`MODELS` / `CALCULATE` / `SCENARIO` / `SOLVE_TARGET`) — deterministic formulas, interventions, and goal-seeking
   - `graph_aggregate`, `graph_centrality`, `graph_forecast`, `graph_simulate`, `graph_embeddings`, `process_mining` — rollups, network structure, forecasting, simulation, link prediction, and process discovery
5. **Revise knowledge cleanly**:
   - `ask_graph_assert` / `ask_graph_retract` — assert new facts or retract outdated ones with automatic truth-maintenance revision

---

## Related pages

- **[Small Local Model → Knowledge Graph → Hybrid Reasoning Overview](../getting-started/small-model-local-reasoning.md)** — complete end-to-end guide pairing a small local model via `local-runtime` with crawling, `.kgraph`, hybrid reasoning, and decision support
- **[Reasoning Traces & Explainability](./reasoning-traces.md)** — unified proof trees, 11 step roles, PSL rule forces, gap analysis, and W3C PROV lineage
- **[Knowledge Graphs & Grounded Reasoning](./graphs-and-reasoning.md)** — five-step golden path, portable `.kgraph` bundles, deployment tiers, and benchmark highlights
- **[Ontologies, Type Schemas & Fuzzy Types](./ontologies-and-type-schemas.md)** — type schemas, OWL-RL axioms, crisp vs. fuzzy memberships, and conformance
- **[Graph & Grounded RAG Benchmarks](./graph-benchmarks.md)** — 118-suite evaluation results across 11 domains and mode selection playbook
- **[MCP Tool Reference](../mcp/tools.md)** — complete parameter reference for every graph and reasoning MCP tool

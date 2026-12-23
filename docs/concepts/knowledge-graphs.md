# Knowledge Graphs

> **Looking for the golden-path MCP tools, `.kgraph` bundles, and reasoning engines?** See **[Knowledge Graphs & Grounded Reasoning](./graphs-and-reasoning.md)** and **[Ontologies, Type Schemas & Fuzzy Types](./ontologies-and-type-schemas.md)** (for `GraphSchema`, `parentType` inheritance, `ontology.ttl`, `FuzzyTypeMembership`, and OWL-RL/FOL/PSL/MEBN parity).

Kompile builds knowledge graphs from ingested documents. Entities and
relationships are extracted by an LLM, deduplicated via entity resolution,
organized into communities, and stored in a graph database (JPA/matrix store
or Neo4j). The graph augments vector search results during RAG queries,
provides causal reasoning via Bayesian networks, and supports direct
exploration through algorithms, Cypher queries, and interactive browsing.

## Architecture

The graph subsystem spans five modules:

| Module | Responsibility |
|--------|---------------|
| `kompile-graph-algorithms` | Pure-Java graph algorithms (Louvain, PageRank, betweenness, etc.) |
| `kompile-graph-neo4j` | Neo4j-backed graph storage, Cypher query engine |
| `kompile-knowledge-graph` | Entity resolution, KG embeddings, maintenance, multi-agent extraction, I/O |
| `kompile-graph-change-tracking` | Mutation recording, temporal queries, WebSocket broadcast |
| `kompile-event-attribution` | Bayesian networks, MEBN, causal reasoning |

Plus graph extraction during crawls (`kompile-crawl-graph`) and server-side
MCP tools (`kompile-tool-graph`).

## Graph structure

### Node types

Nodes are typed entities with properties. The core schema:

| Node level | Description |
|------------|-------------|
| `SOURCE` | A crawled data source (URL, file path, connection) |
| `DOCUMENT` | A single ingested document |
| `SNIPPET` | A chunk of a document (linked via CONTAINS edge) |
| `TABLE` | An extracted table |
| Entity nodes | Extracted entities (Person, Organization, Technology, etc.) |

Each node has: `id`, `type`, `externalId`, `title`, `description`,
`metadata` (JSON), `confidence`, `createdAt`, `updatedAt`.

### Edge types

Edges connect nodes with typed, weighted, directed relationships:

| Field | Description |
|-------|-------------|
| `type` | Relationship type (MENTIONS, WORKS_FOR, DEPENDS_ON, etc.) |
| `weight` | Numeric weight (0.0-3.0) |
| `description` | Human-readable description |
| `confidence` | Extraction confidence score |
| `provenance` | How the edge was created (LLM, rule, manual) |

### Named graphs

Graphs can be organized in a hierarchy:

```bash
kompile graph create-graph --name="Q2 Research" --ontology-type=knowledge_graph
kompile graph create-graph --name="ML Papers" --parent-graph-id=<parent>
kompile graph move-graph --graph-id=<id> --new-parent-id=<target>
kompile graph list-graphs
kompile graph delete-graph --graph-id=<id>
```

Ontology types: `domain_ontology`, `taxonomy`, `knowledge_graph`.

### Entity mentions

`EntityMention` nodes link SNIPPET nodes to entity nodes, tracking where
each entity was found in the source text. This provides full provenance:

```bash
# Show where an entity was mentioned
kompile graph source-chunks <nodeId>
# Returns: source text chunks, confidence, source -> document chain
```

## Graph extraction

### How extraction works

During ingestion, each batch of chunks is sent to an LLM with a structured
prompt that asks it to identify entities and the relationships between them.
The LLM returns JSON with typed entities and relations, each with a
confidence score.

The extraction pipeline:

```
Chunks -> LLM extraction -> Validation -> Entity resolution
       -> Edge computation -> Graph persistence
```

### Extraction configuration

```bash
# Show current config
kompile graph config show

# Set extraction options (graph extraction is mandatory)
kompile graph config set --schema-mode=STRICT
kompile graph config set --model-provider=anthropic
kompile graph config set --model-name=claude-sonnet-4-20250514
kompile graph config set --temperature=0.0
kompile graph config set --max-tokens=4096
kompile graph config set --entity-types="Person,Organization,Technology"
kompile graph config set --relationship-types="WORKS_FOR,USES,DEPENDS_ON"
kompile graph config set --deduplication=true
kompile graph config set --similarity-threshold=0.85
kompile graph config set --neo4j-enabled=true
kompile graph config set --neo4j-uri=bolt://localhost:7687

# Reset tunable settings to defaults
kompile graph config reset

# View status
kompile graph config status

# List available schema modes, entity types, providers
kompile graph config schema-modes
kompile graph config entity-types
kompile graph config relationship-types
kompile graph config providers
```

### Schema modes

| Mode | Behavior |
|------|----------|
| `NONE` | No schema enforcement -- LLM extracts any types it finds |
| `LENIENT` | Schema-guided: the prompt includes the schema types, but novel types are allowed |
| `STRICT` | Only schema-defined types accepted; everything else is discarded |

### Schema presets

Presets are JSON files stored at `~/.kompile/config/schema-presets/` that
define entity types and relationship types for a domain. Built-in presets
are seeded from the classpath on first run.

```bash
# List presets
kompile graph config presets

# View a preset
kompile graph config preset-detail --id=technology

# Apply a preset (sets entity + relationship types)
kompile graph config apply-preset --id=technology
```

Custom presets are JSON files with `nodeTypes` (supporting `parentType` inheritance and typed `properties`), `relationshipTypes`, and optional endpoint `patterns` (such as `(Person)-[:WORKS_FOR]->(Organization)`). Presets compose with Kompile's 14 baseline entity types, travel inside portable `.kgraph` archives, and compile automatically to OWL-RL and MEBN axioms. See **[Ontologies, Type Schemas & Fuzzy Types](./ontologies-and-type-schemas.md)** for full details.

### Multi-agent extraction

Multiple extraction agents can work on the same text with different
strategies, then their results are merged:

```bash
kompile graph extract \
  --file=/path/to/document.pdf \
  --agents=2 \
  --strategy=HIGHEST_CONFIDENCE \
  --min-confidence=0.6 \
  --persist
```

| Merge strategy | Description |
|----------------|-------------|
| `UNION` | Keep all entities and relations from all agents |
| `INTERSECTION` | Keep only entities/relations found by all agents |
| `HIGHEST_CONFIDENCE` | For duplicate entities, keep the highest-confidence version |
| `FIRST_WINS` | First agent's output takes priority |

Extraction agent modes:

- **LLM extraction**: Uses an LLM to extract typed entities and relationships from prose and tables
- **Pattern extraction**: Uses deterministic pattern/rule matching for structured records

Local extraction (no server needed):

```bash
kompile graph extract --text="OpenAI released GPT-4 in March 2023" --local
```

Local extraction splits long inputs on paragraph boundaries (~4,000 characters) and uses your configured model automatically.

### Extraction builders

Builders are long-running extraction jobs that process a fact sheet's
documents:

```bash
# List available builders
kompile graph builder list

# Start an extraction job
kompile graph builder start \
  --fact-sheet-id=<id> \
  --builder=llm \
  --model-provider=anthropic \
  --auto-accept \
  --auto-accept-threshold=0.8

# Monitor jobs
kompile graph builder jobs
kompile graph builder status --job-id=<id>
kompile graph builder logs --job-id=<id> --verbose
kompile graph builder stats

# Cancel a job
kompile graph builder cancel --job-id=<id>

# List available storage backends
kompile graph builder storage-types
```

Extraction builders persist directly into the active project's portable `.kgraph` archive or connected workspace graph store.

### Extraction proposals

Extracted triples go through a proposal workflow before being committed:

```bash
# List pending proposals
kompile graph proposals list --status=PENDING

# Show proposal details
kompile graph proposals show <id>

# Accept or reject
kompile graph proposals accept <id>
kompile graph proposals reject <id>

# Bulk operations
kompile graph proposals bulk-accept --proposal-ids=id1,id2,id3
kompile graph proposals bulk-reject --proposal-ids=id1,id2,id3

# Manually create a triple
kompile graph proposals manual \
  --fact-sheet-id=<id> \
  --subject="OpenAI" \
  --subject-type=Organization \
  --predicate="CREATED" \
  --object="GPT-4" \
  --object-type=Technology
```

When `--auto-accept` is set with a confidence threshold, proposals above
the threshold are committed automatically.

## Entity resolution

Entity resolution deduplicates entities across documents and chunks. The
system provides two resolution engines:

### String-based resolution (default)

1. **Normalize**: lowercase, strip corporate suffixes (`Inc`, `Corp`, `Ltd`, `LLC`), collapse whitespace
2. **Similarity**: Levenshtein distance with threshold `0.85`
3. **Alias matching**: Check if one name is a known alias of another
4. **Merge**: Combine duplicate entities, preserving the highest-confidence attributes and fuzzy memberships
5. **Remap relations**: Update all edges pointing to merged entities

### Probabilistic resolution (MEBN-based)

For higher-accuracy deduplication over ambiguous records, Kompile builds a Multi-Entity Bayesian Network (MEBN) combining three evidence signals:

| Signal Fragment | Observes | Measures |
|-----------------|----------|----------|
| `NameSimilarity` | Entity names | String similarity |
| `PropertyOverlap` | Entity attributes/metadata | Shared attribute overlap |
| `TypeCompatibility` | Entity types | Taxonomic compatibility |

Exact probabilistic inference computes $P(\text{isSameEntity} = \text{TRUE} \mid \text{observed evidence})$, yielding a calibrated merge probability rather than a brittle binary threshold.

See **[Hybrid Reasoning](./hybrid-reasoning.md)** for the full probabilistic and neuro-symbolic mathematical framework.

## Graph algorithms

All core graph analytics run locally with zero external graph database required:

### Community detection (Louvain)

Detects communities of densely connected nodes using Louvain modularity
maximization:

```bash
# Detect communities
kompile graph communities

# With options
kompile graph communities \
  --algorithm=louvain \
  --fact-sheet-id=<id> \
  --summarize \
  --max-nodes-per-prompt=50
```

The algorithm treats edges as undirected, builds symmetric weighted
adjacency, and iterates up to 20 rounds (configurable). Returns community
IDs, modularity score, and grouped membership.

When `--summarize` is set, an LLM generates a natural-language summary of
each community (`CommunitySummarizer`). These summaries are used by Graph
RAG global search.

### Centrality and ranking

```bash
# PageRank
kompile graph algorithm --type=pagerank --limit=20

# Betweenness centrality
kompile graph algorithm --type=betweenness --limit=20

# Degree centrality
kompile graph algorithm --type=degree --limit=20
```

| Algorithm | What it measures |
|-----------|-----------------|
| PageRank | Overall importance based on link structure |
| Betweenness | How often a node lies on shortest paths between other nodes |
| Degree | Number of connections (in/out/total) |

### Similarity and components

```bash
# Jaccard similarity between nodes
kompile graph algorithm --type=jaccard --limit=20

# Weakly connected components
kompile graph algorithm --type=wcc
```

### Traversal and pathfinding

```bash
# BFS traversal from a node
kompile graph traverse --start-node=<id> --depth=3

# Shortest path (Dijkstra)
kompile graph path --from=<id> --to=<id> --weighted

# Node hierarchy
kompile graph hierarchy --node-id=<id> --depth=5 --format=tree
```

### Algorithmic parameters

All algorithms accept `--params` (JSON) and `--fact-sheet-id` for scoping:

```bash
kompile graph algorithm --type=pagerank \
  --params='{"dampingFactor": 0.85, "maxIterations": 100}' \
  --fact-sheet-id=<id>
```

## KG embeddings

Knowledge graph embeddings map entities and relationships into continuous
vector spaces, enabling link prediction and entity similarity:

### TransE

TransE (Bordes et al., 2013) models relationships as vector translations in embedding space. For a triple $(h, r, t)$: **$\mathbf{h} + \mathbf{r} \approx \mathbf{t}$**.

### RotatE

RotatE models relationships as rotations in complex embedding space. For a triple $(h, r, t)$: **$\mathbf{h} \circ \mathbf{r} \approx \mathbf{t}$** (element-wise complex multiplication), capturing symmetric, antisymmetric, inversion, and composition relation patterns.

### Training and querying via MCP

Embeddings train automatically during crawl learning with negative sampling and configurable dimensionality. Agents query trained models via `graph_embeddings` and `graph_reasoning_query` (`SIMILAR` / `RANK`) for:
- Entity similarity search
- Link prediction (predicting missing relationships)
- Anomaly detection (flagging implausible triples)

## Bayesian networks & causal reasoning

Kompile supports structural Bayesian inference, Multi-Entity Bayesian Networks (MEBN), and causal event attribution directly over the knowledge graph (see **[Hybrid Reasoning](./hybrid-reasoning.md)** for full equations and **[Reasoning Traces](./reasoning-traces.md)** for proof-tree inspection):

### Structural Bayesian networks (`graph_bayes`)

A directed acyclic graph (DAG) of random variables with conditional probability tables (including Noisy-OR parameterization for high-fan-in nodes) solved via exact Variable Elimination:

- **Marginals**: posterior state probabilities given observed evidence
- **MPE (Most Probable Explanation)**: joint variable assignment maximizing $P(X \mid E)$
- **Sensitivity analysis**: identifying which upstream variables most influence a target conclusion
- **What-if counterfactuals**: clamping variables to hypothetical states to observe downstream shifts
- **Markov blanket analysis**: identifying the minimal set of parents, children, and co-parents that shield a node from the rest of the graph

### Multi-Entity Bayesian Networks (`ask_graph_mebn`)

MEBN represents reusable probabilistic templates (MFrags) parameterized by entity types. At query time, Kompile instantiates a situation-specific Bayesian network around the target anchor entity, conditions on any supplied `evidence`, and computes calibrated posteriors.

### Causal event attribution (`graph_reason`)

Traces temporal causal chains across graph edges to attribute downstream events to candidate root causes, returning ranked causal chains with supporting evidence and inspectable reasoning traces.

## Graph change tracking & temporal snapshots

Every node and edge change in a managed workspace is recorded as a versioned mutation event, enabling:

- **Point-in-time queries** (`asOf` / `validAt` on `ask_graph_verify`): inspect what the graph asserted at an earlier date
- **Temporal diffs & audit trails**: compare graph states across two timestamps for compliance
- **Live browser updates**: real-time updates streamed into Contextual Intelligence (`:8083`)
- **Automated post-update pipelines**: trigger rule evaluation or summaries when graph facts change

## Graph maintenance

```bash
# Health check -- overall graph statistics and issues
kompile graph maintain health

# Prune low-confidence and orphaned nodes
kompile graph maintain prune \
  --fact-sheet-id=<id> \
  --confidence-threshold=0.3 \
  --dry-run

# Validate graph integrity
kompile graph maintain validate

# Relabel nodes by pattern
kompile graph maintain relabel \
  --from="ML" --to="Machine Learning" \
  --title-pattern="^ML$" \
  --dry-run

# List all node labels/types
kompile graph maintain labels

# Bulk delete by criteria
kompile graph maintain bulk-delete \
  --node-type=ENTITY \
  --entity-type=Person \
  --max-confidence=0.3 \
  --orphans-only \
  --dry-run

# Clean up edges
kompile graph maintain edge-cleanup \
  --min-weight=0.2 \
  --no-dangling \
  --no-duplicates \
  --dry-run

# Apply patch rules from a file
kompile graph maintain patch --rule-file=fixes.json --dry-run
```

### Automated maintenance

The `MaintenanceScheduler` runs periodic maintenance tasks:

| Task | What it does |
|------|-------------|
| TTL sweep | Remove nodes/edges past their time-to-live |
| Orphan pruning | Remove nodes with no edges |
| Confidence pruning | Remove low-confidence entities |
| Component pruning | Remove small disconnected components |
| Contradiction detection | Find conflicting facts in the graph |
| Provenance validation | Verify that source documents still exist |
| Snapshot management | Create periodic snapshots for rollback |

### Confidence decay

`ConfidenceDecayCalculator` reduces entity confidence scores over time.
Old, unverified entities gradually lose confidence and are eventually
pruned. Configured via `ConfidenceDecayPolicy`.

## Import and export

Kompile supports 9 graph formats:

| Format | Import | Export | Description |
|--------|--------|--------|-------------|
| JSON | yes | yes | Portable graph with nodes and edges |
| JSON-LD | yes | yes | Linked Data format |
| CSV | yes | yes | Separate files for nodes and edges |
| GraphML | -- | yes | XML graph format |
| Cypher | yes | yes | Neo4j Cypher statements |
| SVG | -- | yes | Vector graphics visualization |
| HTML | -- | yes | Interactive HTML visualization |
| Obsidian Vault | -- | yes | Obsidian-compatible Markdown files |
| Wiki | -- | yes | Wiki-formatted pages |

```bash
# Export
kompile graph export --format=json --output=graph.json
kompile graph export --format=graphml --output=graph.graphml --fact-sheet-id=<id>

# Import
kompile graph import graph.json --format=json
kompile graph import data.csv --format=csv --edges-file=edges.csv
kompile graph import dump.cypher --format=cypher --fact-sheet-id=<id>
```

### Graph merging

Local graph merge (CLI-side) using Levenshtein similarity with threshold
0.85 for entity deduplication:

```bash
kompile graph merge graph1.json graph2.json --output=merged.json
```

## Source weighting

Control how much weight each source gets in Graph RAG retrieval:

```bash
# List current weights
kompile graph weights list

# Set weight for a source (0.0-3.0)
kompile graph weights set --source-id=<id> --weight=1.5 --topic=technology

# Remove a weight override
kompile graph weights remove --source-id=<id>

# Preview how weights affect retrieval
kompile graph weights preview --query="machine learning" --max-results=10

# Provide feedback on retrieval quality
kompile graph weights feedback --source-id=<id> --helpful=true
```

## Graph RAG

Graph RAG augments standard vector search with knowledge graph context.
Three search modes:

### Local search

Embeds the query, finds the most relevant graph nodes by embedding
similarity, then expands their neighborhood:

1. Embed the query
2. Find similar nodes in the graph (vector similarity)
3. Expand to neighbors up to `hopDepth` (default 2, max `maxTraversalNodes` 50)
4. Format entity and relationship context
5. Send combined vector + graph context to the LLM

### Global search

Uses graph algorithms to identify the most important structures:

1. Run PageRank to find top-k important nodes
2. Find connected components
3. Retrieve community summaries (from Louvain detection)
4. Format an overview with entity/relationship/component counts
5. Send to the LLM for synthesis

### Hybrid search

Combines local neighborhood context with vector similarity:

```
score = vectorWeight * searchScore + (1 - vectorWeight) * (1 / hopDistance)
```

Default `vectorWeight=0.5`.

### Three Graph RAG backends

| Backend | Condition | Features |
|---------|-----------|----------|
| Built-in graph store | Default (no external deps) | Portable `.kgraph`, PageRank, communities, embedding similarity |
| Neo4j | Optional external graph DB | Cypher queries and large shared team graphs |

Agents run Graph RAG directly via the `graph_search` MCP tool:

```json
{
  "tool": "graph_search",
  "arguments": {
    "query": "How does X relate to Y?",
    "search_type": "LOCAL",
    "hop_depth": 2
  }
}
```

### Graph RAG result structure

A Graph RAG result includes:
- Matched entities with types, descriptions, confidence
- Relationships between matched entities
- Community summaries (if communities are enabled)
- Source chunks that mention the matched entities
- Combined context sent to the LLM

## Cypher queries

Direct Cypher queries against the Neo4j backend:

```bash
# Run a query
kompile graph query "MATCH (n:Person)-[r]->(m) RETURN n, r, m LIMIT 10"

# From a file
kompile graph query @complex-query.cypher

# With parameters
kompile graph query "MATCH (n {name: \$name}) RETURN n" --params='{"name": "OpenAI"}'

# Read-only mode (safer)
kompile graph query "MATCH (n) RETURN count(n)" --read-only

# Interactive REPL
kompile graph shell
```

The Cypher shell supports meta-commands: `:help`, `:history`, `:params`,
`:source` (load file), `:sysinfo`, `:exit`.

## Interactive browsing

```bash
# Browse interactively -- shows root SOURCE nodes, navigate through connections
kompile graph browse --start-node=<id>

# Generate a report
kompile graph report --output=GRAPH_REPORT.md --type=summary
kompile graph report --type=communities
kompile graph report --type=entities --fact-sheet-id=<id>
```

## Graph linking

Link source documents to graph concepts:

```bash
# Link sources to concepts by similarity
kompile graph link-sources --fact-sheet-id=<id> --mode=concepts

# Link by embedding similarity
kompile graph link-sources --mode=similarity

# Both
kompile graph link-sources --mode=all

# Show connectivity stats
kompile graph link-sources --connectivity
kompile graph link-sources --isolated
kompile graph link-sources --most-connected --limit=20
```

## Complete CLI reference

| Command | Description |
|---------|-------------|
| `graph stats` | Graph statistics |
| `graph search` | Search nodes by query |
| `graph add-node` | Add a node |
| `graph get-node` | Get node details |
| `graph delete-node` | Delete a node |
| `graph list-nodes` | List nodes by type |
| `graph add-edge` | Add an edge |
| `graph delete-edge` | Delete an edge |
| `graph traverse` | BFS traversal from a node |
| `graph path` | Shortest path between nodes |
| `graph algorithm` | Run graph algorithms |
| `graph communities` | Community detection |
| `graph browse` | Interactive graph browsing |
| `graph shell` | Interactive Cypher REPL |
| `graph query` | Run Cypher queries |
| `graph hierarchy` | Show node hierarchy |
| `graph source-chunks` | Show entity provenance |
| `graph create-graph` | Create a named graph |
| `graph delete-graph` | Delete a named graph |
| `graph list-graphs` | List named graphs |
| `graph move-graph` | Move a graph in the hierarchy |
| `graph import` | Import graph data |
| `graph export` | Export graph data |
| `graph merge` | Merge multiple graph files |
| `graph extract` | Multi-agent extraction |
| `graph build` | Build graph from a fact sheet |
| `graph config` | Extraction configuration |
| `graph builder` | Manage extraction builders/jobs |
| `graph proposals` | Review extraction proposals |
| `graph weights` | Source weighting for retrieval |
| `graph link-sources` | Link sources to concepts |
| `graph maintain` | Graph maintenance operations |
| `graph report` | Generate graph reports |

## MCP tools

The graph is exposed to AI agents through MCP tools:

| Tool | Description |
|------|-------------|
| `knowledge_graph` | Full CRUD, algorithms, traversal, extraction, building |
| `graph_search` | Search nodes and edges |
| `graph_traversal` | Traverse the graph |
| `graph_algorithms` | Run algorithms (PageRank, etc.) |
| `graph_community` | Community detection and summarization |
| `graph_mutation` | Create/update/delete nodes and edges |
| `graph_label` | Manage node labels |
| `named_graph` | Named graph operations |

## Related concepts

- **[Crawl Jobs](crawl-jobs.md)** — how graph extraction is triggered
  during crawls, including `--graph`, `--graph-schema-mode`, schema
  presets, and the full extraction configuration
- **[Information Retrieval](information-retrieval.md)** — how Graph RAG
  adds entity and community context to vector search results during queries
- **[Fact Sheets](fact-sheets.md)** — how `graph build --fact-sheet-id`
  builds graphs from scoped documents, and how fact sheet scoping affects
  graph queries
- **[Agents](agents.md)** — how agents access the graph through MCP tools
  (`knowledge_graph`, `graph_search`, `graph_traversal`, etc.)
- **[Ingestion Pipeline](ingestion-pipeline.md)** — the GRAPH_EXTRACTION
  and ENTITY_RESOLUTION phases in the pipeline

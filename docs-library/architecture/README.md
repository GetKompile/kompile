# Architecture & Development

> [!NOTE]
> **Library Development** — This page is part of Kompile's separate **Library Development** site (SDKs, embedding, extensions, and codebase internals). End users running the Kompile harness do not need anything on this page.


This section covers how Kompile's processes, persona boundaries, extension composition, release distributions, and distributed crawl clusters are designed — followed by contributor guides for building Kompile from source.

## In this section

| Group | Pages | What it covers |
|---|---|---|
| **System Architecture** | **Architecture Overview** *(this page)* · **[App Interop Framework](./app-interop-framework.md)** · **[App Persona Boundary](./app-persona-boundary.md)** · **[CLI Extension Composition](./cli-extensions.md)** · **[Release Distributions](./release-distribution-unification.md)** · **[Distributed Crawl Cluster](./distributed-crawl-cluster.md)** · **[Distributed Crawl Hardening](./distributed-crawl-hardening.md)** | Harness-first chat + companion interop (`/api/interop`, `AppInteropRegistry`, `HarnessMcpClient`), process boundaries (`kompile-server`, `kompile-chat`, `kompile-crawl-manager`, `kompile-contextual-intelligence`, `kompile-coding-tools`, `kompile-model-staging`, `kompile-pipeline-serving`), extension loading, distribution packaging, and cluster crawls |
| **Building & Contributing** | **[Development Guide](/development/)** · **[Build Your Own Dist](/development/build-your-own-dist)** · **[kompile-cli](/development/kompile-cli/)** · **[kompile-app](/development/kompile-app/)** · **[kompile-pipelines](/development/kompile-pipelines/)** · **[Anserini](/development/anserini/)** · **[tokenizers-rust](/development/tokenizers-rust/)** · **[Model Importers](/development/model-importers/)** | Compiling from source, GraalVM native images, custom distribution builds, and per-module internals |

## System overview

Kompile separates the **standalone developer harness** (`kompile` CLI + slim `:8081` Web Harness + optional `local-runtime`) from **modular standalone companion apps** (`contextual-intelligence :8083`, `coding-tools :8084`, `crawl-manager :8082`, `model-staging :8090`, `pipeline-serving`) and the full **distributed collaboration server platform** (`kompile-app` including `:8080` admin). All web surfaces discover, deep-link, invoke MCP tools, and launch one another symmetrically via the **[Kompile App Interop Framework](./app-interop-framework.md)** (`/api/interop`, `AppInteropRegistry`, `HarnessMcpClient`). Individual workflows only need the slim harness; add individual companions with `kompile install <component>` or deploy the full `kompile-app` stack for teams and clusters.

```
  ┌────────────────────────────────────────────────────────────────────────────┐
  │  Standalone Harness: kompile (CLI & Slim Web Harness :8081)                │
  │  - Persistent chat ledgers, memory, code index/graph, audit trails         │
  │  - Agnostic Slim Web UI (kompile chat --web), MCP stdio/daemon, ACP v1     │
  │  - Enforcer, Judge, Subagents, Extensions, Spins, TLS Peer Sync            │
  │  - Auto-detects :8083 Contextual Intelligence & :8082 Crawl Manager        │
  │  - Optional local-runtime overlay: local RAG, .kgraph, local LLMs/OCR      │
  └───────────────────────────────────┬────────────────────────────────────────┘
                                      │  (opt-in standalone companions or full stack)
          ┌───────────────────────────┴───────────────────────────┐
          ▼                                                       ▼
  ┌───────────────────────────────────────────────┐   ┌───────────────────────────┐
  │  kompile-app (4 isolated personas)            │   │  Model & Pipeline Workers │
  │  • kompile-server                 (:8080 adm) │◄─►│  • kompile-model-staging  │
  │  • kompile-chat                   (:8081 ui)  │   │    (:8090 download/conv/  │
  │  • kompile-crawl-manager          (:8082 crl) │   │     LoRA/PEFT/hot-reload) │
  │  • kompile-contextual-intelligence(:8083 ci)  │   │  • kompile-pipeline-      │
  │                                               │   │    serving (isolated runs)│
  │  Shared DBs (pgvector/Chroma/Vespa/Neo4j),    │   └───────────────────────────┘
  │  distributed crawl clusters, shared :8096     │
  │  graph-matrix authority, OWL RL & reasoning   │
  └───────────────────────┬───────────────────────┘
                          │ subprocess (--subprocess=TYPE)
                ┌─────────┴──────────┐
                ▼                    ▼
         ┌─────────────┐     ┌─────────────────────┐
         │ ingest      │     │ vector / graph      │
         │ (load+chunk)│     │ (:8094 / :8096)     │
         └─────────────┘     └─────────────────────┘
```

### Harness vs. Standalone Companions vs. `kompile-app`

**`kompile` (Standalone CLI & Slim Web Harness)** is complete on its own. It owns local persistence (conversation ledgers, persistent memory, code index & code graph, credentials, enforcer/judge configs, audit trails), hosts an agnostic browser workspace (`kompile chat --web` on `:8081`), serves MCP tools (`mcp-stdio` / `kompile serve`), syncs with peers (`kompile peer`), and — with the optional `local-runtime` overlay — runs single-machine document crawling, hybrid RAG, `.kgraph` reasoning, and local LLM serving without any server processes.

**`kompile-app` (4 Isolated Persona Processes)** splits the server surface into four classpath-isolated Spring Boot + Angular processes (see [App Persona Boundary](./app-persona-boundary.md)), several of which can also be installed individually onto `cli-harness` via **[Modular Companion Apps](../getting-started/companion-modules.md)**:
- **`kompile-app-main` (`:8080`, `bin/kompile-server`)** — Admin console, KClaw browser agent hub, inbound team messaging channels (Slack, Telegram, Discord, WhatsApp, email), A2A endpoints, and cluster/GPU/subprocess operations.
- **`kompile-app-chat` (`:8081`, `bin/kompile-chat`)** — End-user multi-user RAG chat over shared team knowledge bases (with the slim `kompile-chat-harness` shipping by default in `cli-harness`).
- **`kompile-app-crawl-manager` (`:8082`, `bin/kompile-crawl-manager`)** — Standalone companion or server persona for scheduled Quartz crawls, distributed multi-node crawl clusters with worker heartbeats and failover ([Distributed Crawl Cluster](./distributed-crawl-cluster.md)), enterprise cloud-source OAuth connectors, index management, and owning the shared `:8096` graph-matrix authority.
- **`kompile-app-contextual-intelligence` (`:8083`, `bin/kompile-contextual-intelligence`)** — Standalone backend-agnostic companion or server persona for Graph Explorer, Fact Sheets, GraphRAG QA (`/ask`), Ontologies & OWL RL entailment traces, Entity Extraction Controls, PSL/MEBN/FOL reasoning, and simulation. Automatically attaches to `:8082`'s live `:8096` graph-matrix authority when both target the same canonical `dataDir` and `indexPath`, and automatically loads `local-runtime` on `-Dloader.path` when installed.

**`kompile-model-staging` (`:8090`) & `kompile-pipeline-serving`** can likewise be installed independently (`kompile install model-staging`, `kompile install pipeline-serving`) or alongside `kompile-app`. Model Staging handles downloading/converting models (`ONNX`/`GGUF`/`TF` → `.sdz`), LoRA/PEFT training, `.karch` archives, OpenAI-compatible serving, and hot-reload callbacks; Pipeline Serving executes isolated request-scoped `UnifiedPipelineDefinition` chains. For single-machine local models without a server, use `kompile local-models` with `local-runtime` instead.

## Data flow

### Indexing

```
Your documents
  |
  [Crawl] -> [Load] -> [Preprocess] -> [Route]
                                          |
                         +----------------+----------------+
                         |                                 |
                    [Text pipeline]                  [VLM pipeline]
                         |                                 |
                     [Chunk]                           [OCR]
                         |                                 |
                         +----------------+----------------+
                                          |
                                   [Graph extract]  (optional)
                                          |
                                   [Entity resolve] (optional)
                                          |
                                      [Embed]
                                          |
                                      [Index]
                                          |
                               +----------+----------+
                               |                     |
                        Vector store          Knowledge graph
```

See [Crawl Jobs](../concepts/crawl-jobs.md) and
[Ingestion Pipeline](../concepts/ingestion-pipeline.md) for details.

### Querying

```
User question
  |
  [Query transform]  (optional: HyDE, multi-query, step-back)
  |
  [Embed query]
  |
  +---[Vector search]---+---[BM25 search]---+---[Graph RAG]---+
  |                     |                   |                  |
  +---------------------+-------------------+------------------+
  |
  [Merge + dedup + rerank]
  |
  [Assemble context]  (+ fact sheet facts)
  |
  [LLM generation]
  |
  Response with source attribution
```

See [Information Retrieval](../concepts/information-retrieval.md) for the
full retrieval architecture.

## Subprocess model

Compute-heavy work runs as isolated subprocesses — the same binary
re-launched with `--subprocess=TYPE`. This provides:

- **Memory isolation**: A subprocess OOM doesn't crash the web server
- **Responsiveness**: The web server stays fast while embedding runs
- **Resource control**: Each subprocess has its own heap size and timeout

| Subprocess type | What it does |
|----------------|-------------|
| `ingest` | Load and chunk documents |
| `vector-population` | Embed chunks and write to vector store |
| `embedding` | Standalone embedding computation |
| `model-init` | Model download and initialization |
| `pipeline-serving` | Reusable stdio runtime for all model-backed pipeline steps, including VLM/OCR |
| `training` | Model training jobs |

Subprocesses are launched with `--subprocess=TYPE`. Configuration lives in
`subprocess-ingest-config.json`. The web server monitors subprocess health
via RSS tracking.

**Model-staging** is a separate orchestrator that uses `nd4j-native` only
(CPU). It never loads CUDA itself — it launches subprocesses with CUDA
backends for GPU work. This separation prevents GPU memory conflicts.

## Plugin architecture

The server's behavior changes based on which modules are on the classpath:

```java
@Component
@ConditionalOnProperty(name = "kompile.vectorstore.type", havingValue = "pgvector")
public class PgVectorStoreImpl implements VectorStore { ... }
```

Every major component (embeddings, vector stores, LLMs, loaders, chunkers,
graph backends) is an interface with pluggable implementations. Spring
Boot's conditional bean loading activates only the implementations that
match your configuration.

This means:
- The full binary contains all modules, but only configured ones are active
- Custom builds (`kompile build app`) can exclude unused modules entirely
- Swapping a component (e.g., Anserini -> pgvector) is a config change,
  not a code change

## Configuration flow

All runtime configuration lives in JSON files at `~/.kompile/config/`:

```
CLI wizards  ---+
                +--->  ~/.kompile/config/*.json  --->  Server reads on
Web UI       ---+                                     startup (and reloads
REST API     ---+                                     on change)
```

Spring properties (`application.properties`) exist only for bootstrap
defaults — port numbers, paths, which providers are enabled/disabled. The
JSON config files always take precedence at runtime. This is intentional:
config should be manageable through the UI and CLI, not buried in properties
files.

See [Configuration](/configuration/) for the full config
reference.

## Native image compilation

GraalVM native image compilation produces a single binary with no JVM
dependency. Class initialization is split:

- **Build-time**: Logging (SLF4J, Logback), static configs, Picocli
  command metadata
- **Run-time**: ND4J, JNI (JavaCPP, Bytedeco), JGit, Netty Epoll,
  dynamic proxy generation

Platform-specific native libraries are included/excluded via Maven
profiles that auto-detect the build platform. The `kompile build dist`
command builds all three binaries (CLI, server, model-staging) into a
distribution tarball.

## Key design decisions

**Why subprocess isolation instead of thread pools?** Native memory (ND4J,
CUDA) is hard to reclaim once allocated. Subprocess isolation guarantees
cleanup — when the subprocess exits, the OS reclaims all memory. Thread-pool
approaches risk native memory leaks and GPU memory fragmentation.

**Why JSON config instead of Spring properties?** Properties files are
developer-facing. JSON config files can be read and written by the web UI,
CLI wizards, and the REST API. The same config is editable through three
interfaces. Properties files would require server restarts; JSON files
are hot-reloaded.

**Why separate model-staging?** Model operations (download, convert,
train) need CPU-only orchestration with GPU work delegated to subprocesses.
If the server loaded models directly, a model conversion OOM could crash
the web UI. Separation also enables hot-reload: staging promotes a model
and sends an HTTP callback to the server, which loads the new model
without restarting.

**Why a single binary for subprocesses?** Instead of separate binaries for
ingestion, embedding, and indexing, one binary handles all subprocess types
via `--subprocess=TYPE`. This simplifies deployment (one binary per
component), ensures version consistency (subprocess always matches server),
and works naturally with native image compilation.

## Related pages

- **[How It All Fits Together](/concepts/)** — the big picture
  from a user's perspective
- **[Getting Started](/getting-started/)** — practical
  walkthroughs for common scenarios
- **[Configuration](/configuration/)** — the JSON config system
- **[Crawl Jobs](../concepts/crawl-jobs.md)** — the ingestion system
  in detail
- **[Distributed Crawl Cluster](distributed-crawl-cluster.md)** — running
  crawls across HTTP-connected CrawlWorker peers with GPU→CPU→remote failover
- **[Knowledge Graphs](../concepts/knowledge-graphs.md)** — the graph
  system including Bayesian networks
- **[Information Retrieval](../concepts/information-retrieval.md)** — the
  query pipeline

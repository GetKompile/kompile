# Start Here: Quick Start

Kompile starts as a single, zero-flag native CLI (`cli-harness`) with interactive setup wizards — no Java runtime, GPU drivers, or background servers required to begin. From there, you can stay purely in the CLI/Web coding harness, connect external agents over MCP, or expand into local models, document crawling, and knowledge graphs.

## Fastest path: first 3 minutes

```bash
# 1. Install the slim native CLI harness (macOS / Linux)
curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash

# 2. Launch interactive onboarding or jump straight into chat (opens the setup wizard on first run)
kompile onboard          # Detect/install harnesses, sign in, import chats, pair peers
kompile chat             # Terminal coding harness (or `kompile chat --web` for the browser UI)
```

*(On Windows PowerShell, install with `irm https://raw.githubusercontent.com/GetKompile/kompile/main/install.ps1 | iex` — see **[Installation & Updates](./installation.md)** for channels, mirrors, and full platform installs.)*

## In this section (recommended reading order)

| Order | Page | What you'll learn |
|---|---|---|
| **1** | **[Installation & Updates](./installation.md)** | Slim `cli-harness` vs. `local-runtime` vs. `full`, release channels (`prerelease`/`stable`), and self-updates |
| **2** | **[How a Session Works](./how-it-works.md)** | What a real session looks like: auth & model → chat or resume → how a standard agent turn runs |
| **3** | **[CLI vs. Web Harness](./cli-vs-web.md)** | Side-by-side comparison of terminal `kompile chat` and browser `kompile chat --web` |
| **4** | **[Standard Daily Workflow](./daily-workflow.md)** | Project init, quota/cost visibility, creating skills, staging with `draft`, and controlling subagents |
| **5** | **[Projects](./projects.md)** | How `<project>/.kompile/`, `.mcp.json`, and `kompile.project.json` scope settings per repository |

## Choose your next path

- **Already use Codex, Claude, Antigravity (`agy`), Copilot, OpenCode, OpenRouter, Fireworks, or Together?** Jump to **[Quickstarts by Audience](./quickstarts.md)**.
- **Want guided step-by-step builds (remote sign-in, customizing guardrails with an agent, peers, Spins, Extensions)?** Go to **[Hands-On Walkthroughs](./walkthroughs.md)**.
- **Want local embeddings, document RAG, knowledge graphs, or a generated server app?** Follow the four platform scenarios below.

---

## Local RAG & Knowledge Graphs (just `local-runtime`, no server needed)

If you want to ingest PDFs, Office docs, Markdown, or cloud connectors and run hybrid semantic + lexical RAG or `.kgraph` reasoning on your own machine, **you only need the `local-runtime` overlay** — no `kompile-app` server processes required:

```bash
# 1. Overlay local-runtime (bundles kompile-embedding-anserini / Anserini, 18+ loaders, and .kgraph reasoning)
kompile install local-runtime

# 2. Start chatting or expose MCP tools in your project folder
cd /path/to/your/project
kompile chat                 # or `kompile chat --web` / `kompile mcp-stdio`
```

Inside chat (or from any MCP agent connected to `kompile mcp-stdio`), tools like `crawl_documents`, `crawl_source`, `rag_search`, `knowledge_search`, and `ask_graph_verify` run directly against your project-local `<project>/data/crawls/` store using Anserini dense SameDiff embeddings + lexical search + `.kgraph` evidence — automatically persisted across sessions.

---

## Platform Scenarios (`kompile-app` Distributed Server & Custom Apps)

> [!NOTE]
> **You do NOT need `kompile-app` for persistent state, a web UI, or single-machine RAG/search.**
> The standalone CLI harness (`kompile chat` / `kompile chat --web` / `kompile mcp-stdio`) already persists conversation ledgers, memory, code indices, credentials, audit logs, and configs locally — and **`local-runtime`** (which ships with `kompile-embedding-anserini` / Anserini search and 18+ loaders) handles local RAG, crawling, `.kgraph` reasoning, and local models on one machine.
>
> Reach for **`kompile-app`** (Scenarios 1–4 below) when you need **larger distributed systems and team collaboration**: multiple users or remote agents sharing external vector/graph stores (`pgvector`, Chroma, Vespa, Neo4j), scheduled or clustered multi-node crawls, server-side query transformers/rerankers, inbound team messaging channels (Slack, Telegram, Discord, WhatsApp, email), HTTP/SSE APIs, or a custom deployable Spring Boot RAG service.

## Scenario 1: Shared team document search (`kompile-app`)

You want a persistent multi-user search and chat service over a shared folder or enterprise connectors (Confluence, Jira, Slack, Drive, S3, SQL):

```bash
# 1. Create a project
kompile project init --name my-docs

# 2. Start the project services
kompile project open .
# Starts admin (:8080), chat (:8081), crawl manager (:8082), and model staging (:8090).
# The setup wizard opens at http://localhost:8080.

# 3. Walk through the setup wizard
#    It confirms model-staging is running, picks an embedding model,
#    and verifies search works.

# 4. Ingest your documents
kompile crawl start /path/to/your/documents/

# 5. Chat against the shared team instance
kompile chat --url=http://localhost:8081
```

Working solo on one machine? Skip `kompile-app` entirely — run `kompile chat` (or `kompile chat --web` for the local browser UI), and overlay `kompile install local-runtime` if you also want local document crawling, hybrid RAG, and `.kgraph` reasoning via the harness and `kompile mcp-stdio`.

**When to use `kompile-app` (the server stack):** Multiple users or remote hosts share the same knowledge base, fact sheets, and chat portal; you need distributed/scheduled crawl clusters (`kompile-app-crawl-manager`), external vector/graph DBs (`pgvector`, Chroma, Vespa, Neo4j), inbound team channels (Slack/Telegram/Discord/WhatsApp/email), or shared REST / SSE MCP APIs.

**When to stay on the standalone harness (`cli-harness` + optional `local-runtime`):** Individual or paired-peer coding workflows, persistent conversations/memory/code-index, the local browser UI (`kompile chat --web`), local MCP tooling (`kompile mcp-stdio` / `kompile serve`), or single-machine local RAG, knowledge graphs, and model serving.

## Scenario 2: Give your AI agent access to your knowledge base

You use Claude Code, Codex, or another MCP-compatible agent and you want
it to search your indexed documents while it works.

```bash
# 1. Create a project and start the server (as above)
kompile project init --name my-project
kompile project open .

# 2. Ingest your documents
kompile crawl start /path/to/docs/

# 3. That's it. `project open` already wrote .mcp.json:
cat .mcp.json
```

`.mcp.json` tells your agent how to connect to Kompile's tools. Most
agents auto-discover it. The file contains two entries:

```json
{
  "mcpServers": {
    "kompile": {
      "command": "kompile",
      "args": ["mcp-stdio", "--work-dir", "/path/to/project"]
    },
    "kompile-app": {
      "url": "http://localhost:8080/mcp/sse",
      "transport": "sse"
    }
  }
}
```

- **`kompile` (stdio)**: Runs locally with no server. Provides file I/O, search, LSP, local code index/graph, persistent memory, delegation — and with `local-runtime`, project-local document crawling, RAG search, and `.kgraph` reasoning.
- **`kompile-app` (SSE)**: Connects the agent to a shared `kompile-app` deployment so multiple users and remote agents can query shared team indices, external vector/graph stores, and collaborative fact sheets.

You can use both simultaneously — local coding/memory tools over stdio alongside shared team knowledge over SSE.

**Tool profiles** control how many tools the agent sees:

| Profile | Tools | Good for |
|---------|-------|----------|
| `minimal` | 5 | Simple file navigation |
| `explore` | 10 | Read-only code exploration |
| `core` | 15 | Standard development work |
| `full` | ~44 | Everything: RAG, graphs, delegation, workflows |

```bash
kompile mcp-stdio --profile=core    # Limit exposed tools
```

**Or use passthrough mode** to wrap the agent with Kompile's tools
directly:

```bash
kompile chat --agent=claude-code --rag --role=architect
```

This launches Claude Code with Kompile's MCP tools injected, a system
prompt, and session persistence. The agent can search your documents,
query the knowledge graph, and use semantic memory — all transparently.

See [MCP Integration](/mcp/) for the full tool catalog and
[Agents](../concepts/agents.md) for all agent modes.

## Scenario 3: Build a knowledge graph from your data

You want more than vector search — you want to understand how entities in
your documents relate to each other.

```bash
# 1. Set up a project with the server running (as in Scenario 1)

# 2. Crawl with graph extraction enabled
kompile crawl start /path/to/docs/ \
  --graph \
  --graph-model-provider=anthropic \
  --graph-schema-mode=LENIENT

# 3. Watch it work
kompile crawl status --watch
```

This does everything Scenario 1 does (chunk, embed, index) plus:
- An LLM reads each batch of chunks and extracts entities (people,
  organizations, technologies, concepts) and the relationships between them
- Entity resolution deduplicates across documents ("OpenAI" and "Open AI"
  become one node)
- The graph is stored and made available for Graph RAG queries

**When do you need a knowledge graph?**

When your questions are about *relationships* rather than *content*:
- "How does team X relate to project Y?"
- "What technologies does department Z use?"
- "Show me the dependency chain from A to B"

Vector search finds relevant text chunks. Graph RAG finds relevant text
chunks *and* tells you how the entities in those chunks connect to each
other. The LLM gets both the text and the relationship context.

**Schema modes** control extraction quality vs. flexibility:

| Mode | Trade-off |
|------|-----------|
| `NONE` | Maximum recall — the LLM extracts whatever it finds. Noisy. |
| `LENIENT` | Guided — the LLM sees your schema but can create new types. Good default. |
| `STRICT` | Maximum precision — only your defined types are accepted. Clean but may miss things. |

**Schema presets** give you ready-made type sets for common domains. Use
`kompile graph config presets` to list them, or define your own.

After the crawl finishes, you can explore the graph:

```bash
kompile graph stats                           # Overview
kompile graph search "machine learning"       # Find entities
kompile graph traverse --start-node=<id>      # Explore neighborhoods
kompile graph communities --summarize         # Detect and summarize clusters
kompile graph shell                           # Interactive Cypher REPL
kompile graph browse                          # Interactive TUI browser
```

See [Knowledge Graphs](../concepts/knowledge-graphs.md) for the full
graph system including Bayesian networks, KG embeddings, and graph
algorithms.

## Scenario 4: Build a custom application

You want to generate a self-contained RAG application tailored to your
needs — maybe for deployment, maybe for a specific use case.

```bash
# Interactive wizard
kompile build app --wizard

# Or from a preset
kompile build app --configName=myapp --preset=hosted-llm-rag
```

This generates a complete Maven project at
`kompile-rag-builds/myapp/project/` with exactly the modules you selected.

**Choosing a preset:**

| If you want... | Use this preset | What you get |
|----------------|----------------|-------------|
| Quick start with a hosted LLM | `hosted-llm-rag` | OpenAI LLM + local embeddings + PDF loader |
| AI agents that know your code | `cli-agent-rag` | Claude/Codex passthrough + local embeddings + file tools |
| Fully local, no API keys | `samediff-rag` | Local SameDiff embeddings + local LLM, nothing external |
| Small self-contained app | `lite` | Chat + RAG + Graph RAG in a minimal footprint |
| Everything | `full` | All modules — LLMs, embeddings, vector stores, OCR, graphs, training |
| Inference pipelines only | `pipeline` | Pipeline executor with SameDiff, ONNX, Python steps |
| Minimal hosted setup | `minimal` | OpenAI embeddings + OpenAI LLM + Anserini vector store |

After generating, the project has `start-all.sh` and `stop-all.sh` scripts. The start script
launches model staging, optional model serving, the admin console, chat, and the crawl manager;
or you can build a native image:

```bash
cd kompile-rag-builds/myapp/project/
./scripts/start-all.sh              # Start everything

# Or compile to a native binary
mvn clean package -DskipTests -Pnative
```

See [Build Applications](../cli/build-app.md) for full build options.

---

## What happens under the hood

When you ingest documents and then query them, here's the full flow:

### Ingestion

```
Your documents
  |
  v
[Crawl] Discover documents at source (files, web, email, cloud)
  |
  v
[Load] Parse each document using the appropriate loader
       (PDF, Office, email, audio, HTML, etc.)
  |
  v
[Preprocess] Language detection, PII redaction, boilerplate removal,
             deduplication (optional, configurable)
  |
  v
[Route] Classify content and route to the right pipeline
        (text, VLM for image-heavy PDFs, table-aware, code)
  |
  v
[Chunk] Split into chunks using the configured strategy
        (recursive, sentence, markdown, table-aware)
  |
  v
[Extract] (if graph enabled) LLM extracts entities + relationships
  |         from each batch of chunks
  v
[Resolve] (if graph enabled) Deduplicate entities across documents
  |         using string similarity + embedding similarity
  |
  v
[Embed] Convert each chunk to a vector using the embedding model
        (adaptive batch sizes based on available memory)
  |
  v
[Index] Write embeddings + text + metadata to the vector store
        (Lucene HNSW, pgvector, Chroma, or Vespa)
```

Each compute-heavy step runs as an isolated subprocess — the same binary
re-launched with `--subprocess=TYPE`. This keeps the web server responsive
and provides memory isolation.

See [Crawl Jobs](../concepts/crawl-jobs.md) and
[Ingestion Pipeline](../concepts/ingestion-pipeline.md) for full details.

### Query

```
Your question
  |
  v
[Transform] Optionally rewrite the query (HyDE, multi-query, step-back)
  |
  v
[Embed] Convert to a vector using the same embedding model
  |
  v
[Search] Vector similarity search (dense) + BM25 keyword search
  |         run in parallel, results merged
  |
  v
[Rerank] (optional) Re-score results using RM3, cross-encoder, MMR, etc.
  |
  v
[Graph RAG] (if enabled) Find matching graph entities, expand
  |           neighborhoods, add community summaries
  |
  v
[Assemble] Combine retrieved chunks + graph context + fact sheet data
  |          into a prompt, respecting the token budget
  |
  v
[Generate] LLM produces the answer with source attribution
```

See [Information Retrieval](../concepts/information-retrieval.md) for
the full retrieval architecture.

---

## Choosing what pieces you need

Not every project needs every feature. Here's a decision guide:

### Do I need `kompile-app` (the server stack)?

**No** for individual development, persistent state, or a local web UI — the standalone harness (`kompile chat`, `kompile chat --web`, `kompile mcp-stdio`, `kompile serve`, `kompile peer`) already handles:
- Persistent conversation ledgers, cross-vendor session import/resume, persistent memory, code index/graph, audit trails, and project/user config
- The multi-project browser **Web Harness** (`kompile chat --web`) with live SSE streaming and embedded PTY terminal
- Single-machine persistent document crawling, hybrid RAG, `.kgraph` knowledge graphs, and local LLM serving once you overlay `kompile install local-runtime`

**Yes** if you are running a **larger distributed system or team collaboration platform** and want:
- Multiple users and remote agents sharing the same knowledge bases, fact sheets, and chat portal (`kompile-app-chat` `:8081`)
- Scheduled Quartz crawls and distributed multi-node crawl clusters with GPU/CPU/peer failover (`kompile-app-crawl-manager` `:8082`)
- Shared external vector or graph databases (`pgvector`, Chroma, Vespa, Neo4j) and enterprise OAuth connectors (Confluence, Jira, Slack, Drive, S3, SQL)
- Inbound team messaging channels (Slack, Telegram, Discord, WhatsApp, email), KClaw agent hub, A2A endpoints, and shared REST / SSE MCP APIs (`kompile-app-main` `:8080`)

### Do I need a knowledge graph?

**Yes** if your questions are about *relationships*:
- "Who works on what?"
- "How does A depend on B?"
- "What's the chain of events that led to X?"

**No** if your questions are about *content*:
- "What does the documentation say about configuration?"
- "Summarize this report."
- "Find all mentions of Y."

Vector search handles content questions well. Graph RAG adds value when
the relationships between entities matter.

You can always add graph extraction later by re-crawling with `--graph`.

### Do I need `kompile-model-staging`?

**No** for single-machine local model downloads and chat — `kompile install local-runtime` + `kompile local-models` handles HuggingFace downloads and lease-pooled local LLM serving directly from the CLI.

**Yes** if you want a dedicated shared model lifecycle service (`:8090`) for a server deployment:
- Converting ONNX / GGUF / TensorFlow models into SameDiff (`.sdnb`/`.sdz`) and `.karch` archives
- LoRA / PEFT training and fine-tuning workflows
- Shared OpenAI-compatible serving with promotion and hot-reload notifications to `kompile-app` nodes

### Do I need a custom build?

**Yes** if you want to:
- Deploy a specific combination of modules
- Build a native binary for production
- Reduce the footprint by excluding unused modules
- Include specific data source connectors

**No** if the default `kompile-server` binary works for your use case.
The default build includes all modules — you just configure which ones
are active at runtime.

### Do I need MCP tools?

**Yes** if you use Claude Code, Codex, Gemini Code Assist, or any other
MCP-compatible agent. Kompile gives the agent access to your documents,
graphs, code index, and more.

**No** if you only interact through the web UI or CLI chat.

---

## Next steps

- **Deep dive into crawls**: [Crawl Jobs](../concepts/crawl-jobs.md) covers
  source types, pipeline routing, adaptive batching, and real-time monitoring
- **Understand knowledge graphs**: [Knowledge Graphs](../concepts/knowledge-graphs.md)
  covers extraction, Bayesian networks, graph algorithms, and Graph RAG
- **Learn retrieval**: [Information Retrieval](../concepts/information-retrieval.md)
  covers vector search, query transformation, reranking, and all the ways
  data comes back out
- **Connect agents**: [MCP Integration](../mcp/README.md) covers tool
  profiles, transport modes, and auto-discovery
- **Configure the system**: [Configuration](../configuration/README.md)
  covers JSON config files, CLI wizards, and auto-detection

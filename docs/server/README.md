# Kompile Companion Apps & Multi-User Workspaces

Kompile separates its core CLI and Web Harness (`:8081`) from optional browser companion apps so you only install what you need. For larger teams, shared knowledge bases, and scheduled multi-source crawls, the full multi-persona workspace runs dedicated browser apps side by side:

- **Admin Console (`:8080`)**: Workspace settings, connected accounts, crawl scheduling, guardrails, and health monitoring.
- **Web Harness & Chat (`:8081`)**: Conversational workspace, multi-project chat, and managed external agent sessions.
- **Crawl Manager (`:8082`)**: Document ingestion, scheduled crawls, fact sheets, and index browser.
- **Contextual Intelligence (`:8083`)**: Interactive Knowledge Graph Explorer, Ontologies, **[Hybrid Reasoning](../concepts/hybrid-reasoning.md)**, **[Reasoning Traces](../concepts/reasoning-traces.md)**, and counterfactual simulation.
- **Coding Tools (`:8084`)**: Dedicated diff review, staged Drafts, Code Index, and Test Milestone browser UI.
- **Model Staging (`:8090`)**: Local model import, optimization, fine-tuning, and OpenAI-compatible serving.

### Visual tour of companion sub-applications

| Sub-Application | Default Port | Visual Guide |
|---|---|---|
| **Web Harness & Chat** | **`:8081`** | **[The Web Harness](../concepts/web-harness.md)** (14 screenshots across all 10 tabs & embedded terminal) |
| **Crawl Manager** | **`:8082`** | **[Crawl Manager Walkthrough](../getting-started/crawl-manager-walkthrough.md)** (Unified Crawl-to-Graph Jobs & New Crawl Wizard) |
| **Contextual Intelligence** | **`:8083`** | **[Contextual Intelligence Walkthrough](../getting-started/contextual-intelligence-walkthrough.md)** (Graph Explorer, `.kgraph`, Ontology, Reasoning, Ask & QA, Fact Sheets) |
| **Coding Tools** | **`:8084`** | **[Coding Tools Overview](../coding/README.md)** (Pull Requests & Reviews, Code Explorer, Test Milestones) |
| **Model Staging** | **`:8090`** | **[Model Staging Walkthrough](../getting-started/model-staging-walkthrough.md)** (Dashboard, Model Catalog, Model Converter) |
| **All Sub-Applications Together** | **`:8080`–`:8090`** | **[Modular Companion Apps Quickstart](../getting-started/companion-modules.md)** · **[Docker Compose Stack](../getting-started/docker.md#running-all-kompile-sub-applications-compose-companions-yml)** |

> [!NOTE]
> **Working solo or only need one companion?** You do **not** need the full multi-user stack:
> - The base CLI & Web Harness (`kompile chat` / `kompile chat --web` on `:8081`) already gives you local persistence, memory, peer sync, and a browser workspace.
> - Install `kompile install local-runtime` for offline embeddings, document parsing, and `.kgraph` reasoning with zero server setup.
> - Add individual companions on demand (`kompile install coding-tools`, `contextual-intelligence`, `crawl-manager`, `model-staging`, or `pipeline-serving`). See **[Modular Companion Apps Quickstart](../getting-started/companion-modules.md)**.

## Quick start: shared team knowledge base

```bash
# 1. Create a managed Kompile project
kompile project init --name my-docs

# 2. Start the companion workspace
kompile project open .
# Starts Admin (:8080), Chat (:8081), Crawl Manager (:8082), and Model Staging (:8090).
# The browser setup wizard opens at http://localhost:8080.

# 3. Walk through the setup wizard to verify models and search

# 4. Ingest documents (local folders or connected services: Confluence, Jira, Slack, Drive, S3, SQL)
kompile crawl start /path/to/your/documents/

# 5. Chat against the shared team workspace
kompile chat --url=http://localhost:8081
```

### Connect external MCP agents to the workspace

`kompile project open .` writes a `.mcp.json` containing both the local `kompile` stdio server and the shared workspace MCP endpoint so external agents (Claude Code, Codex, Antigravity, Cursor) combine local tools with shared team indices and collaborative fact sheets:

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

### Build and explore a knowledge graph

Enable graph extraction during a crawl to extract typed entities and relationships, deduplicate across documents, and run grounded hybrid reasoning (exportable anytime as a portable `.kgraph` archive):

```bash
kompile crawl start /path/to/docs/ \
  --graph \
  --graph-model-provider=anthropic \
  --graph-schema-mode=LENIENT

kompile crawl status --watch
```

| Schema Mode | Trade-off |
|---|---|
| `NONE` | Maximum recall — extracts whatever entity and relation types appear in the documents. |
| `LENIENT` | Guided — follows your schema when possible while allowing novel types. Recommended default. |
| `STRICT` | Maximum precision — only types declared in your schema are accepted. |

Explore the resulting graph from the CLI or in Contextual Intelligence (`:8083`):

```bash
kompile graph stats                           # Entity, relation, and community overview
kompile graph search "machine learning"       # Find matching entities
kompile graph traverse --start-node=<id>      # Explore neighborhoods
kompile graph communities --summarize         # Detect and summarize clusters
kompile graph shell                           # Interactive graph query shell
```

## Ingestion & retrieval flow

```text
Ingestion:
  Documents -> [Crawl] -> [Load] -> [Preprocess] -> [Route: text/VLM/table/code]
            -> [Chunk] -> [Extract + Resolve entities] -> [Embed] -> [Index: vector + graph]

Query:
  Question  -> [Transform/Rewrite] -> [Embed] -> [Dense + Lexical Search]
            -> [Rerank] -> [Graph expansion & Hybrid Reasoning] -> [Answer w/ Reasoning Traces]
```

See **[Crawl Jobs](../concepts/crawl-jobs.md)**, **[Ingestion Pipeline](../concepts/ingestion-pipeline.md)**, **[Information Retrieval](../concepts/information-retrieval.md)**, and **[Hybrid Reasoning](../concepts/hybrid-reasoning.md)** for conceptual details.

## Web UI screens

| Screen | What It Does |
|---|---|
| **Chat** *(default)* | Conversational retrieval and agent sessions with streaming, inline citations, reasoning traces, multi-turn history, and token metrics. |
| **Knowledge** | Document ingestion from 20+ sources, knowledge graph builder with entity/relationship browsing, fact sheets, and interactive graph exploration. |
| **Code Projects** | Register repositories, trigger semantic indexing, browse symbol graphs, and manage project context for coding-agent sessions. |
| **Tools** | Configure MCP servers, inspect available tools, review tool-call audit logs, and manage prompt skills. |
| **Agent Hub** | Run external CLI agents interactively in the browser with MCP tool injection, permission controls, heartbeat monitoring, and session history. |
| **Settings** | Search index backend, chunking strategy, embedding and chat model selection, query rewriting, reranking, guardrails, system prompts, and tool gateway rules. |
| **Diagnostics** | Hardware status, GPU/memory utilization, background job logs, operation timing, and loaded model inspection. |

## Supported integrations & backends

| Category | Options |
|---|---|
| **Embeddings** | Local open-weight embeddings (`local-runtime`: BGE, Arctic Embed, E5), OpenAI, PostgresML |
| **Vector indices** | Local built-in hybrid index, pgvector, Chroma, Vespa |
| **LLM providers** | OpenAI, Anthropic, Gemini, OpenRouter, Fireworks, Together, local open-weight models, external CLI passthrough |
| **Document formats** | PDF (text + tables + OCR/VLM), Office workbooks & docs, Markdown, email, web pages |
| **Connected sources** | Slack, Confluence, Jira, Notion, Reddit, Google Drive, OneDrive, S3/R2, SFTP, SQL, Discord, Obsidian |
| **Chunking strategies** | Token, sentence, recursive-character, markdown-aware, table-aware |
| **Graph & reasoning** | Portable `.kgraph` archives, optional external graph database, OWL-RL ontologies, fuzzy types, PSL, MEBN/Bayes, Subjective Logic, QBAF |

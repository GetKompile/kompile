# Web UI

Kompile's browser workspace provides visual controls for chat, knowledge ingestion, graph exploration, hybrid reasoning, code projects, MCP tools, and settings.

## Screens

### Chat *(default)*

Conversational workspace with streaming responses, inline source attribution, inspectable reasoning traces, multi-turn history, and token usage metrics. Two modes:

- **Knowledge mode**: Grounded retrieval and hybrid reasoning over indexed documents and knowledge graphs
- **Agent mode**: Managed external CLI agent (Claude Code, Codex, OpenCode, etc.) with Kompile MCP tools and guardrails

### Knowledge

- **Document ingestion**: Create and monitor crawl jobs across 20+ source types
- **Knowledge graph**: Browse entities, relations, ontologies, fuzzy types, and interactive graph neighborhoods
- **Fact sheets**: Notebook-style scoped workspaces with key-value facts and source attachments
- **Reasoning & traces**: Inspect verification verdicts (`SUPPORTED`, `REFUTED`, `UNKNOWN`), derivation trees, counter-evidence rebuttals, and missing-evidence gaps

### Code Projects

- Register source repositories
- Trigger local structural and semantic indexing
- Browse symbol graphs (entities, relationships, callers, dependencies)
- Manage project context for agent sessions

### Tools

- Configure MCP servers
- Browse and test MCP tools
- View tool-call audit logs
- Manage prompt template skills

### Agent Hub

- Run external CLI agents interactively in the browser
- Automatic MCP tool injection and permission management
- Heartbeat monitoring
- Session history and replay

### Settings

| Section | What You Configure |
|---|---|
| **Search index** | Local built-in hybrid index or external store (pgvector, Chroma, Vespa) and index paths |
| **Chunking** | Strategy, chunk size, and overlap |
| **Embeddings** | Model, provider, and batch size |
| **LLM** | Provider, model, credential reference, and base URL |
| **Retrieval** | Query rewriting, reranking, and filter chains |
| **Guardrails** | Input/output filters and verification toggles |
| **System prompts** | Default prompts for chat and agent modes |
| **Tool gateway** | Judge rules for automated tool-call review |
| **Hardware & runtime** | Thread limits, GPU acceleration, and memory ceilings |
| **Config archive** | Export or import workspace settings as a portable `.zip` archive |

### Diagnostics

- **Hardware status**: CPU, RAM, and GPU memory utilization
- **Background logs**: Aggregated logs from active crawl and model workers
- **Operation timing**: Latency metrics for embeddings, indexing, retrieval, and reasoning
- **Vision/OCR pipeline**: Status of active document-reading pipelines
- **Model inspector**: View loaded models and active runtime configuration

## Connected Services

Manage encrypted OAuth and token connections for external data sources. Each provider displays connection status, expiry, required scopes, and connect/disconnect/refresh actions.

Supported providers: Google Drive, OneDrive, Gmail, Slack, Discord, Confluence, Jira, Notion, Google Workspace, and read-only ERP profiles.

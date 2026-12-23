# Managing Extensions

Kompile organizes both its built-in capability families and optional add-on packages through a unified extension catalog. You can inspect active capabilities, enable or disable optional extensions, or install ready-made extension packages directly from the CLI or inside chat — no code required.

---

## 1. Inspecting installed extensions

```bash
# Human-readable list of active extensions and capabilities
kompile extension

# Machine-readable catalog output
kompile extension --json

# Inspect a single extension by ID
kompile extension builtin.code
kompile extension inspect builtin.graph --json
```

Inside an interactive `kompile chat` session, use **`/extension`** (aliases: `/extensions`, `/plugin`, `/plugins`).

### The six built-in capability families

| Extension ID | Provided Capabilities | Owned MCP Tools | Requirement |
|---|---|---|---|
| **`builtin.code`** | Structural code search & symbol graph | `code_search`, `code_graph`, `local_code_index` | Included in base Kompile CLI |
| **`builtin.knowledge`** | Dense embeddings & local hybrid RAG | `knowledge_search`, `knowledge_status`, `rag_search`, `graph_search` | `kompile install local-runtime` or connected workspace (`--url`) |
| **`builtin.graph`** | Local `.kgraph` knowledge graphs, hybrid reasoning & traces | `knowledge_graph`, `ask_graph_*`, `graph_reason`, `graph_reasoning_query`, `graph_psl`, `graph_bayes`, `graph_embeddings`, `graph_simulate`, `process_mining`, `graph_import`/`export` | `kompile install local-runtime` or connected workspace (`--url`) |
| **`builtin.crawl`** | Offline document ingestion & connectors | `crawl_source`, `crawl_documents`, `crawl_discover`, `crawl_control`, `crawl_result` | `kompile install local-runtime` or connected workspace (`--url`) |
| **`builtin.model`** | Local model serving & management | `model_runtime`, `subprocess_watchdog` | `kompile install local-runtime` or connected workspace (`--url`) |
| **`builtin.pipeline`** | Multi-step local OCR/vision & ML pipelines | `pipeline` | `kompile install local-runtime` or connected workspace (`--url`) |

---

## 2. Installing, enabling & removing add-on extensions

Install prebuilt extension packages (directories, `.zip` bundles, or `.kspin` assistant spins) at user scope (`~/.kompile/extensions/`) or project scope (`<project>/.kompile/extensions/`):

```bash
# Install a prebuilt extension package
kompile extension install ./my-extension.zip

# List installed extensions and their active status
kompile extension list

# Enable or disable an extension without uninstalling it
kompile extension disable <extension-id>
kompile extension enable <extension-id>

# Remove an installed extension
kompile extension remove <extension-id>
```

---

## 3. Declarative customization without writing extensions

Most teams customize the harness using built-in declarative primitives rather than separate extension bundles:

| Customization Need | Built-In Harness Mechanism |
|---|---|
| Add external tools from a third-party MCP server | `kompile mcp add <name> -- <command>` — see **[Custom MCP Servers](../mcp/custom-servers.md)** |
| Create a repeatable prompt workflow (`/my-skill`) | `skill_manager` / `.kompile/skills/` — see **[Skills & Skill Manager](../concepts/skill-manager.md)** |
| Define a restricted specialist subagent persona | `role_manager` / `.kompile/roles/` |
| Enforce repo rules or pre/post tool hooks | `/enforcer` & `/hooks` — see **[Policy Enforcer](./enforcer.md)** and **[Hooks](./hooks.md)** |
| Package a shareable assistant persona | `kompile spin` — see **[Kompile Spins](./spins.md)** |
| Add local models, embeddings & offline graphs | `kompile install local-runtime` — see **[Local Models](/local-models/)** |

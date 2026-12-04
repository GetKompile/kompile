# Walkthrough: Crawling PDFs & Querying Knowledge Graphs (Local & Remote)

This walkthrough takes you end-to-end from a folder of PDFs (both text-native and scanned/image PDFs) to a queryable, verifiable **Knowledge Graph (`.kgraph`)** using the Kompile harness — showing **both** modes side by side:

1. **Project-Local Mode (Offline, Zero Server)** — runs inside your repository using the `local-runtime` companion (`<project>/data/crawls/` + `<project>/.kompile/graph.kgraph`).
2. **Remote Runtime Mode (`kompile-app`)** — connects your harness to a running `kompile-app` server stack (`:8080` / `:8082` / `:8094`) for shared indices, scheduled crawls, Neo4j/pgvector persistence, or remote GPU OCR/embeddings.

```mermaid
flowchart LR
    PDF["PDFs (Text-Native, Scanned, Mixed)"] --> ROUTE{"Harness Mode"}
    ROUTE -->|"Local Mode\n(cli-harness + local-runtime)"| LOC["LocalProjectCrawlBackend\nPDFBox+Tabula / vlm-ocr-pdf\n<project>/data/crawls/\n<project>/.kompile/graph.kgraph"]
    ROUTE -->|"Remote Runtime\n(--url http://host:8080)"| REM["kompile-app-crawl-manager (:8082)\nGraph Subprocess (:8094) / Neo4j\nModel Staging (:8090)"]
    LOC --> Q["Same Agent & Graph Tools\ncrawl_control • crawl_result\nrag_search • knowledge_graph\nask_graph_verify • graph_reason\ngraph_reasoning_query • graph_psl"]
    REM --> Q
```

---

## Step 0: Check That Your Harness Has the Crawl & Graph Tools

Before crawling, check which distribution tier you installed. Kompile intentionally keeps the default `cli-harness` lightweight and backend-agnostic (zero ND4J, DL4J, PDF/Office loaders, or Spring dependencies):

| Installed Tier | Local PDF Crawl & Graph Tools (`crawl_*`, `ask_graph_*`, `knowledge_graph`) | Remote Server (`kompile chat --url` / `kompile crawl --url`) | Remote MCP Stdio (`kompile mcp-stdio --url`) |
| --- | --- | --- | --- |
| **Slim `cli-harness` only** *(default `install.sh`)* | Not loaded until `local-runtime` is overlaid (`OptionalToolAvailability` prints the install hint) | **Works out of the box** via pure-JDK HTTP & MCP SSE against the remote server | **Works out of the box** (30 remote crawl, RAG & graph tools over pure-JDK HTTP; local-only `graph_psl`, `graph_reasoning_query`, `model_runtime`, `pipeline` require `local-runtime` or `full`) |
| **`cli-harness` + `local-runtime`** (`kompile install local-runtime`) | **All 33 crawl, RAG, pipeline & graph tools active out of the box** | **Works out of the box** | **Works out of the box** |
| **Full platform (`full` / GPU variants)** | **All 33 crawl, RAG, pipeline & graph tools active out of the box** | **Works out of the box** | **Works out of the box** |

### Install the local runtime overlay (for local crawling & offline `.kgraph` reasoning)

```bash
# Auto-detects CPU/GPU backend and drops lib/kompile-local-runtime.jar into ~/.kompile/lib/
kompile install local-runtime

# Verify installation and available runtimes
kompile doctor
```

### Verify the tools are active inside the harness

Crawl and graph tools are organized into **progressive `DynamicToolManager` groups** so they do not bloat your prompt until needed:

| Group (`activate_tools`) | Tools exposed |
| --- | --- |
| `crawl` | `crawl_discover`, `crawl_documents`, `crawl_source`, `crawl_control`, `crawl_result`, `pipeline`, `model_runtime`, `knowledge_status`, `insights` *(plus `vlm_model_definition` in native chat)* |
| `graph_query` | `knowledge_graph`, `graph_search`, `graph_reason`, `graph_reasoning_query`, `ask_graph_query`, `ask_graph_verify`, `ask_graph_explain`, `ask_graph_explain_fused`, `ask_graph_synthesize`, `ask_graph_claim`, `insights` |
| `graph_analysis` | `graph_aggregate`, `graph_bayes`, `graph_centrality`, `graph_embeddings`, `graph_forecast`, `graph_psl`, `graph_simulate`, `ask_graph_mebn` |
| `graph_write` | `ask_graph_assert`, `ask_graph_retract`, `ask_graph_subscribe`, `graph_import`, `graph_export` |
| `memory` *(core)* | Includes `rag_search` and `knowledge_search` |

Inside `kompile chat` (or from Claude Code / Codex / Antigravity connected to Kompile MCP), verify with:

```json
{ "tool": "activate_tools", "arguments": { "group": "crawl" } }
```

```json
{ "tool": "crawl_discover", "arguments": {} }
```

`crawl_discover` returns the live backend mode (`local` vs `managed`), available pipeline templates (`standard-text`, `vlm-ocr-pdf`, `chat-model-document`, `table-aware`, etc.), loaders, chunkers, and selectable pipeline steps.

### How PDFs are classified and extracted automatically

Both local (`local-runtime`) and remote (`kompile-app`) runtimes share the same PDF routing vocabulary (`PdfContentClassifier`, `pdfRoutingMode=AUTO`, 50 chars/page scanned threshold):

| PDF Type | Detection | Pipeline | Extraction Method |
| --- | --- | --- | --- |
| **Text-native PDF** | Extractable text, no full-page scan images | `standard-text` | **PDFBox + Tabula** (text + structured tables) |
| **Scanned / image PDF** | Image XObjects with `<50` chars/page | `vlm-ocr-pdf` *(or `chat-model-document`)* | Local VLM (`smoldocling-256m`) or configured multimodal chat model |
| **Mixed PDF** | Some text pages, some scanned pages | `vlm-ocr-pdf` (`AUTO`) | Per-page split: VLM on scanned pages, PDFBox+Tabula on text pages |

---

## Part 1: Project-Local PDF Crawl & Knowledge Graph (No Server)

Use this workflow when working inside a local repository or private document folder with `kompile install local-runtime`. No `kompile-app` process is required.

### 1. Organize your PDFs in the project

```bash
mkdir -p ./papers
cp ~/Downloads/architecture-spec.pdf ~/Downloads/scanned-appendix.pdf ./papers/
```

*(Optional)* If you want a persistent project manifest with automatic multi-route PDF/VLM configuration, initialize the project once:

```bash
kompile project init --pdf-routing AUTO
```

This scans for PDFs/images and generates `kompile.project.json` plus `processing-route-config.json` wiring `standard-text` (PDFBox + Tabula) and `vlm-ocr-pdf` (`AUTO`).

### 2. Preview the crawl first (zero persistence)

Start `kompile chat` in your project directory (or use your MCP-connected coding agent), activate `crawl`, and run a dry-run preview to verify pipeline and loader resolution before writing anything:

```json
{
  "tool": "crawl_documents",
  "arguments": {
    "name": "PDF architecture corpus",
    "dryRun": true,
    "documents": [
      { "path": "./papers", "includePatterns": ["*.pdf"] }
    ]
  }
}
```

Check `pipelineResolution` and each document's `resolvedPipeline` in the preview response to confirm how each PDF will be processed.

### 3. Run the local PDF crawl with graph extraction & learning

Submit the asynchronous crawl job (for a directory of PDFs, use `crawl_documents`; for a single PDF, use `crawl_source`):

```json
{
  "tool": "crawl_documents",
  "arguments": {
    "name": "PDF architecture corpus",
    "documents": [
      { "path": "./papers", "includePatterns": ["*.pdf"] }
    ],
    "steps": [
      "LOADING",
      "MARKDOWN_EXTRACTION",
      "CHUNKING",
      "LEXICAL_INDEX",
      "GRAPH_EXTRACTION",
      "VECTOR_INDEXING",
      "ENTITY_RESOLUTION",
      "ENRICHMENT",
      "LEARNING"
    ]
  }
}
```

Or for a single scanned PDF using the VLM OCR pipeline:

```json
{
  "tool": "crawl_source",
  "arguments": {
    "path": "./papers/scanned-appendix.pdf",
    "pipelineId": "vlm-ocr-pdf",
    "steps": [
      "LOADING",
      "MARKDOWN_EXTRACTION",
      "CHUNKING",
      "LEXICAL_INDEX",
      "GRAPH_EXTRACTION",
      "ENTITY_RESOLUTION",
      "ENRICHMENT",
      "LEARNING"
    ]
  }
}
```

> [!TIP]
> **Using your chat provider for graph extraction:** In local mode, `graphExtraction: { "llmProvider": "chat" }` routes entity/relation extraction through your configured Kompile chat provider instead of requiring a separate local LLM.

### 4. Monitor progress and collect the result handle

`crawl_documents` and `crawl_source` return a `jobId` immediately (`async=true` by default). Poll `crawl_control` respecting the returned `pollAfterMs` until `terminal=true`:

```json
{
  "tool": "crawl_control",
  "arguments": {
    "operation": "status",
    "jobId": "<jobId>"
  }
}
```

Once `terminal=true`, retrieve the structured result handle and follow-up actions:

```json
{
  "tool": "crawl_result",
  "arguments": {
    "jobId": "<jobId>"
  }
}
```

### Alternative: Run non-interactively from the shell (`kompile crawl --offline`)

```bash
kompile crawl --offline --local-agent crawl-worker
```

### Where local artifacts are stored

- **`<project>/data/crawls/`** — converted markdown, chunks, lexical/dense index (`semantic-index.jsonl`), and crawl job state.
- **`<project>/.kompile/graph.kgraph`** — project-local unified knowledge graph (`COMPACT_V3`) containing entities, relations, provenance chunks, opinions, and learned KGE/PSL/MEBN artifacts.

---

## Part 2: Remote Runtime PDF Crawl & Knowledge Graph (`kompile-app`)

Use remote runtime mode when you want a shared team knowledge base, persistent Neo4j/pgvector storage, scheduled crawls, or a dedicated GPU host running VLM OCR and dense embeddings.

### 1. Verify the remote server stack is healthy

In Kompile's three-process architecture, crawls run on **`kompile-app-crawl-manager` (`:8082`)**, admin/graph ops on **`kompile-app-main` (`:8080`)**, the isolated graph engine on **`:8094`**, and model staging on **`:8090`**:

```bash
# Readiness check (returns setupComplete: true on all three app ports)
curl -sf http://<server-host>:8082/api/setup/status

# Graph subprocess health
curl -sf http://<server-host>:8094/health

# Staged models (embeddings, VLM OCR, extraction LLM)
curl -sf http://<server-host>:8090/api/staging/models
```

### 2. Connect the harness to the remote runtime

Pick the surface that fits your workflow:

**Option A — Interactive terminal chat (works even from bare `cli-harness` via MCP SSE):**
```bash
kompile chat --url http://<server-host>:8080
```

**Option B — Dedicated crawl-and-reason REPL:**
```bash
kompile crawl --url http://<server-host>:8080 --mode supervised
```

**Option C — MCP stdio / external agents (Claude Code, Codex, Antigravity — works out of the box on bare `cli-harness` too):**
```bash
kompile mcp-stdio --url http://<server-host>:8080
```
*(Optional overrides: `--crawl-url http://<server-host>:8082` and `--graph-url http://<server-host>:8094`. Uses pure-JDK HTTP with zero Spring/ND4J dependencies; install `local-runtime` only if you also want local-only `graph_psl`, `graph_reasoning_query`, `model_runtime`, or `pipeline`.)*

### 3. Preflight and launch the remote PDF crawl

1. Run a preflight check against the remote crawl manager:
   ```json
   { "tool": "crawl_control", "arguments": { "operation": "preflight" } }
   ```
2. Discover remote source types, fact sheets, and registered VLM/OCR pipelines:
   ```json
   { "tool": "crawl_discover", "arguments": {} }
   ```
3. Launch the PDF crawl using the **exact same `crawl_documents` / `crawl_source` tool calls** as Part 1 (optionally adding `"factSheetId": "<id>"` to scope the crawl to a specific fact sheet):
   ```json
   {
     "tool": "crawl_documents",
     "arguments": {
       "name": "Shared PDF specification crawl",
       "factSheetId": "architecture",
       "documents": [
         { "path": "/data/input_documents/pdfs", "includePatterns": ["*.pdf"] }
       ],
       "graphExtraction": {
         "schemaMode": "LENIENT"
       }
     }
   }
   ```
4. Monitor via `crawl_control` (`operation="status"`, `jobId="<jobId>"`), or check live remote progress directly via REST / chat dashboards:
   ```bash
   # Rich active job status on kompile-app-crawl-manager (:8082)
   curl -sf http://<server-host>:8082/api/unified-crawl/jobs/active

   # Graph node/edge statistics
   curl -sf http://<server-host>:8082/api/knowledge-graph/statistics
   ```
   Inside chat, `/dashboard-crawl` and `/dashboard-graph` (or the `insights` tool) summarize crawl throughput and graph growth without cluttering context.

> [!NOTE]
> **Reverse proxy timeouts:** Remote `crawl_source` defaults to a `900`s wait budget. If your remote runtime sits behind nginx or another reverse proxy, either keep `async=true` (recommended) or pass `timeoutSeconds` below the proxy read timeout.

---

## Part 3: Query, Verify & Reason Over the Graph (Both Modes)

Once `crawl_result` reports completion, the querying and reasoning workflow is **identical** whether your graph lives in local `<project>/.kompile/graph.kgraph` or on a remote `kompile-app` server.

Activate the `graph_query` (and optionally `graph_analysis` / `graph_write`) groups first:

```json
{ "tool": "activate_tools", "arguments": { "group": "graph_query" } }
```

### 1. Discover the exact schema & predicate vocabulary

Never guess predicate names — inspect what the PDF extraction actually produced:

```json
{ "tool": "knowledge_graph", "arguments": { "action": "list_predicates" } }
```

```json
{ "tool": "graph_reasoning_query", "arguments": { "operation": "SCHEMA" } }
```

### 2. Hybrid document + graph retrieval

Combine lexical/dense passage retrieval with graph-neighborhood search:

```json
{ "tool": "rag_search", "arguments": { "query": "failover timeout budget", "limit": 8 } }
```

```json
{ "tool": "graph_search", "arguments": { "query": "failover timeout" } }
```

### 3. Verify claims and trace derivations

Verify a specific relationship extracted from your PDFs and inspect its supporting/counter evidence and uncertainty:

```json
{
  "tool": "ask_graph_verify",
  "arguments": { "atom": "dependsOn(ServiceA, QueueB)" }
}
```

Ask for a plain-English explanation of an entity or fact, or a full rule-derivation tree:

```json
{ "tool": "graph_reason", "arguments": { "target": "ServiceA" } }
```

```json
{ "tool": "ask_graph_explain", "arguments": { "atom": "dependsOn(ServiceA, QueueB)" } }
```

### 4. Pattern queries, shortest paths & counterfactual analysis

Run pattern queries (always prefix variables with `?`) or multi-hop `PATH` / `WHY` / `WHY_NOT` checks:

```json
{
  "tool": "ask_graph_query",
  "arguments": {
    "conjuncts": [
      { "predicate": "dependsOn", "args": ["?service", "QueueB"] }
    ]
  }
}
```

```json
{
  "tool": "graph_reasoning_query",
  "arguments": {
    "operation": "PATH",
    "source": "ServiceA",
    "target": "DatabaseC"
  }
}
```

For probabilistic soft-logic or structural analysis, activate `graph_analysis` and run `graph_psl`, `ask_graph_mebn`, `graph_bayes`, `graph_centrality`, or `graph_embeddings`.

### 5. Move a graph between local and remote (`.kgraph` portability)

You can crawl PDFs on a GPU workstation (or remote `kompile-app`), export a portable `.kgraph` container, and import it on a laptop for offline querying:

```json
{
  "tool": "graph_export",
  "arguments": {
    "path": "./exports/architecture-pdfs.kgraph",
    "format": "PORTABLE_V2"
  }
}
```

On another machine (with `local-runtime`):

```json
{
  "tool": "graph_import",
  "arguments": { "path": "./exports/architecture-pdfs.kgraph" }
}
```

---

## Troubleshooting

| Symptom | Cause | Fix |
| --- | --- | --- |
| `Tool 'crawl_documents' requires the local embeddings/graph/crawl runtime` | Running bare `cli-harness` without `local-runtime` | Run `kompile install local-runtime` for local mode, or connect to a remote server with `kompile chat --url http://<host>:8080` |
| Scanned PDF produces little or no extracted text | PDF pages are raster images and VLM pipeline wasn't selected | Ensure `pdfRoutingMode=AUTO` (`kompile project init --pdf-routing AUTO`) or pass `pipelineId="vlm-ocr-pdf"` / `chat-model-document` |
| Duplicate crawl jobs launched | Re-calling `crawl_documents` while `terminal=false` | Keep polling `crawl_control operation=status jobId=<id>` respecting `pollAfterMs`, then call `crawl_result` once `terminal=true` |
| `ask_graph_query` returns zero results | Forgot `?` prefix on query variables or guessed a predicate name | Call `knowledge_graph action=list_predicates` first and prefix every variable with `?` |
| Remote `/api/unified-crawl/...` returns `404` on `:8080` | Crawl endpoints moved to `kompile-app-crawl-manager` (`:8082`) | Point REST/crawl overrides at `:8082` (or let `--url http://<host>:8080` auto-resolve `KompileService.CRAWL`) |

---

## Related guides

- **[Knowledge Graphs & Grounded Reasoning](/concepts/graphs-and-reasoning)** — Deep dive into the reasoning stack (OWL-RL, Datalog, PSL, MEBN, KGE, Subjective Logic) and `.kgraph` layout
- **[Crawl Jobs](/concepts/crawl-jobs)** — All 25+ source types, loaders, and distributed crawl architecture
- **[Local Models & `local-runtime`](/local-models/)** — Installing `local-runtime` and selecting CPU/GPU backends
- **[Graph CLI Commands](/cli/graph-commands)** — `kompile graph ...` terminal commands
- **[Projects](/getting-started/projects)** — Per-project `.kompile/` and `data/` layout

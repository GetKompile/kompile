# Walkthrough: Crawl Manager (`:8082`)

**Crawl Manager** is Kompile's standalone ingestion, scheduling, indexing, and crawl-pool companion running on port **`:8082`**.

Use it when you have large document collections, recurring connector syncs, or multi-stage enrichment jobs that belong in a dedicated managed background service rather than one-off folder-local CLI crawls.

---

## 1. What it does

Crawl Manager provides a dedicated web interface and MCP surface for everything related to getting data into Kompile cleanly and keeping indices fresh:

| UI Route (`http://localhost:8082/#/…`) | Purpose |
|---|---|
| **`/crawl`** *(default landing page)* | **Unified Crawl Control** — launch single-source or folder/connector crawls, inspect live stage progress (load → chunk → embed → extract → enrich → learn), pause/cancel jobs, and review history |
| **`/fact-sheets`** *(alias: `/knowledge`)* | Manage **Fact Sheets**, note sync, and source scoping |
| **`/data`** *(aliases: `/tools`, `/code-projects`)* | **Documents & Index Browser** — browse ingested documents, chunks, tables, vector population status, and code projects |
| **`/graph`** | Read-only **Graph View** to verify extracted entities and relationships produced by crawl jobs |
| **`/settings`** | **Crawl Connections** — configure optional Model Staging (`:8090`) connection for embeddings, OCR/VLM, local LLM fallback, and graph model artifacts |

**Deliberately excluded from its classpath** (enforced by `CrawlManagerPersonaBoundaryTest`): `/chat`, `/developer`, `/agents`, `/enforcer`, and graph ontology/reasoning/simulation mutation surfaces.

---

## 2. How it works

```mermaid
flowchart LR
    SRC["Sources\nLocal folders, PDFs, Office,\nConfluence, Jira, Slack, Drive, S3"] --> CM["Crawl Manager (:8082)\nCrawl Pool, Scheduled Crawls, Enrichment"]
    CM -->|"--subprocess=ingest"| ING["Ingest Subprocess\n(load, OCR/VLM, chunk)"]
    CM -->|"--subprocess=vector / graph"| GM["Graph-Matrix Authority (:8096)\n(embeddings, vector store, graph)"]
    CI["Contextual Intelligence (:8083)"] -->|"Attaches when dataDir + indexPath match"| GM
    CHAT["Slim Web Chat (:8081) & CLI"] -->|"CompanionModuleDetector\n(separate from local-runtime)"| CM
    CM -.->|"optional"| STG["Model Staging (:8090)\n(embeddings, OCR/VLM, LLM)"]
```

1. **Subprocess-isolated execution**: Crawl Manager delegates heavy loading, chunking, embedding, and graph learning to managed child processes (`--subprocess=...`) so crawl memory spikes never destabilize the web UI. Logs are rotated per launch under `~/.kompile/logs/subprocesses/<id>.log`.
2. **Owns the Shared Graph-Matrix Authority (`:8096`)**: Crawl Manager hosts the canonical graph-matrix authority for its workspace. If you also run **Contextual Intelligence (`:8083`)** against the same canonical `dataDir` and `indexPath`, `:8083` attaches directly to `:8082`'s live `:8096` authority instead of starting a conflicting duplicate graph process.
3. **Clean separation from folder-local crawls**: Installing or running `:8082` does **not** hijack project-local `local-runtime` crawls inside your repositories. Slim Web Chat (`:8081`) auto-detects `:8082` via `CompanionModuleDetector` (`-Dkompile.crawl-manager.url` → `KOMPILE_CRAWL_MANAGER_URL` → `crawlUrl` → `~/.kompile/instances/` → `http://localhost:8082`) and surfaces a **Crawl Manager** navigation link, while folder-local CLI crawls stay local unless you explicitly pass `--url` or set `KOMPILE_CRAWL_MANAGER_URL`.

---

## 3. What it requires

| Requirement | Status | Details |
|---|---|---|
| **Kompile CLI (`cli-harness`)** | **Required** | Provides `kompile install crawl-manager`, `kompile web --app crawl-manager`, and `kompile crawl` |
| **Memory & disk** | **Recommended** | ≥ 4 GB RAM (8 GB+ for large PDF/embedding batches; tune memory via `KOMPILE_CRAWL_HEAP=8g`) and disk space for documents, search indices, and `.kgraph` snapshots |
| **Ports `8082` & `8096`** | **Default** | `:8082` web UI/API (`--port <port>` to override) and `:8096` internal graph-matrix authority |
| **LLM credentials or Model Staging (`:8090`)** | **Optional** | Needed for LLM entity/relation extraction (`--graph`) or VLM OCR on scanned PDFs |
| **External DBs / OAuth connectors** | **Optional** | Only needed if targeting shared external stores (`pgvector`, Chroma, Vespa, Neo4j) or cloud sources (Confluence, Jira, Slack, Google Drive, S3) |

---

## 4. Hands-on walkthrough

### Step 1: Install Crawl Manager

```bash
# Downloads the platform-specific crawl-manager overlay into your active Kompile install root
kompile install crawl-manager
```

*(To stage a custom build or mirror, pass `--url <base-url>`, `--version <ver>`, or `--local <path-to-bundle>`.)*

### Step 2: Launch Crawl Manager on `:8082`

```bash
# Starts on http://localhost:8082 and opens the /crawl dashboard
kompile web --app crawl-manager
# Short alias:
kompile web --app crawl

# Headless / custom port:
kompile web --app crawl --port 8082 --no-open
```

Verify readiness and check active jobs from another terminal:

```bash
kompile crawl status
kompile app crawl jobs
```

### Step 3: Run a dry-run preview and a managed crawl

You can trigger crawls either in the **`http://localhost:8082/#/crawl`** UI or from the CLI / chat:

![Kompile Crawl Manager Unified Crawl-to-Graph Jobs console](/images/sub-apps/crawl-manager-jobs.png)

*Crawl Manager (`/#/crawl`): monitor active and finished crawl jobs, active embedding model status (`bge-base-en-v1.5`), and source maintenance.*

![Kompile Crawl Manager New Crawl configuration wizard](/images/sub-apps/crawl-manager-new-crawl.png)

*New Crawl dialog: target a Fact Sheet, add local directories, URLs, or workspace connectors, tune crawl depth and document limits, and start background extraction into both the vector index and `.kgraph`.*

```bash
# Point CLI crawl commands at Crawl Manager (:8082)
export KOMPILE_CRAWL_MANAGER_URL=http://localhost:8082

# Start a managed crawl with graph extraction
kompile crawl start /path/to/your/documents/ \
  --url http://localhost:8082 \
  --graph \
  --graph-schema-mode=LENIENT

# Watch live job progress
kompile crawl status --url http://localhost:8082 --watch
```

Or ask in `kompile chat` / `kompile chat --web` (after setting `KOMPILE_CRAWL_MANAGER_URL` or passing `--url http://localhost:8082`):

> *"Run a dry-run preview (`crawl_source` with `dryRun: true`) on `./docs/architecture.pdf` against Crawl Manager, then start the full crawl and watch it until completion."*

### Step 4: Inspect results and pair with Contextual Intelligence (`:8083`)

1. Open **`http://localhost:8082/#/data`** to browse extracted documents, chunks, tables, and vector index counts.
2. Open **`http://localhost:8082/#/fact-sheets`** to verify domain fact sheets.
3. Start **Contextual Intelligence** (`kompile web --app contextual-intelligence`) on the same workspace — it attaches automatically to `:8082`'s live `:8096` graph-matrix authority so you can run GraphRAG QA (`/ask`), OWL RL entailment checks, and PSL/MEBN reasoning immediately over freshly crawled data.

---

## 5. Troubleshooting

- **Active crawl jobs appear stuck during enrichment**: Inspect the rotated subprocess log at `~/.kompile/logs/subprocesses/<id>.log` (prior run is `.log.1`). Cancel a runaway job cleanly from the Crawl Manager UI or via the `crawl_control` MCP tool.
- **Want GPU acceleration for Crawl Manager embeddings/OCR?** Pair Crawl Manager with a GPU-backed **Model Staging (`:8090`)** instance in `http://localhost:8082/#/settings`, or install the GPU `full` distribution so `lib/backends/<backend>` resolves on subprocess launch.
- **Folder-local crawl not using `:8082`?** That is intentional: folder-local `local-runtime` crawls stay self-contained in your project directory unless you explicitly set `KOMPILE_CRAWL_MANAGER_URL` or pass `--url http://localhost:8082`.

## Next steps

- **[Walkthrough: Contextual Intelligence (`:8083`)](./contextual-intelligence-walkthrough.md)** — explore, reason over, and audit the graphs built by Crawl Manager
- **[Walkthrough: Crawling PDFs & Querying Knowledge Graphs](./pdf-crawl-graph-walkthrough.md)** — end-to-end PDF text + scanned-PDF VLM OCR workflow
- **[Crawl Jobs](../concepts/crawl-jobs.md)** & **[Ingestion Pipeline](../concepts/ingestion-pipeline.md)** — how Crawl Manager orchestrates multi-source crawls and indexing

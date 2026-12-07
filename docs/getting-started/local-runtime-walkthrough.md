# Walkthrough: Local Runtime (`local-runtime`)

**Local Runtime** (`kompile-local-runtime`) is Kompile's hardware-matched in-process ML, embedding, document-crawling, and `.kgraph` reasoning overlay. It turns a slim, zero-ML `cli-harness` install into a self-contained single-machine AI, RAG, and knowledge-graph engine — **with no background server required**.

It also serves as the ND4J native compute layer automatically loaded on `-Dloader.path` by **[Contextual Intelligence (`:8083`)](./contextual-intelligence-walkthrough.md)** when both are installed.

---

## 1. What it does

Once `lib/kompile-local-runtime.jar` is present in your Kompile install root, Kompile activates **five built-in extension families** automatically on the next `kompile` invocation:

| Extension Family | Capabilities & MCP Tools Activated |
|---|---|
| **`builtin.model`** | First-party `kompile-local` GGUF LLM chat serving (`kompile local-models`), `model_runtime`, `subprocess_watchdog`, `vlm_model_definition` |
| **`builtin.knowledge`** | Anserini Lucene + SameDiff dense vector embeddings (upgrades `semantic_memory` from TF-IDF to dense embeddings), hybrid RAG: `knowledge_search`, `knowledge_status`, `rag_search`, `graph_search` |
| **`builtin.graph`** | Folder-local `.kgraph` knowledge graphs & reasoning (OWL-RL, Datalog/FOL/TMS, PSL, MEBN, Bayes, KGE, simulation, process mining): `knowledge_graph`, `ask_graph_*`, `graph_reason`, `graph_psl`, `graph_bayes`, `graph_embeddings`, `graph_simulate`, `process_mining`, `graph_import`/`export` |
| **`builtin.crawl`** | Offline document parsing across **18+ formats** (PDF, scanned PDF via VLM OCR, Office, Markdown, HTML, Mail, Slack, Confluence, Jira, Notion): `crawl_discover`, `crawl_source`, `crawl_documents`, `crawl_control`, `crawl_result` |
| **`builtin.pipeline`** | Local unified ML pipeline execution: `pipeline` |

---

## 2. How it works

```mermaid
flowchart LR
    CLI["Slim cli-harness\n(kompile chat / mcp-stdio / chat --web)"] -->|"auto-loads on startup"| LR["lib/kompile-local-runtime.jar\n(Hardware-matched ND4J / DL4J backend)"]
    LR --> DATA["Project Folder Storage\n<project>/data/crawls/ (BM25 + dense)\n<project>/.kompile/graph.kgraph"]
    LR --> LLM["Local Models\nkompile local-models (GGUF / VLM)\nLease-pooled VRAM safety"]
    LR -.->|"-Dloader.path\n(auto-wired by kompile web --app ci)"| CI["Contextual Intelligence (:8083)\n(when installed)"]
```

1. **Hardware auto-detection (`RemoteInstallProbe`)**: Running `kompile install local-runtime` inspects your OS, CPU SIMD flags, and GPU drivers and downloads the matching backend profile (`cpu`, `cpu-avx2`, `cuda-12.6`, `cuda-12.9`, `cuda-13.1`, `vulkan`, `zluda`, `zluda-rocm-7.2.4`, `hexagon`, or `tpu`).
2. **Zero-config activation**: The overlay stages `<install-root>/lib/kompile-local-runtime.jar` plus `.local-runtime-info.json`. Every subsequent `kompile chat`, `kompile chat --web`, `kompile mcp-stdio`, or `kompile web --app contextual-intelligence` run detects the sentinel resource automatically and enables the five extension families.
3. **Folder-local persistence**: Crawls write chunks and hybrid lexical/dense indices into `<project>/data/crawls/` and knowledge graphs into `<project>/.kompile/graph.kgraph` (`COMPACT_V3`, exportable as `PORTABLE_V2` `.kgraph` archives).
4. **Remote-only toggle without uninstalling**: Set `KOMPILE_CLI_REMOTE_ONLY=true` (or `-Dkompile.cli.remoteOnly=true`) for any single session to hide `local-runtime` extensions and test pure slim/remote behavior.

---

## 3. What it requires

| Requirement | Status | Details |
|---|---|---|
| **Kompile `cli-harness`** | **Required** | Installed via `install.sh` / `install.ps1` |
| **Java 21 runtime** | **Required** | Host JDK 21, JBang/managed JDK, or `full` dist `runtime/` (overlay does not bundle a JRE) |
| **Matching hardware drivers (GPU profiles only)** | **Conditional** | CPU profiles (`cpu`, `cpu-avx2`, Apple Silicon) need no extra drivers. NVIDIA `cuda-12.x` requires a compatible NVIDIA driver; AMD `zluda` requires ROCm (`7.2.4` default or `10.0.0`); `vulkan` requires a Vulkan runtime |
| **Disk space & RAM / VRAM** | **Recommended** | ≥ 4 GB free RAM for CPU embeddings/crawls; 8–16 GB+ RAM/VRAM if running local GGUF LLMs or VLM OCR models (`smoldocling-256m`, Qwen, etc.) |
| **Internet / Mirror** | **Install-time only** | Needed to fetch the overlay and any HuggingFace weights; once staged, crawls, embeddings, `.kgraph` reasoning, and local LLMs run **100% offline** |

---

## 4. Hands-on walkthrough

### Step 1: Check detected hardware and install `local-runtime`

```bash
# Preview detected OS, architecture, and recommended backend without changing files
kompile install local-runtime --status

# Auto-detect hardware and install the matching overlay
kompile install local-runtime

# Or pin a backend explicitly (examples):
# kompile install local-runtime --backend cuda-12.9
# kompile install local-runtime --backend cpu-avx2
# kompile install local-runtime --backend zluda

# Verify the installation and activated capabilities
kompile doctor
kompile local-models status
```

*(Team or air-gapped setup? Install from a configured source with `--from-source <name>`, a local archive with `--local /path/to/kompile-local-runtime.jar`, or sync directly from a paired peer via `kompile sync <peer> --artifacts local-runtime`.)*

### Step 2: Run offline folder-local RAG & `.kgraph` reasoning

Inside any repository or document folder:

```bash
cd /path/to/your/project
kompile chat
```

Ask the agent in plain English:

1. **Crawl a folder**: *"Crawl `./docs` into this project's local knowledge base with graph extraction enabled."* (Activates `crawl` and runs `crawl_documents` into `data/crawls/` + `.kompile/graph.kgraph`.)
2. **Search hybrid BM25 + dense vectors**: *"Use `rag_search` to find how retry backoff is configured across `./docs`."*
3. **Verify a claim against the graph**: *"List predicates in our local knowledge graph (`knowledge_graph`), then verify and explain our main service dependencies with `ask_graph_verify` and `graph_reason`."*

### Step 3: Download and chat with a local GGUF model (optional)

```bash
# Discover or download a local model
kompile local-models search qwen3
kompile local-models pull <repo-or-model-id>

# Chat directly against your local model
kompile chat --provider kompile-local
```

### Step 4: Pair with Contextual Intelligence (`:8083`) for a full Graph UI (optional)

Because `local-runtime` is already installed, adding a dedicated browser Graph Explorer, Fact Sheets, OWL RL entailment viewer, and extraction console takes two commands:

```bash
kompile install contextual-intelligence
kompile web --app contextual-intelligence
```

---

## 5. Troubleshooting

- **Wrong GPU/CPU backend auto-detected**: Reinstall with an explicit profile and `--force`, e.g. `kompile install local-runtime --backend cpu-avx2 --force`.
- **Dense embeddings or `semantic_memory` still using TF-IDF**: Run `kompile install local-runtime --status` and make sure `KOMPILE_CLI_REMOTE_ONLY` is unset.
- **Out-of-memory when running local LLMs alongside crawls**: Prefer quantized GGUF weights (`Q4_K_M` / `Q8_0`) or offload heavy model serving to a paired GPU machine over `kompile peer` or **[Model Staging (`:8090`)](./model-staging-walkthrough.md)**.

## Next steps

- **[Local Models & `local-runtime` Reference](../local-models/README.md)** — hardware backends, DynamicShapePlan (DSP), and `kompile local-models` commands
- **[Walkthrough: Crawling PDFs & Querying Knowledge Graphs](./pdf-crawl-graph-walkthrough.md)** — step-by-step text + scanned-PDF VLM OCR workflow
- **[Walkthrough: Contextual Intelligence (`:8083`)](./contextual-intelligence-walkthrough.md)** — add the browser Graph Explorer, Fact Sheets, and OWL RL workspace on top of `local-runtime`

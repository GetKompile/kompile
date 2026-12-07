# Walkthrough: Pipeline Serving (`pipeline-serving`)

**Pipeline Serving** (`kompile-pipeline-serving`, aliases `pipeline-serving` and `model-serving`) is Kompile's standalone, process-isolated execution worker for **`UnifiedPipelineDefinition`** chains — running multi-step VLM, OCR, LLM, embedding, reranking, graph-extraction, and custom processing pipelines cleanly outside the CLI/web process.

Use it when you want repeatable, versioned, request-scoped ML/document pipelines (`SequencePipeline` or `GraphPipeline`) driven through the `pipeline` MCP tool or `kompile pipeline` CLI without coupling pipeline execution memory to your main harness JVM.

---

## 1. What it does

- **Executes versioned `UnifiedPipelineDefinition` chains**: Runs immutable, versioned definitions stored under `data/pipelines/unified/<pipelineId>/` with atomic `promote` / `rollback`.
- **Supports both sequences and DAGs**:
  - **`SequencePipeline`** — ordered multi-step chains (e.g., `text-model-text`).
  - **`GraphPipeline`** — directed graphs with explicit upstream bindings (`inputDataBindings`), `pipeline_input` / `outputNodeName` boundaries, and iterative feedback loops (`feedbackKeys`), such as `vision-multimodel` (`image_preprocess` → `visionEncoder` + `textEmbedding` + `decoder` → decode).
  - **`VLM_DOCUMENT`** — end-to-end scanned/image-heavy PDF adapter that renders pages locally for VLM OCR.
- **Separates pipeline definitions from model weights**: Templates bind abstract role names (like `visionEncoder`, `textEmbedding`, `decoder`) to your chosen models at runtime — consuming existing `localPath` weights in place without mutating `kompile.project.json`.
- **Full lifecycle & structured diagnostics**: Supports `capabilities`, `validate`, `test` (read-only sample run), `create`/`update`, asynchronous `run`/`status`/`cancel`, and returns structured failure diagnostics (run ID, failing stage, exception chain, bounded stack trace).

---

## 2. How it works

```mermaid
flowchart LR
    AGENT["You / AI Agent\n(kompile chat, mcp-stdio, kompile pipeline)"] -->|"pipeline MCP tool\n(validate / test / run / cancel)"| POOL["Harness Pipeline Coordinator\n(startup, pooling, cancellation, cleanup)"]
    POOL -->|"isolated stdio / request-scoped worker"| PS["kompile-pipeline-serving\n(lib/kompile-pipeline-serving.jar)"]
    PS -->|"binds roles at runtime"| WEIGHTS["Model Artifacts\n(model_runtime / localPath / staged .sdz)"]
    PS -->|"immutable versions"| DEF["data/pipelines/unified/<id>/\n(active pointer + rollback history)"]
```

1. **Harness-managed isolated worker**: You never manage raw worker ports, subprocess flags, or classpaths manually. When you call `pipeline` (`test` or `run`), Kompile launches or reuses the installed `kompile-pipeline-serving` worker (`lib/kompile-pipeline-serving.jar` / `bin/kompile-pipeline-serving`), enforces timeouts and cancellation, and cleans up resources on shutdown.
2. **Upgrading takes effect on next worker recycle**: Installing a new `pipeline-serving` overlay stages the updated runtime immediately; any new pipeline requests use the new artifact (restart an active pooled worker if one is already running).
3. **Pure chat compositions need no tensor weights**: If your pipeline uses only `CHAT_MODEL` stages (1–100 stages over your configured Kompile chat providers for text, images, or PDFs), credentials resolve from your host chat config and no local tensor models are needed.

---

## 3. What it requires

| Requirement | Status | Details |
|---|---|---|
| **Kompile `cli-harness`** | **Required** | Provides `kompile install pipeline-serving`, `kompile pipeline`, and the `pipeline` MCP tool |
| **Java 21 runtime** | **Required** | Host JDK 21, Kompile-managed JDK, or `full` dist `runtime/` (standalone overlay sets `BUNDLE_RUNTIME=false`) |
| **Platform match** | **Automatic** | Published per OS/arch (`linux-x86_64`, `linux-arm64`, `macosx-arm64`, `windows-x86_64`) with CPU `nd4j-native` included (GPU acceleration via GPU `full` dist or `lib/backends/<backend>`) |
| **Model bindings (tensor pipelines only)** | **Conditional** | Local tensor pipelines (`text-model-text`, `vision-multimodel`, `VLM_DOCUMENT`) need model weights via `model_runtime` (`local-runtime` / Model Staging) or an existing `localPath` on disk. `CHAT_MODEL`-only pipelines require only a configured Kompile chat provider |
| **RAM / VRAM** | **Model-dependent** | Sized to the largest bound step in your pipeline (isolated inside the worker process so main harness memory stays bounded) |

---

## 4. Hands-on walkthrough

### Step 1: Install Pipeline Serving

```bash
# Install the standalone Pipeline Serving overlay (aliases: kompile-pipeline-serving, model-serving)
kompile install pipeline-serving

# Or install a pinned version / custom mirror / local JAR:
# kompile install pipeline-serving --version 0.1.0-rc.3
# kompile install pipeline-serving --local /path/to/kompile-pipeline-serving.jar
```

Verify the binary is staged:

```bash
bin/kompile-pipeline-serving --help
```

### Step 2: Discover available steps and templates from chat

Open `kompile chat` (or `kompile chat --web`) in your project directory and ask the agent in plain English:

> *"Activate the `crawl` tool group and call `pipeline action=capabilities` to show me the live step catalog and built-in templates."*

The agent reports available sequence/graph step types and built-in templates (`text-model-text`, `vision-multimodel`, `VLM_DOCUMENT`, and `CHAT_MODEL` compositions).

### Step 3: Validate and test a pipeline on sample data (read-only)

Before saving anything to disk, test a composition on a sample file:

> *"Build and validate a two-stage `CHAT_MODEL` sequence pipeline where stage 1 extracts key entities and dates from `./sample.pdf` (using `pipeline_input`) and stage 2 produces a concise executive brief. Run `pipeline action=test` on `./sample.pdf` so I can review the output first."*

If you have local vision/text models staged (`model_runtime` or `localPath`), you can test a local tensor pipeline the exact same way — e.g., binding `VLM_DOCUMENT` or `vision-multimodel` roles to your local weights.

### Step 4: Save, promote, run, and roll back safely

Once the test output looks right:

> *"Save that pipeline as `briefing-v1` (`action=create`), promote it as active (`action=promote`), and run it asynchronously on `./quarterly-report.pdf` (`action=run`). Track status until it finishes."*

- Immutable versions are stored under `data/pipelines/unified/briefing-v1/`.
- If a later edit (`action=update`) regresses quality, roll back atomically anytime with *"Roll back `briefing-v1` to the previous version (`action=rollback`)."*

---

## 5. Troubleshooting

- **`pipeline` tool reports companion not installed**: Run `kompile install pipeline-serving` (or `kompile install local-runtime` for full local model + pipeline support) and restart your chat/MCP session.
- **Updated `pipeline-serving` JAR not picked up immediately**: Stop or restart any existing pooled pipeline worker so the next `pipeline` request launches the newly staged artifact.
- **Stage failure on a tensor pipeline**: Read the structured diagnostic returned by `pipeline action=test` / `status` — it reports the exact failing stage name, bound model role, and exception chain without truncating root causes.

## Next steps

- **[Unified Pipelines Reference](../cli/pipelines.md)** — full `SequencePipeline`, `GraphPipeline`, `CHAT_MODEL`, and `model_runtime` contract
- **[Walkthrough: Model Staging (`:8090`)](./model-staging-walkthrough.md)** — download, convert, and optimize models bound by your pipelines
- **[Walkthrough: Local Runtime (`local-runtime`)](./local-runtime-walkthrough.md)** — pair `pipeline-serving` with hardware-matched local models and embeddings

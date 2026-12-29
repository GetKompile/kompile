# Local Models & the `local-runtime` Add-On

Kompile lets you run open-weight chat models, dense embeddings, rerankers, OCR/vision models, and local knowledge graph reasoning directly on your own CPU or GPU hardware — without forcing heavy model dependencies onto every machine.

By default, Kompile installs as a lightweight CLI and browser harness. When you want first-party local models and offline knowledge graphs on a machine, install the **`local-runtime`** add-on.

## In this section

| Order | Page | What It Covers |
|---|---|---|
| **1** | **Local Models & `local-runtime`** *(this page)* | Installing `local-runtime`, automatic hardware detection, `kompile local-models`, and local chat |
| **1B** | **[Complete Picture: Small Model + Knowledge Graph Decision Support](/getting-started/small-model-local-reasoning)** | End-to-end overview connecting a small local model to crawling, `.kgraph`, hybrid reasoning, proof traces, and Contextual Intelligence (`:8083`) |
| **2** | **[Embeddings, Serving & Pipelines](./workloads.md)** | How Kompile runs local embeddings, semantic memory, local chat serving, OCR/vision pipelines, and worker isolation |
| **2B** | **[Browser WebGPU Runner](./webgpu-browser-runner.md)** | Compiling `.sdz` models (`web-compile`) for in-browser WebGPU + WASM execution, direct-dequant `Q4_K_M`/`FP16` Layer 2 lowering, OPFS weight caching, and client/server diagnostics |
| **3** | **[Import, Optimization, Fine-Tuning & Abliteration](./model-engineering.md)** | Inline `model_runtime` MCP workflows, model optimization, quantization, PEFT fine-tuning, distillation, alignment, and abliteration |
| **4** | **[Model Staging](/model-staging/)** | Dedicated companion app (`:8090`) with browser UI, portable `.karch` archives, and `staging_*` MCP tools |
| **5** | **[Docker, GPU Compose & Mobile Harnesses](/getting-started/docker)** | Official `ghcr.io/getkompile/kompile` container images, Docker Compose GPU overlays (NVIDIA CUDA, AMD ZLUDA, Vulkan, CPU), and Android/iOS mobile phone harnesses |
| **6** | **[Kompile Companion Apps](/server/)** · **[Web UI](/server/web-ui)** | Full multi-persona workspace for teams and persistent search |

---

## Installing `local-runtime`

`local-runtime` is the hardware-accelerated companion add-on that enables local model serving, dense embeddings, offline document crawling, and local `.kgraph` hybrid reasoning.

### Check hardware detection & status

```bash
kompile install local-runtime --status
kompile local-models status
```

Kompile automatically detects your host hardware and reports the matched acceleration profile, whether `local-runtime` is installed, and whether Model Staging (`:8090`) is reachable.

### Install `local-runtime`

```bash
# Auto-detect host hardware and install the matching package
kompile install local-runtime

# Install from a configured mirror / S3 / R2 / local directory source
kompile install local-runtime --from-source <source-name>

# Or sync local-runtime directly from a paired peer over pinned TLS
kompile sync <peer> --artifacts local-runtime
```

With no extra flags, the installer picks the right hardware package automatically for your platform (NVIDIA GPU, Apple Silicon, AMD GPU, or CPU fallback). Once installed, `local-runtime` activates automatically on the next `kompile` run and unlocks five built-in capability groups:

| Capability Group | Features & MCP Tools Unlocked |
|---|---|
| **Local Models (`builtin.model`)** | First-party `kompile-local` chat serving, `model_runtime`, `subprocess_watchdog` |
| **Local Knowledge (`builtin.knowledge`)** | Dense embeddings + local hybrid semantic/lexical search: `knowledge_search`, `knowledge_status`, `rag_search`, `graph_search` |
| **Hybrid Reasoning & Graphs (`builtin.graph`)** | Local `.kgraph` knowledge graphs, ontologies, fuzzy types, and hybrid reasoning: `knowledge_graph`, `ask_graph_*`, `graph_reason`, `graph_reasoning_query`, `graph_psl`, `graph_bayes`, `graph_embeddings`, `graph_simulate`, `process_mining`, `graph_import`/`export` |
| **Offline Crawling (`builtin.crawl`)** | Local document ingestion & extraction (PDF, Office, email, Slack, Notion, Obsidian, ERP): `crawl_source`, `crawl_documents`, `crawl_discover`, `crawl_control`, `crawl_result` |
| **Pipelines (`builtin.pipeline`)** | Local multi-step ML & OCR/vision pipelines: `pipeline` |

> [!TIP]
> **Testing slim/remote-only mode without uninstalling:** Set `KOMPILE_CLI_REMOTE_ONLY=true` to temporarily disable local-runtime capabilities for a single session without removing the add-on.

---

## Managing local models (`kompile local-models`)

`kompile local-models` handles HuggingFace discovery, downloads, local cache inspection, standalone model servers, and peer-hosted models — with full browser parity in the Web Harness **`/#/models`** (**Models & Post-Training Studio**) tab:

![Kompile Web Harness Models and Post-Training Studio](/images/web-harness/models.png)

```bash
# 1. Search HuggingFace (defaults to GGUF-ready models; pass --no-gguf-only for all formats)
kompile local-models search "Qwen2.5-Coder" --limit 10

# 2. Download a model into your local cache
kompile local-models download Qwen/Qwen2.5-0.5B-Instruct-GGUF

# 3. Inspect locally cached models
kompile local-models list

# 4. Start, restart, or stop a persistent local model server
kompile local-models start Qwen/Qwen2.5-0.5B-Instruct-GGUF --port 8091 --max-prefill 16k --max-kv-cache 32k --prefill-chunk 2048
kompile local-models restart Qwen/Qwen2.5-0.5B-Instruct-GGUF
kompile local-models stop Qwen/Qwen2.5-0.5B-Instruct-GGUF

# Delegate serving to Model Staging (:8090)
kompile local-models start Qwen/Qwen2.5-0.5B-Instruct-GGUF --via-staging

# 5. Save per-model context and chunking limits
kompile local-models config Qwen/Qwen2.5-0.5B-Instruct-GGUF --max-prefill 16k --max-kv-cache 32k --prefill-chunk 2048

# 6. Remove a cached model
kompile local-models remove Qwen/Qwen2.5-0.5B-Instruct-GGUF --yes

# 7. Compile and serve a model for the in-browser WebGPU runner
kompile local-models web-compile <model-id|path.sdz> --output ~/.kompile/models/web/<name>/model.sdz --force
kompile local-models web-serve ~/.kompile/models/web/<name>/model.sdz --port 8088 --open
```

*(Pass `--json` to any `kompile local-models` command for machine-readable output.)*

### Where models are stored & gated HuggingFace repos

- **Default model cache**: `~/.cache/kompile/models/pipelines` and `~/.kompile/models`, plus project-local models under `<project>/data/models`.
- **Gated HuggingFace models**: Kompile reads tokens from `HF_TOKEN`, `HUGGING_FACE_HUB_TOKEN`, or a saved `huggingface` credential in `kompile auth`.

---

## Chatting with local models (`kompile-local`)

```bash
# Interactive setup wizard — pick "Kompile local model", choose a cached model,
# download directly from HuggingFace, or point at a local file/directory
kompile chat --setup

# Or launch directly against a cached local model
kompile chat --provider kompile-local --model Qwen/Qwen2.5-0.5B-Instruct-GGUF --local
```

### Shared GPU memory pooling & peer model sharing

- **Shared warm pool**: Chat turns, local subagents, and local crawls share a single warm local serving worker instead of loading duplicate copies into GPU memory, staying warm across back-to-back turns with a prompt-prefix cache.
- **Share a workstation GPU across your machines**: Run `kompile peer listen --allow-models` on your GPU workstation and pair your laptop over pinned TLS (`kompile peer pair <ip>`). Your laptop can then run local models remotely without downloading multi-gigabyte weights onto your laptop. See **[Connecting Peers & Remote Storage](../getting-started/peer-walkthroughs.md)**.

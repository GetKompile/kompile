# Embeddings, Serving & Pipelines

Kompile uses `local-runtime` for more than local chat — the same local model stack powers **dense embeddings, semantic memory, local LLM serving, OCR/vision pipelines, knowledge graph learning, and local fine-tuning**, all isolated into dedicated background workers so heavy workloads never stall the CLI or browser workspace.

---

## Worker isolation: keeping the CLI & browser UI responsive

Heavy model workloads never run directly inside the interactive CLI or web UI process. Each workload runs in an isolated background worker supervised by memory watchdogs, with per-run rotated logs under `~/.kompile/logs/subprocesses/`:

| Worker Role | What It Handles |
|---|---|
| **Local Chat Serving** | Local LLM inference behind a loopback endpoint (`127.0.0.1`) for `kompile-local` chat and `kompile local-models start` |
| **Dense Embeddings** | Persistent embedding worker for document crawls and hybrid retrieval |
| **Pipeline Serving** | Reusable local worker for multi-step document pipelines (OCR, vision-language extraction, classification) |
| **Graph & Reasoning Store** | Isolated vector and knowledge-graph reasoning store so graph queries do not compete for embedding memory |
| **Graph Learning** | Knowledge graph embedding (KGE) and probabilistic soft-logic rule weight learning during crawls |
| **Ingest & Indexing** | Document parsing, chunking, and index population |
| **Model Training** | Fine-tuning, distillation, alignment, and abliteration via Model Staging (`:8090`) |

---

## 1. Dense embeddings & hybrid retrieval

### Document crawls & search

When you crawl PDFs, spreadsheets, Office docs, Slack, Confluence, or codebases, Kompile routes text chunks through a persistent embedding worker:

- **Built-in dense encoders**: `bge-base-en-v1.5` (768-dim), BGE small/large, **BGE-M3** (multilingual, 8K context), **Arctic Embed L**, and **E5-base-v2**.
- **Cross-encoder rerankers**: MS MARCO MiniLM L-6 and L-12 rerank hybrid lexical + dense candidate sets for higher precision.
- **Persistent warmup cache**: First-run hardware optimizations are cached on disk (`~/.kompile/cache/`) so subsequent sessions start warm immediately.

### Persistent agent memory

Kompile's `memory` tool watches `.kompile/memory/`, `~/.kompile/memory/`, and external harness memory folders and ranks recalls in two tiers:

- **With `local-runtime`**: Uses local dense embeddings (`bge-base-en-v1.5`) for semantic recall across sessions.
- **Zero-surprise lazy startup**: Dense memory embeddings do **not** eagerly load at CLI startup unless explicitly requested or enabled via `KOMPILE_MEMORY_DENSE_AUTOSTART=true`.
- **Automatic lightweight fallback**: Without `local-runtime` (or with `KOMPILE_MEMORY_DENSE_ENABLED=false`), semantic recall seamlessly uses fast local lexical/TF-IDF scoring with zero heavy model load.

---

## 2. Local LLM serving

When you chat with `--provider kompile-local` or start a server with `kompile local-models start`:

- **Supported formats**: Consumes **GGUF** models directly alongside converted portable model packages (`.sdz`) and **ONNX** models.
- **Shared memory lease pool**: Chat turns, subagents, and crawls share one resident model instance rather than spawning duplicate GPU processes, with an idle keep-warm window and prompt-prefix caching.
- **Structured tool calling**: Supports streaming output, long-context KV caching, session continuation, and constrained JSON / tool-call decoding so local models reliably drive Kompile's MCP tools.

---

## 3. Folder-local pipelines, OCR & vision models (`model_runtime`)

Agents can acquire, convert, optimize, and run local models directly inside a project folder — **without starting any web server** — using the **`model_runtime`** and **`pipeline`** MCP tools:

| `model_runtime` Action | What It Does |
|---|---|
| `status` | Inspects the project's local model inventory under `<project>/data/models` |
| `bootstrap` / `import` | Acquires models from a configured source or registers an existing local model path |
| `convert` | Converts local **ONNX**, **TensorFlow/Keras**, **GGUF**, or **SafeTensors** weights into a portable local package with configurable precision (`fp32`, `fp16`, `bf16`, `fp8`, `int8`, `int4`) |
| `optimize` | Applies graph optimization presets (`FULL`, `BASIC`, `TRANSFORMER`, `GPU`, `NONE`) or explicit pass selections |

Once provisioned, multi-step pipelines (such as **Florence-2** OCR and vision-language extraction or document classifiers) execute automatically through reusable local workers.

---

## 4. Knowledge graph learning & model adaptation

Kompile runs both graph learning and model adaptation locally:

- **Knowledge Graph Embedding (KGE) & rule learning**: Trains link-prediction embeddings (TransE / RotatE) and soft-logic rule weights automatically during document crawl learning.
- **Fine-tuning, alignment, distillation & abliteration (via Model Staging `:8090`)**: Supports full fine-tuning, **8 PEFT methods** (LoRA, 4-bit QLoRA, AdaLoRA, DyLoRA, DoRA, IA³, Prompt Tuning, Prefix Tuning), Logit Knowledge Distillation, **6 alignment algorithms** (RLHF, DPO, KTO, ORPO, PPO, GRPO), and **training-free weight abliteration**. Promoted models hot-swap cleanly into active serving.

See **[Import, Optimization, Fine-Tuning & Abliteration](./model-engineering.md)** for full `model_runtime` and `staging_*` MCP tool workflows.

---

## Next steps

- **[Local Models & `local-runtime` Overview](/local-models/)** — installing `local-runtime`, `kompile local-models`, and peer GPU sharing
- **[Model Staging](/model-staging/)** — conversion, fine-tuning, and `:8090` companion serving
- **[Pipelines CLI](../cli/pipelines.md)** — building and running local pipelines

# Walkthrough: Model Staging (`:8090`)

**Model Staging** (`kompile-model-staging`) is Kompile's standalone model lifecycle companion running on port **`:8090`**. It handles downloading weights from HuggingFace, converting formats (`ONNX`, `TensorFlow`, `Keras`, `GGUF`/`GGML`, `SafeTensors`) into portable `.sdz` packages, optimizing and quantizing models, running PEFT fine-tuning/alignment/abliteration, serving an OpenAI-compatible `/v1/chat/completions` endpoint, and hot-promoting models to active workspaces.

Use it when you want a dedicated model-management server, web UI, and OpenAI-compatible inference endpoint — either standalone alongside `cli-harness` or paired with Crawl Manager (`:8082`) and `kompile-server` (`:8080`).

---

## 1. What it does

- **Managed staging lifecycle**: Tracks every model cleanly through `DOWNLOADING → CONVERTING → VALIDATING → READY → PROMOTING → COMPLETED` (with failed runs isolated in `.staging/failed/` with diagnostics).
- **Format conversion & optimization**: Converts `ONNX`, `TensorFlow`, `Keras`, `GGUF`/`GGML`, and `SafeTensors` models into portable `.sdz` packages with graph optimization (fusion, constant folding, memory reduction) and `INT8`/`UINT8`/`FP16`/`BF16` quantization.
- **OpenAI-compatible local inference**: Serves loaded models at `http://localhost:8090/v1/chat/completions` with streaming, speculative decoding, prompt templates, and cancellation.
- **Training, PEFT, alignment & abliteration**: Supports full fine-tuning, 8 PEFT adapters (LoRA, QLoRA, AdaLoRA, DyLoRA, DoRA, IA³, Prompt/Prefix Tuning), knowledge distillation, RLHF/DPO/KTO/ORPO/PPO/GRPO alignment, and training-free weight abliteration.
- **Web UI & MCP tools**: Manage staged models from the browser at `http://localhost:8090` or through `staging_*` MCP tools.

---

## 2. How it works

```mermaid
flowchart LR
    HF["HuggingFace / Local Weights\n(ONNX, GGUF, TF, Keras, SafeTensors)"] --> STG["Model Staging (:8090)\nWeb UI + MCP + OpenAI /v1"]
    STG -->|"23-pass GraphOptimizer\n& Quantization"| ART["Staged Artifacts\n(.sdz / .sdnb / .karch)"]
    STG -->|"TrainingSubprocessMain"| TRN["Isolated Training / PEFT\n& Abliteration Subprocess"]
    STG -.->|"optional HTTP hot-reload callback"| APP["kompile-server (:8080)\n& Crawl Manager (:8082)"]
    CLI["kompile chat / OpenAI Client"] -->|"POST /v1/chat/completions"| STG
```

1. **Standalone by default**: Model Staging runs independently on `:8090` with no requirement to run `kompile-server` (`:8080`). Leaving its Admin callback blank in `staging-settings.json` (or **Connections** in the UI) keeps it completely standalone.
2. **Hot-swap promotion when connected**: When paired with `kompile-server` (`:8080`) or Crawl Manager (`:8082`), promoting a model sends an HTTP callback so running services hot-swap weights in memory without restarting.
3. **Subprocess-isolated training**: Heavy fine-tuning, alignment, and compilation jobs execute in isolated subprocesses (`TrainingSubprocessMain`) with SSE log/metric streaming so the `:8090` control plane remains responsive.

---

## 3. What it requires

| Requirement | Status | Details |
|---|---|---|
| **Kompile CLI (`cli-harness`)** | **Required** | Provides `kompile install model-staging` and `kompile manage start kompile-model-staging` |
| **Disk space & memory** | **Model-dependent** | Plan for 2× the raw weight size during conversion (raw download + `.sdz`/`.sdnb` output) and memory matching your target model size |
| **Port `8090`** | **Default** | Override with `--port <port>` on install or start |
| **HuggingFace token (`HF_TOKEN`)** | **Optional** | Needed only for gated or private HuggingFace repositories |
| **`kompile-server` (`:8080`) / Crawl Manager (`:8082`)** | **Optional** | Only needed if you want promoted models hot-reloaded into server personas or referenced by Crawl Manager |

---

## 4. Hands-on walkthrough

### Step 1: Install Model Staging

```bash
# Install the standalone Model Staging companion (default port 8090)
kompile install model-staging

# Or specify a custom default port, version, or local exec JAR:
# kompile install model-staging --port 8090 --version 0.1.0-rc.3
# kompile install model-staging --local <path-to-bundle>
```

### Step 2: Start Model Staging on `:8090`

```bash
# Start via the installed launcher binary:
bin/kompile-model-staging
# Or via Kompile's service manager:
kompile manage start kompile-model-staging --port 8090
```

Verify the service is live:

```bash
kompile-model-staging list
```

Open **`http://localhost:8090`** in your browser to access the Model Staging web UI.

![Kompile Model Staging Dashboard](/images/sub-apps/staging-dashboard.png)

*Model Staging Dashboard (`/dashboard`): track total staged models, encoders, cross-encoders, and active role assignments (Embedding & Retrieval, Sparse Retrieval, Reranking, OCR Detection/Recognition, Table Extraction, Layout Analysis, and Document Classification).*

### Step 3: Download, convert, and list a model

![Kompile Model Staging Model Catalog](/images/sub-apps/staging-catalog.png)

*Model Catalog (`/catalog`): browse curated HuggingFace and GitHub encoders, rerankers, VLMs, and LLMs with one-click **Stage**, **Auto-Promote**, and **Auto-Optimization**.*

![Kompile Model Staging Model Converter](/images/sub-apps/staging-convert.png)

*Model Converter (`/convert`): convert ONNX, TensorFlow, or Keras models from a local path, file upload, staged model, or models directory into portable SameDiff (`.sdz`) bundles with conversion history tracking.*

```bash
# 1. Download an embedding model from HuggingFace
kompile-model-staging download \
  --source=huggingface \
  --repo=BAAI/bge-base-en-v1.5 \
  --format=onnx

# 2. Convert ONNX / TensorFlow / GGUF -> portable package (.sdz)
kompile-model-staging convert \
  --input=model.onnx \
  --output=model.sdz

# 3. Inspect all staged models and statuses
kompile-model-staging list
```

### Step 4: Serve and query via the OpenAI-compatible API (or pair with Crawl Manager)

Once an LLM is staged and loaded, query it from any OpenAI-compatible client or from Kompile chat:

```bash
curl http://localhost:8090/v1/chat/completions \
  -H "Content-Type: application/json" \
  -d '{
    "model": "qwen3-0.6b",
    "messages": [{"role": "user", "content": "Summarize why operator fusion and quantization improve local inference speed."}]
  }'
```

To use your staged embedding, OCR/VLM, or LLM models in **Crawl Manager (`:8082`)** or **Web Chat (`:8081`)**:
- Open **`http://localhost:8082/#/settings`** (Crawl Manager → Connections) or **`http://localhost:8081/#/settings`** (Web Chat → Model Staging Connection) and point `stagingUrl` to `http://localhost:8090` (or run `kompile config endpoints --staging-url http://localhost:8090`).

---

## 5. Troubleshooting

- **Conversion failed**: Inspect diagnostics in `.staging/failed/<modelId>/` and confirm you have enough free disk space for both source weights and converted `.sdz` shards.
- **401/403 downloading from HuggingFace**: Export `HF_TOKEN=<your-token>` before starting Model Staging for gated models.
- **Want zero-server local chat on a laptop?** If you only want to pull and chat with GGUF models without running `:8090`, use **[Local Runtime (`local-runtime`)](./local-runtime-walkthrough.md)** (`kompile local-models`) instead.

## Next steps

- **[Model Staging Full Reference](/model-staging/)** — full REST API, PEFT/alignment/abliteration workflows, `.karch` archives, and `staging_*` MCP tools
- **[Import, Optimization, Fine-Tuning & Abliteration](../local-models/model-engineering.md)** — 23-pass `GraphOptimizer` and training details
- **[Walkthrough: Pipeline Serving](./pipeline-serving-walkthrough.md)** — chain converted models into multi-step OCR, embedding, and extraction pipelines

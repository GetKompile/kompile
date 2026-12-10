# Model Staging

A model lifecycle service that handles the path from raw HuggingFace weights to production-ready deployment. Runs as a REST API on port **`:8090`** with its own Angular UI, or as a CLI tool. For lightweight CLI-first local model serving and the **`local-runtime`** companion overlay, see **[Local Models & `local-runtime`](../local-models/README.md)**.

## Install as a standalone companion

You can install Model Staging directly on top of a slim `cli-harness` install without installing the full server stack:

```bash
kompile install model-staging      # downloads model-staging-<os>-<arch>
bin/kompile-model-staging          # starts REST API + Angular UI on http://localhost:8090
```

See **[Modular Companion Apps Quickstart](../getting-started/companion-modules.md#model-staging-8090)** for options (`--port`, `--version`, `--url`, `--local`) and how it pairs with other companions.

### Cross-app interop (`/api/interop`)

Model Staging (`:8090`) participates in the exact same **[Kompile App Interop Framework](../architecture/app-interop-framework.md)** as the Web Harness (`:8081`), Contextual Intelligence (`:8083`), Coding Tools (`:8084`), and Crawl Manager (`:8082`):

- Registers in `InstanceRegistry` (`StagingInstanceRegistration`) and shares `service-endpoints.json` (`ServiceEndpointsConfigController`).
- Exposes `GET /api/interop/topology`, `GET /api/interop/apps/{appId}/health`, and `POST /api/interop/apps/{appId}/launch` through **`StagingInteropController`** delegating directly to `AppInteropRegistry` (`KompileAppId.MODEL_STAGING`), while keeping `StagingRequestSecurityFilter` (`X-Kompile-Staging-Request` / LAN token) as the single security boundary.
- Renders the shared peer-switcher bar (`app-interop-bar`) in the `:8090` Angular UI so users can jump to or 1-click launch Web Chat, Contextual Intelligence, or Coding Tools directly from Model Staging.

## The staging pipeline

Models pass through managed states:

```
DOWNLOADING -> CONVERTING -> VALIDATING -> READY -> PROMOTING -> COMPLETED
```

Failed models land in `.staging/failed/` with diagnostics.

```bash
# Download from HuggingFace
kompile-model-staging download \
  --source=huggingface \
  --repo=BAAI/bge-base-en-v1.5 \
  --format=onnx

# Convert: ONNX, TensorFlow, GGUF/GGML -> SameDiff (sharded .sdnb)
kompile-model-staging convert --input=model.onnx --output=model.sdz

# List registered models
kompile-model-staging list

# Promote a staged model to production
kompile-model-staging promote <modelId>
```

After promotion, the staging service sends an HTTP callback to the running kompile-server telling it to hot-swap the model in memory. No server restart needed.

## Local LLM inference

The staging service includes a full inference engine. Load a converted model and query it from any OpenAI client:

```bash
curl http://localhost:8090/v1/chat/completions \
  -H "Content-Type: application/json" \
  -d '{"model": "qwen3-0.6b", "messages": [{"role": "user", "content": "Hello"}]}'
```

Supports streaming, speculative decoding, prompt templates, text processing pipelines, and generation cancellation.

## Training, fine-tuning, alignment & abliteration

All training and model-editing workflows are backed by `TrainingSubprocessMain` and `AbliterationService` with JSONL dataset management, SSE log/metric streaming, and deployable artifact manifests:

- **Full fine-tuning & 8 PEFT methods**: LoRA, QLoRA (4-bit base / `ggml_qmatmul_lora`), AdaLoRA, DyLoRA, DoRA, IA³, Prompt Tuning, and Prefix Tuning, plus adapter weight merging.
- **Knowledge distillation**: Logit Knowledge Distillation (`LOGIT_KD`) with temperature-scaled KL divergence.
- **Post-training alignment**: RLHF, DPO, KTO, ORPO, PPO, and GRPO.
- **Training-free abliteration (`POST /api/abliteration/apply`)**: Computes or accepts refusal directions (`RefusalDirectionFinder`) with optional Winsorization and orthogonalizes matching weights (`WeightOrthogonalizer`) directly in SameDiff without a training loop.

## Graph compiler & 23-pass optimizer

SameDiff's 23-pass `GraphOptimizer` (cleanup, constant folding, algebraic simplification, attention/RMSNorm/SwiGLU/horizontal-MatMul/linear fusion, rematerialization, and `INT8`/`UINT8`/`FP16`/`BF16` quantization) plus Triton GPU compilation, graph/quantization comparison benchmarks, and async compilation jobs.

## 90+ MCP tools (SSE) & inline `model_runtime`

Model Staging exposes over **90 `staging_*` MCP tools** over SSE (`ModelStagingTool`) covering registry management, conversion, optimization, Triton compilation, training, PEFT, distillation, alignment, evaluation, LLM/VLM execution, and pipelines. For server-free folder-local import, conversion, and graph optimization directly inside `kompile chat`, use the inline `model_runtime` MCP tool.

See **[Model Import, Optimization, Fine-Tuning & Abliteration](../local-models/model-engineering.md)** for the complete pass catalog, PEFT/alignment/abliteration reference, and inline harness examples.

## Kompile Archives (.karch)

Versioned bundles of pre-converted models for redistribution and offline installation. Each archive contains a manifest with checksums, compatibility ranges, and model metadata.

```bash
kompile-model-staging archive export --output=models-v1.karch
kompile-model-staging archive import --input=models-v1.karch
```

Remote catalogs at GitHub Releases and kompile.ai are checked every 24 hours for updates.

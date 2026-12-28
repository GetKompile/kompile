# Model Staging

Model Staging is an optional companion app (`:8090`) that manages the full local model lifecycle — downloading raw weights from HuggingFace, converting and optimizing models, fine-tuning or aligning them, and serving them locally with zero manual environment setup. For lightweight CLI-first local model serving, see **[Local Models & `local-runtime`](/local-models/)**.

## Install as a standalone companion

Install Model Staging directly onto an existing Kompile CLI install:

```bash
kompile install model-staging
kompile web --app model-staging    # starts the Model Staging UI on http://localhost:8090
```

See **[Modular Companion Apps Quickstart](../getting-started/companion-modules.md#model-staging-8090)** for launch options and pairing with other companions.

### Companion app switching

Model Staging (`:8090`) integrates cleanly with Web Harness (`:8081`), Contextual Intelligence (`:8083`), Coding Tools (`:8084`), and Crawl Manager (`:8082`). The top navigation bar lets you inspect companion health and launch or jump straight to your other open Kompile workspaces with one click.

![Kompile Model Staging Dashboard](/images/sub-apps/staging-dashboard.png)

*Model Staging Dashboard (`/dashboard`): inspect total staged models, encoders, cross-encoders, and active role assignments across retrieval, reranking, OCR, table extraction, and document classification.*

![Kompile Model Staging Model Catalog](/images/sub-apps/staging-catalog.png)

*Model Catalog (`/catalog`): browse curated HuggingFace and GitHub models with one-click **Stage**, **Auto-Promote**, and **Auto-Optimization**.*

![Kompile Model Staging Model Converter](/images/sub-apps/staging-convert.png)

*Model Converter (`/convert`): convert ONNX, TensorFlow, or Keras models into portable SameDiff (`.sdz`) bundles with conversion job tracking.*

## The staging lifecycle

Models progress through tracked lifecycle states:

```text
DOWNLOADING -> CONVERTING -> VALIDATING -> READY -> PROMOTING -> COMPLETED
```

If any stage fails, diagnostics are recorded in `.staging/failed/` so you can inspect the error without corrupting active models.

```bash
# Download weights from HuggingFace
kompile-model-staging download \
  --source=huggingface \
  --repo=BAAI/bge-base-en-v1.5 \
  --format=onnx

# Convert ONNX, TensorFlow, or GGUF weights into a portable Kompile model package
kompile-model-staging convert --input=model.onnx --output=model.sdz

# List registered models
kompile-model-staging list

# Promote a validated model to active serving (hot-swaps with zero restart)
kompile-model-staging promote <modelId>
```

## Local OpenAI-compatible serving

Load any staged model in the browser UI or CLI and connect any OpenAI-compatible chat client to `http://localhost:8090/v1`, supporting streaming output, speculative decoding, prompt templates, and cancellation.

## Fine-tuning, distillation, alignment & abliteration

All training and model-adaptation workflows can be launched and monitored from the Model Staging browser UI or via MCP tools, with live loss/metric streaming and dataset management:

- **Full fine-tuning & parameter-efficient fine-tuning (PEFT)**: LoRA, 4-bit QLoRA, AdaLoRA, DyLoRA, DoRA, IA³, Prompt Tuning, and Prefix Tuning, plus adapter merging.
- **Knowledge distillation**: Logit distillation with temperature-scaled KL divergence from a larger teacher to a compact student model.
- **Post-training alignment**: RLHF, DPO, KTO, ORPO, PPO, and GRPO.
- **Training-free abliteration**: Estimates refusal directions from contrast prompt pairs (with optional outlier clamping) and orthogonalizes target weight projections without running a full training loop.

## Graph optimization & quantization

Built-in optimization passes simplify and fuse model operations (constant folding, algebraic simplification, attention and feed-forward fusion, memory rematerialization) alongside `INT8`, `UINT8`, `FP16`, and `BF16` quantization and side-by-side accuracy/latency comparison benchmarks.

## MCP tools for model management

Model Staging exposes dedicated `staging_*` MCP tools covering registry management, conversion, optimization, training, PEFT, distillation, alignment, evaluation, and serving. For server-free project-local model import and conversion directly inside `kompile chat`, use the `model_runtime` MCP tool.

See **[Import, Optimization, Fine-Tuning & Abliteration](../local-models/model-engineering.md)** for full workflows and harness examples.

## Portable Model Archives (`.karch`)

Package pre-converted models into versioned, checksum-verified `.karch` bundles for offline redistribution or sharing across machines:

```bash
kompile-model-staging archive export --output=models-v1.karch
kompile-model-staging archive import --input=models-v1.karch
```

# Model Import, Optimization, Fine-Tuning & Abliteration

Kompile's local model stack supports the full model lifecycle directly from the harness — **multi-format import**, **graph optimization & quantization**, **full fine-tuning & 8 parameter-efficient fine-tuning (PEFT) methods**, **knowledge distillation**, **6 post-training alignment algorithms**, and **training-free weight abliteration**.

You can drive these capabilities through **two complementary surfaces**:

| Surface | Best For | Requires Companion App? | Entry Points |
| --- | --- | --- | --- |
| **Inline Harness MCP + `local-runtime`** | Fast folder-local model acquisition, format conversion, graph optimization, quantization, and OCR/vision pipelines directly inside `kompile chat` or MCP stdio | **No** | `model_runtime` (`status`, `bootstrap`, `import`, `convert`, `optimize`), `pipeline`, `kompile-model` CLI |
| **Model Staging (`:8090`)** | Full training jobs, PEFT adapter creation/merging, distillation, alignment, abliteration, evaluation suites, `.karch` archives, and zero-downtime hot-swap promotion | Yes (`kompile install model-staging`) | Model Staging browser UI (`:8090`) and `staging_*` MCP tools |

---

## 1. Inline model engineering in the CLI harness (`model_runtime`)

When `local-runtime` is installed, agents in `kompile chat` or external MCP clients can inspect, acquire, convert, and optimize models inside the active project folder (`<project>/data/models`) with **zero server setup** using `model_runtime`:

| `model_runtime` Action | What It Does |
| --- | --- |
| `status` | Lists ready local model artifacts and runtime readiness in `<project>/data/models` |
| `bootstrap` | Downloads and provisions configured model artifacts |
| `import` | Acquires a model from a remote source or registers an existing `localPath` |
| `convert` | Converts local **ONNX**, **TensorFlow**, **Keras**, **GGUF**, or **SafeTensors** files into a portable `.sdz` package |
| `optimize` | Runs graph optimization profiles, explicit passes, quantization, `.backup` safety, and `dryRun` preview |

### Example conversational workflows in `kompile chat`

> **Convert a GGUF model keeping compact INT4 weights:**
> *"Use `model_runtime` to convert `./weights/qwen3-4b-q4.gguf` into `data/models/qwen3-4b.sdz` with `weightDtype=int4`."*

> **Optimize an imported encoder with the Transformer profile:**
> *"Preview a `TRANSFORMER` optimization pass (`dryRun=true`) on `data/models/bge-base.sdz` using `model_runtime`, then write the optimized package to `data/models/bge-base-opt.sdz`."*

### Direct CLI equivalents

```bash
# Convert ONNX / TensorFlow / Keras / GGUF / SafeTensors -> portable package (.sdz)
kompile-model convert -i ./model.onnx -o ./model.sdz
kompile-model convert -i ./qwen.gguf -o ./qwen.sdz --weight-dtype int4

# Optimize a local model package (creates .backup by default) or write to a new file
kompile-model optimize -i ./model.sdz -o ./model-opt.sdz --profile TRANSFORMER --max-iterations 3

# Dry-run pass preview or select exact passes + quantization
kompile-model optimize -i ./model.sdz --passes ATTENTION_FUSION,NORMALIZATION_FUSION,ACTIVATION_FUSION --dry-run
kompile-model optimize -i ./model.sdz -o ./model-int8.sdz --profile FULL --quantization-type int8
```

---

## 2. Multi-format import & storage precision

Kompile imports models from major open ecosystems into a unified portable package format (`.sdz`), auto-detecting formats from file extensions or `--format`:

| Input Format | Extensions / Sources | Notes |
| --- | --- | --- |
| **ONNX** | `.onnx` | Ideal for dense encoders, rerankers, vision, and custom models |
| **GGUF / GGML** | `.gguf`, `.ggml` | Configurable `weightDtype` (`fp32`, `fp16`, `bf16`, `fp8`, `fp8_e5m2`, `int8`, `int4`) |
| **SafeTensors** | `.safetensors` | Direct HuggingFace weight import without arbitrary deserialization |
| **TensorFlow** | `.pb`, checkpoints | Frozen graph import |
| **Keras** | `.h5`, `.keras` | Sequential and functional model import |
| **HuggingFace & `.karch`** | Repo IDs / `.karch` bundles | Resumable downloads (`kompile local-models download`) and checksum-verified offline `.karch` archives |

### Choosing `weightDtype` for GGUF imports

- **`fp16` *(default)*** / **`bf16`** / **`fp32`** / **`fp8`** / **`fp8_e5m2`** — dense weights at conversion time.
- **`int4`** / **`int8`** — keeps packed quantized blocks intact to cut GPU memory usage and enable low-memory 4-bit QLoRA adapter training.

---

## 3. Graph & model optimization

Both inline `model_runtime action=optimize` and Model Staging (`staging_optimize_model` / `staging_compiler_optimize`) support named optimization profiles and individual passes:

### Built-in optimization profiles (`--profile`)

| Profile | Intended Use |
| --- | --- |
| `NONE` | No passes (baseline / validation) |
| `BASIC` | Cleanup, constant folding, and algebraic simplification |
| `TRANSFORMER` | Cleanup + simplification + attention, normalization, activation, parallel matrix-multiply, and linear layer fusions |
| `GPU` | Transformer/fusion stack plus GPU-targeted layout optimizations |
| `FULL` | Complete default optimization stack across multiple convergence iterations (`maxIterations`) |

### Optimization pass categories

| Category | Pass IDs | What They Do |
| --- | --- | --- |
| **Cleanup & Folding** | `UNUSED_FUNCTION`, `CONSTANT_FUNCTION`, `IDENTITY_FUNCTION`, `REDUNDANCY_ELIMINATION`, `COMMON_SUBEXPRESSION_ELIMINATION` | Prunes dead subgraphs, pre-evaluates constant expressions, strips no-op ops, and deduplicates identical calculations |
| **Algebraic Simplification** | `BROADCAST_ELIMINATION`, `REORDERING`, `ALGEBRAIC`, `PEEPHOLE`, `ARITHMETIC_CHAIN`, `STRENGTH_REDUCTION`, `CONCAT_SPLIT`, `SELECT_WHERE` | Simplifies arithmetic identities ($x+0$, $x \cdot 1$, $x^2$, reciprocal multiplication), folds chains, and flattens nested splits/concats |
| **Transformer & Operator Fusion** | `SHAPE_FUNCTION`, `ATTENTION_FUSION`, `HORIZONTAL_FUSION`, `MATMUL_CHAIN`, `ACTIVATION_FUSION`, `NORMALIZATION_FUSION`, `LINEAR_FUSION`, `REMATERIALIZATION` | Fuses multi-head attention, merges parallel matrix multiplies sharing an input, fuses SwiGLU/RMSNorm/linear layers, and shortens peak memory lifetimes |
| **Quantization & Hardware** | `QUANTIZATION`, `CUDNN_FUNCTION` | Compresses weights to `INT8`, `UINT8`, `FLOAT16`, or `BFLOAT16` and enables hardware-accelerated kernels |

In **Model Staging (`:8090`)**, you can inspect model op counts and memory footprint (`staging_get_graph_info`), compare optimized vs. baseline graphs (`staging_compare_graphs`) or precision variants (`staging_compare_models`), and save compiled packages (`staging_save_compiled_graph`).

---

## 4. Fine-tuning & parameter-efficient fine-tuning (8 PEFT methods)

Fine-tuning runs inside an isolated background worker with JSONL dataset management, configurable learning-rate schedules, and live metric streaming:

| Method | ID | Conceptual Summary |
| --- | --- | --- |
| **Full Fine-Tuning** | `finetune` | Updates all trainable model weights end-to-end on JSONL datasets |
| **LoRA** | `LORA` | Learns low-rank update matrices $\Delta W = B A$ over frozen projection weights |
| **QLoRA** | `QLORA` | Trains LoRA adapters over frozen 4-bit quantized weights for low-memory fine-tuning |
| **AdaLoRA** | `ADALORA` | Dynamically reallocates rank budget across layers by parameter importance during training |
| **DyLoRA** | `DYLORA` | Trains nested LoRA ranks simultaneously so serving can choose rank dynamically |
| **DoRA** | `DORA` | Decomposes weight updates into magnitude and direction components |
| **IA³** | `IA3` | Learns compact element-wise rescaling vectors over inner activations |
| **Prompt Tuning** | `PROMPT_TUNING` | Prepends trainable continuous soft-prompt tokens with all base weights frozen |
| **Prefix Tuning** | `PREFIX_TUNING` | Prepends trainable key/value prefix vectors to each transformer layer |

After training an adapter, merge weights cleanly into a standalone artifact with `staging_merge_peft_weights`, inspect trainable parameter ratios with `staging_get_peft_info`, and promote with zero downtime (`staging_promote_model`).

---

## 5. Knowledge distillation & post-training alignment

### Logit knowledge distillation

Transfers capability from a larger teacher model to a compact student model (`LOGIT_KD`) by minimizing temperature-scaled Kullback–Leibler (KL) divergence between teacher and student output distributions, controlled via `staging_start_distillation`, `staging_get_distillation_job`, and `staging_cancel_distillation`.

### Post-training alignment (6 algorithms)

Controlled via `staging_start_alignment` and `staging_list_alignment_algorithms`:

| Algorithm | Family | Typical Use |
| --- | --- | --- |
| **DPO** | Direct Preference Optimization | Aligning preference pairs (`chosen` vs. `rejected`) without a separate reward model |
| **ORPO** | Odds Ratio Preference Optimization | Single-stage supervised fine-tuning + preference alignment without a reference model |
| **KTO** | Kahneman–Tversky Optimization | Training from binary thumbs-up / thumbs-down feedback without paired completions |
| **GRPO** | Group Relative Policy Optimization | Reasoning and verifiable-reward reinforcement learning using group-normalized rewards |
| **PPO** | Proximal Policy Optimization | Policy-gradient reinforcement learning against a reward signal |
| **RLHF** | Reinforcement Learning from Human Feedback | Reward-model-guided alignment loop |

---

## 6. Training-free model editing & abliteration

Kompile supports **training-free weight orthogonalization (abliteration)** in Model Staging (`:8090`) to adjust specific behavioral or refusal directions **without running gradient-based training**:

1. **Estimate candidate directions**: Compute a mean-difference direction vector $\hat{r}$ from contrastive prompt activation sets (harmful vs. harmless prompts) across target layers, or supply explicit direction vectors.
2. **Select & stabilize directions**: Rank candidate layers by separation strength with optional outlier clamping (Winsorization) and a configurable ablation strength $\alpha \in [0, 1]$.
3. **Orthogonalize projection weights**: Project out the selected direction from target weight matrices:
   $$W' = W - \alpha \, \hat{r}\hat{r}^{\top} W$$
4. **Emit a verifiable artifact**: Saves the edited model alongside a structured manifest recording applied directions and modified layers so it can be evaluated and promoted through the same staging lifecycle.

---

## 7. Evaluation, hot-swap promotion & MCP integration

- **Evaluation suites**: Run built-in evaluation presets and custom metric checks (`staging_evaluate_model`, `staging_list_evaluation_metrics`) before promoting any converted, optimized, fine-tuned, aligned, or abliterated model.
- **Hot-swap promotion**: Promoting a model (`staging_promote_model` or `kompile-model-staging promote <modelId>`) updates active serving cleanly without restarting your workspace.
- **Using from chat**: Use `model_runtime` and `pipeline` directly in `kompile chat` for folder-local work, or register Model Staging (`http://localhost:8090`) via **[Custom MCP Servers](/mcp/custom-servers)** to invoke the full `staging_*` tool catalog from chat.

## Related pages

- **[Local Models & `local-runtime`](/local-models/)** — installing `local-runtime`, `kompile local-models`, and peer GPU sharing
- **[Embeddings, Serving & Pipelines](./workloads.md)** — worker isolation, dense embeddings, local LLM serving, and OCR/vision pipelines
- **[Model Staging](/model-staging/)** — `:8090` staging lifecycle, OpenAI-compatible serving, and `.karch` archives
- **[MCP Tool Reference](/mcp/tools)** — complete catalog of Kompile harness MCP tools

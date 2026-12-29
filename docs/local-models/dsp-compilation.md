# How Compilation & `local-runtime` Work

When you install Kompile's **`local-runtime`**, your models don't just run step by step through a generic interpreter — Kompile automatically optimizes and compiles them for your specific GPU, CPU, or NPU using **DynamicShapePlan (DSP)**, its built-in graph compiler.

This page explains **how DSP analyzes and compiles graphs** (segments, islands, and op traits), **how graph-level primitives lower across native and compiled backends**, **how Kompile mixes backends inside the same model for speed**, **how the multi-tier DSP cache keeps startups fast**, and **which backends run automatically on each operating system**.

> [!TIP]
> Ready to install and run models right away? Start with **[Local Models & `local-runtime`](/local-models/)** or **[How the Local Runtime Works](./runtime-architecture.md)**.

---

## Why Compiling Models Matters

Running modern AI models — generating tokens one by one, embedding batches of documents, parsing scanned PDFs, or fine-tuning locally — executes the same model structure thousands of times while input sizes vary from request to request.

Running those operations one by one hits three walls:

1. **Memory bottlenecks:** Each layer writes its output to GPU or system memory only for the next layer to immediately read it back. During text generation, waiting on memory bandwidth is usually what limits your tokens per second.
2. **CPU overhead between steps:** Launching hundreds of tiny individual operations for every token leaves your GPU waiting on the CPU.
3. **Repeated memory allocation:** Creating and discarding temporary workspace memory on every step wastes time and inflates peak memory usage.

DSP removes all three bottlenecks automatically — while still supporting variable input sizes and local fine-tuning.

---

## 1. How DSP Works: Phases, Segments, Islands & Op Traits

Rather than requiring fixed input sizes compiled ahead of time, DSP adapts to your real workload in three stages:

```text
  1. Observe (Warmup)
     Runs initial steps normally to observe real input shapes
     (such as batch size and prompt length).
                        │
                        ▼
  2. Freeze, Partition & Compile
     Uses op traits to fold constants, partition the graph into
     segments and compiled islands, plan memory reuse, and lower
     each region to the fastest backend on your machine.
                        │
                        ▼
  3. Replay at Full Speed
     Executes fused kernels, vendor math primitives, and captured
     device graphs with minimal CPU overhead — re-optimizing
     automatically if input sizes drift significantly.
```

### Op Traits: How DSP Knows What Is Safe to Optimize

Every operation in a model carries graph-level **op traits** that describe how it behaves without hardcoding backend rules:

- **Computation family:** Whether an op is an elementwise transform, reduction, matrix contraction, layout/view change, or composite block (like normalization or attention).
- **Shape behavior:** Whether output sizes depend only on input shapes (safe to freeze and pre-plan) or on runtime tensor values (requiring dynamic shape checks).
- **State & side effects:** Whether an op is purely functional or updates persistent state in place (such as writing new keys and values into a KV cache). Stateful ops are never re-run twice or silently retried mid-step.
- **Device & host requirements:** Whether an op can stay completely on the GPU/NPU or requires host coordination.

### Segments & Compiled Islands

Real models rarely fit into a single monolithic kernel — they mix normalizations, activations, quantized matrix multiplications, KV-cache updates, and occasional uncommon ops. DSP handles this cleanly by partitioning the graph into **segments** and **islands**:

```text
  [ Input ]
      │
      ▼
  ┌──────────────────────────────┐
  │ Fused Segment (Compiled)     │  RMSNorm + SiLU + elementwise chain → 1 fused kernel
  └──────────────┬───────────────┘
                 ▼
  ┌──────────────────────────────┐
  │ Vendor Math Gap              │  Matrix multiply → cuBLAS / oneDNN / MIOpen
  └──────────────┬───────────────┘
                 ▼
  ┌──────────────────────────────┐
  │ Compiled Island + Native Op  │  Unsupported op stays native without breaking
  │ (Mixed Execution)            │  fusion before or after it
  └──────────────┬───────────────┘
                 ▼
  ┌──────────────────────────────┐
  │ Stateful Step (KV Update)    │  Runs in place once per token, never duplicated
  └──────────────────────────────┘
                 │
                 ▼
    Captured & Replayed Together on the Device (e.g., CUDA Graphs / Vulkan Command Buffer)
```

- **Segments** group contiguous fusible operations into one compiled unit so intermediate values stay in fast on-chip memory instead of touching global VRAM or RAM.
- **Islands** prevent a single unsupported op from ruining performance for the entire layer: if a graph compiler (such as OpenVINO or oneDNN Graph) handles 95% of a transformer block, DSP compiles the supported stretches as **compiled islands** and cleanly interleaves native or vendor-library ops for the remaining 5%.
- **Replay capture** stitches fused segments and vendor math calls together into a single device-side replay graph so steady-state token generation runs with minimal CPU involvement.

---

## 2. Graph-Level Primitives, Lowering & Native vs. Compiled Ops

Instead of re-writing hundreds of operations separately for every GPU, CPU, and NPU, Kompile expresses operations using a small, composable set of **graph-level primitives**:

- **Scalar primitives:** Pointwise arithmetic, math functions, comparisons, and masking.
- **Tensor primitives:** Elementwise maps, ordered reductions, matrix contractions, layout/reshape/slice/index movement, fills, and random generation.
- **Composite graphs:** Higher-level blocks (such as Softmax, LayerNorm, RMSNorm, or attention) composed out of simpler primitives in exact reference order — so backward passes for fine-tuning derive cleanly alongside forward passes.

### How Lowering Works

**Lowering** translates those graph-level primitives into whatever representation a target accelerator executes fastest:

```text
             Graph-Level Primitives (Maps · Reductions · Contractions · Movement)
                                           │
                      Capability Matching & Backend Selection
                                           │
         ┌─────────────────────────────────┼─────────────────────────────────┐
         ▼                                 ▼                                 ▼
  Kernel-Level Lowering           Graph-Level Lowering            Vendor Delegation
  Fuses chains of primitives      Hands multi-op islands to       Maps heavy contractions,
  into single GPU/CPU kernels     vendor graph compilers          convolutions & norms to
  (Triton, Vulkan, GPU JIT,       (OpenVINO, MLX, oneDNN          peak vendor libraries
   CPU Compiler, Hexagon)          Graph, TPU, NNAPI)              (cuBLAS, cuDNN, MIOpen,
                                                                    oneDNN, Accelerate, ACL)
```

### Native Ops vs. Compiled Ops

| Dimension | Native Ops | Compiled Ops (Lowered) |
|---|---|---|
| **How they run** | Execute one operation at a time on the host CPU or GPU | Fuse multiple operations into a single compiled kernel or vendor graph island |
| **Memory traffic** | Every op reads inputs from memory and writes outputs back to memory | Intermediate results stay in fast registers or on-chip shared memory |
| **Launch overhead** | One CPU dispatch per operation | One launch per fused segment — or one replay for an entire captured graph |
| **Warmup cost** | Zero — runs immediately on the first call | Short one-time compile per new shape profile, then instant from the DSP cache |
| **Accuracy role** | **The numerical reference oracle** (defines exact math and reduction order) | **Matches native accuracy** (including ordered floating-point reductions) |
| **Best suited for** | First-step warmup, uncommon or host-interactive ops, and debugging parity | Hot decode loops, embeddings, vision/OCR backbones, and iterative training |

---

## 3. Mixing Backends Depending on What Is Faster

No single compiler or vendor library is fastest for every operation in a neural network. Rather than forcing an entire model onto one backend, DSP **mixes backends across segments and islands inside the same model** based on hardware capabilities and speed:

- **On NVIDIA GPUs:** Fused normalization, activation, and elementwise chains compile through **Triton** (keeping intermediates on-chip); large dense matrix multiplications delegate to **cuBLAS**; specialized convolutions or attention primitives delegate to **cuDNN**; and the mixed sequence is captured together into a **CUDA Graph** so it replays as one unit.
- **On AMD & Intel GPUs:** Fusible segments compile through **Triton (AMD / Intel)** or **Vulkan / Level Zero** compute shaders, while heavy math delegates to **ROCm / MIOpen** or vendor primitives.
- **On CPUs:** Broad transformer subgraphs lower into **OpenVINO** (Intel x86) or **oneDNN Graph** islands; operations outside those libraries lower through the **CPU compiler** or **Arm Compute Library**; quantized LLM weights route directly to optimized quantized matrix math; and rare ops fall back seamlessly to **native ops** between islands — all sharing one unified CPU thread pool.
- **On Apple Silicon & Mobile:** **MLX / Metal** handles unified-memory GPU graphs alongside **Apple Accelerate / MPS** on Mac, while Android combines **Vulkan** (GPU), **Hexagon / NNAPI** (NPU), and **Arm Compute Library** (CPU).
- **Automatic priority + per-op routing:** Each segment is matched against what the active hardware actually supports (data types, vector/matrix units, on-chip memory limits) and assigned to the highest-priority backend that delivers the fastest execution for that op family — with automatic fallback if a backend declines a segment before execution starts.

---

## 4. Core Optimizations & the Multi-Tier DSP Cache

### Optimizations Working Behind the Scenes

| Optimization | What It Does | What You Notice |
|---|---|---|
| **Operator Fusion** | Combines chains of math steps into one compiled program so intermediate values stay in fast on-chip memory | **Higher tokens/sec** — dramatically less time spent reading and writing GPU or system memory |
| **Whole-Graph Replay** | Captures fused segments and vendor math calls into a single replayable device graph | **Lower latency** — your GPU stays busy instead of waiting on per-token CPU launches |
| **Smart Memory Reuse** | Automatically reuses memory between layers as soon as intermediate results are no longer needed | **Lower peak memory** — larger models and longer contexts fit on consumer hardware without slowdowns |
| **Skipping Redundant Work** | Folds constant subgraphs once at freeze time and strips unnecessary format conversions between layers | **Less wasted compute** — constant and shape overhead disappears during generation |
| **Batched Execution & Speculative Decoding** | Batches compatible matrix operations together and verifies multi-token speculative predictions in a single pass | **Faster generation** without changing output quality |
| **Accurate by Default** | Preserves reference precision and calculation order unless you explicitly opt into approximations | **Reliable embeddings and outputs** — compiled runs match standard execution instead of silently degrading quality |

### The Multi-Tier DSP Cache

Compiling fused kernels and analyzing graphs takes a few seconds the very first time a model and shape profile run. Kompile amortizes that cost to nearly zero across restarts with a **multi-tier persistent disk cache**:

```text
  Tier 0: DSP Plan Cache
  Stores the analyzed graph plan (segments, islands, op traits, and memory reuse layout)
  so restarts skip graph analysis completely.
                         │
                         ▼
  Tier 1: Compiled Kernel & Graph Cache
  Stores compiled GPU/CPU programs (Triton GPU binaries, JIT kernels, Vulkan shaders,
  and compiled CPU/OpenVINO graphs) keyed by shape and hardware profile.
                         │
                         ▼
  Tier 2: Driver Pipeline Cache
  Persists device-specific driver pipelines (such as Vulkan graphics/compute pipelines)
  so subsequent startups skip driver-level compilation as well.
```

- **Warmup once, fast thereafter:** The first run after installing or updating Kompile compiles and populates the cache; every subsequent run loads directly from disk in milliseconds.
- **Automatic invalidation:** Cache entries are fingerprinted against the installed runtime and hardware profile, so updating Kompile or your GPU driver automatically refreshes cached binaries without risking stale artifacts.
- **Bounded & cleanable:** Disk usage is capped automatically with least-recently-used eviction, and you can inspect or clear caches safely anytime with `kompile gc`.

---

## 5. Per-OS Backend Map

Kompile detects your operating system and hardware automatically and selects the strongest available backend chain from left to right:

<div class="kompile-os-grid">

  <div class="kompile-os-card">
    <div class="kompile-os-header">
      <span class="kompile-os-title">Linux</span>
      <span class="kompile-os-arch">x86_64 &amp; ARM64</span>
    </div>
    <div class="kompile-os-rows">
      <div class="kompile-os-row">
        <span class="kompile-hw-label">NVIDIA GPU</span>
        <div class="kompile-chain">
          <span class="kompile-pill primary">Triton</span>
          <span class="kompile-arrow">→</span>
          <span class="kompile-pill">CUDA Graphs &amp; cuBLAS/cuDNN</span>
          <span class="kompile-arrow">→</span>
          <span class="kompile-pill muted">Native</span>
        </div>
      </div>
      <div class="kompile-os-row">
        <span class="kompile-hw-label">AMD GPU</span>
        <div class="kompile-chain">
          <span class="kompile-pill primary">Triton (AMD) &amp; ROCm</span>
          <span class="kompile-arrow">→</span>
          <span class="kompile-pill">Vulkan</span>
          <span class="kompile-arrow">→</span>
          <span class="kompile-pill muted">Native</span>
        </div>
      </div>
      <div class="kompile-os-row">
        <span class="kompile-hw-label">Intel GPU</span>
        <div class="kompile-chain">
          <span class="kompile-pill primary">Intel Triton</span>
          <span class="kompile-arrow">→</span>
          <span class="kompile-pill">Level Zero</span>
          <span class="kompile-arrow">→</span>
          <span class="kompile-pill">Vulkan</span>
        </div>
      </div>
      <div class="kompile-os-row">
        <span class="kompile-hw-label">x86_64 CPU</span>
        <div class="kompile-chain">
          <span class="kompile-pill primary">OpenVINO</span>
          <span class="kompile-arrow">→</span>
          <span class="kompile-pill">oneDNN</span>
          <span class="kompile-arrow">→</span>
          <span class="kompile-pill">CPU Compiler</span>
          <span class="kompile-arrow">→</span>
          <span class="kompile-pill muted">Native</span>
        </div>
      </div>
      <div class="kompile-os-row">
        <span class="kompile-hw-label">ARM64 CPU</span>
        <div class="kompile-chain">
          <span class="kompile-pill primary">Arm Compute Library</span>
          <span class="kompile-arrow">→</span>
          <span class="kompile-pill">oneDNN</span>
          <span class="kompile-arrow">→</span>
          <span class="kompile-pill">CPU Compiler</span>
        </div>
      </div>
    </div>
  </div>

  <div class="kompile-os-card">
    <div class="kompile-os-header">
      <span class="kompile-os-title">macOS</span>
      <span class="kompile-os-arch">Apple Silicon &amp; Intel</span>
    </div>
    <div class="kompile-os-rows">
      <div class="kompile-os-row">
        <span class="kompile-hw-label">Apple Silicon GPU</span>
        <div class="kompile-chain">
          <span class="kompile-pill primary">MLX / Metal</span>
          <span class="kompile-arrow">→</span>
          <span class="kompile-pill">Apple Accelerate / MPS</span>
          <span class="kompile-arrow">→</span>
          <span class="kompile-pill muted">Native</span>
        </div>
      </div>
      <div class="kompile-os-row">
        <span class="kompile-hw-label">Unified Memory Benefit</span>
        <div class="kompile-chain">
          <span class="kompile-note">CPU and GPU share memory directly with zero copy overhead</span>
        </div>
      </div>
      <div class="kompile-os-row">
        <span class="kompile-hw-label">CPU Fallback</span>
        <div class="kompile-chain">
          <span class="kompile-pill primary">oneDNN</span>
          <span class="kompile-arrow">→</span>
          <span class="kompile-pill">CPU Compiler</span>
          <span class="kompile-arrow">→</span>
          <span class="kompile-pill muted">Native</span>
        </div>
      </div>
    </div>
  </div>

  <div class="kompile-os-card">
    <div class="kompile-os-header">
      <span class="kompile-os-title">Windows</span>
      <span class="kompile-os-arch">x86_64</span>
    </div>
    <div class="kompile-os-rows">
      <div class="kompile-os-row">
        <span class="kompile-hw-label">NVIDIA GPU</span>
        <div class="kompile-chain">
          <span class="kompile-pill primary">Triton</span>
          <span class="kompile-arrow">→</span>
          <span class="kompile-pill">CUDA Graphs &amp; cuBLAS/cuDNN</span>
          <span class="kompile-arrow">→</span>
          <span class="kompile-pill muted">Native</span>
        </div>
      </div>
      <div class="kompile-os-row">
        <span class="kompile-hw-label">AMD / Intel GPU</span>
        <div class="kompile-chain">
          <span class="kompile-pill primary">Vulkan</span>
          <span class="kompile-arrow">→</span>
          <span class="kompile-pill">ROCm (AMD)</span>
          <span class="kompile-arrow">→</span>
          <span class="kompile-pill muted">Native</span>
        </div>
      </div>
      <div class="kompile-os-row">
        <span class="kompile-hw-label">x86_64 CPU</span>
        <div class="kompile-chain">
          <span class="kompile-pill primary">OpenVINO</span>
          <span class="kompile-arrow">→</span>
          <span class="kompile-pill">oneDNN</span>
          <span class="kompile-arrow">→</span>
          <span class="kompile-pill">CPU Compiler</span>
          <span class="kompile-arrow">→</span>
          <span class="kompile-pill muted">Native</span>
        </div>
      </div>
    </div>
  </div>

  <div class="kompile-os-card">
    <div class="kompile-os-header">
      <span class="kompile-os-title">Android &amp; Mobile</span>
      <span class="kompile-os-arch">ARM64</span>
    </div>
    <div class="kompile-os-rows">
      <div class="kompile-os-row">
        <span class="kompile-hw-label">Mobile GPU</span>
        <div class="kompile-chain">
          <span class="kompile-pill primary">Vulkan</span>
          <span class="kompile-arrow">→</span>
          <span class="kompile-pill muted">Cached Shaders &amp; Pipelines</span>
        </div>
      </div>
      <div class="kompile-os-row">
        <span class="kompile-hw-label">Qualcomm NPU</span>
        <div class="kompile-chain">
          <span class="kompile-pill primary">Hexagon NPU</span>
          <span class="kompile-arrow">→</span>
          <span class="kompile-pill muted">Fast On-Chip INT8/INT16</span>
        </div>
      </div>
      <div class="kompile-os-row">
        <span class="kompile-hw-label">Android NPU</span>
        <div class="kompile-chain">
          <span class="kompile-pill primary">Android NNAPI</span>
          <span class="kompile-arrow">→</span>
          <span class="kompile-pill muted">Precompiled Mobile Bundles</span>
        </div>
      </div>
      <div class="kompile-os-row">
        <span class="kompile-hw-label">Mobile ARM CPU</span>
        <div class="kompile-chain">
          <span class="kompile-pill primary">Arm Compute Library</span>
          <span class="kompile-arrow">→</span>
          <span class="kompile-pill">CPU Compiler</span>
        </div>
      </div>
    </div>
  </div>

  <div class="kompile-os-card">
    <div class="kompile-os-header">
      <span class="kompile-os-title">Cloud Accelerators</span>
      <span class="kompile-os-arch">Linux Cluster</span>
    </div>
    <div class="kompile-os-rows">
      <div class="kompile-os-row">
        <span class="kompile-hw-label">Google Cloud TPU</span>
        <div class="kompile-chain">
          <span class="kompile-pill primary">TPU Compiler</span>
          <span class="kompile-arrow">→</span>
          <span class="kompile-pill muted">Cached Whole-Graph Executables</span>
        </div>
      </div>
      <div class="kompile-os-row">
        <span class="kompile-hw-label">Datacenter GPUs</span>
        <div class="kompile-chain">
          <span class="kompile-pill primary">NVIDIA Triton / CUDA</span>
          <span class="kompile-arrow">·</span>
          <span class="kompile-pill primary">AMD Triton / ROCm</span>
        </div>
      </div>
    </div>
  </div>

</div>

### Why Each Backend Performs Well

- **NVIDIA & AMD GPUs (Triton + Graph Replay):** Fused kernels keep intermediate values inside fast GPU memory instead of round-tripping to VRAM, while graph replay removes per-token CPU launch overhead.
- **Vulkan (Linux, Windows & Android):** Gives portable GPU acceleration across vendors and caches both compiled shaders and driver pipelines on disk so subsequent startups skip shader compilation.
- **WebGPU (Browser via WASM):** Reuses the same Layer 2 KernelSpec range-fusion and Vulkan MLIR→SPIR-V lowering (`VulkanOpLowerings` + `WebPlanExporter` + `WebGpuSpirvLowering`), including direct-dequant `Q4_0`/`Q8_0`/`Q4_K`/`Q5_K`/`Q6_K` and mixed `FP32×FP16` GEMV, and translates the exported SPIR-V to WGSL in-browser via Naga. See **[Browser WebGPU Runner](./webgpu-browser-runner.md)**.
- **Apple Silicon (MLX / Metal):** Uses unified memory so CPU and GPU operate on the same memory space without copy stalls.
- **CPUs (OpenVINO, oneDNN, Arm Compute Library & CPU Compiler):** Combines broad transformer graph islands with SIMD vector instructions and a single unified thread pool so workloads don't fight over CPU cores.
- **Mobile NPUs & TPUs (Hexagon, NNAPI, Cloud TPU):** Runs quantized models on dedicated matrix/vector silicon, with precompiled model bundles on mobile devices so phones never have to compile models on device.

---

## 6. How This Connects to `local-runtime`

You don't need to tune compiler flags or manage separate inference servers to get these optimizations:

- **Automatic setup:** Running `kompile install local-runtime` detects your OS and hardware and installs the matching compiler-enabled runtime automatically.
- **One shared GPU memory pool:** Local chat, embeddings, rerankers, OCR/vision models, and document indexing share one managed memory pool so background indexing won't crash an active chat session.
- **Warmup once, fast thereafter:** Compiled plans and shaders are cached automatically and refreshed when you update Kompile. You can inspect or reclaim cache space anytime with `kompile gc`.
- **Desktop and mobile from one stack:** Laptops and workstations optimize models on the fly, while mobile and embedded targets run precompiled bundles with zero on-device compilation.

```bash
# Install local-runtime for your machine automatically
kompile install local-runtime

# Check detected hardware and active backend
kompile install local-runtime --status
kompile local-models status

# Inspect or reclaim cached compiled plans and shaders (dry-run by default)
kompile gc
```

---

## Related Documentation

- **[How the Local Runtime Works](./runtime-architecture.md)** — why Kompile ships its own runtime, supported platforms, and compiler-first philosophy
- **[Local Models & `local-runtime` Overview](/local-models/)** — installation, `kompile local-models`, memory pooling, and sharing GPU models over `kompile-peer`
- **[Embeddings, Serving & Pipelines](./workloads.md)** — how RAG embeddings, semantic memory, local chat, OCR/VLMs, and LoRA fine-tuning run on the runtime
- **[Import, Optimization, Fine-Tuning & Abliteration](./model-engineering.md)** — converting models, optimization passes, LoRA/QLoRA, distillation, and alignment
- **[Disk Space & GC (`/gc`)](../concepts/gc-and-storage.md)** — inspecting and managing local caches

# How Compilation & `local-runtime` Work

When you install Kompile's **`local-runtime`**, your models don't just run step by step through a generic interpreter — Kompile automatically optimizes and compiles them for your specific GPU, CPU, or NPU.

This page explains **how Kompile's built-in compiler works**, **which optimizations make local models faster and lighter on memory**, and **which backends run automatically on each operating system**.

> [!TIP]
> Ready to install and run models right away? Start with **[Local Models & `local-runtime`](/local-models/)** or **[How the Local Runtime Works](./runtime-architecture.md)**.

---

## Why Compiling Models Matters

Running modern AI models — generating tokens one by one, embedding batches of documents, parsing scanned PDFs, or fine-tuning locally — executes the same model structure thousands of times while input sizes vary from request to request.

Running those operations one by one hits three walls:

1. **Memory bottlenecks:** Each layer writes its output to GPU or system memory only for the next layer to immediately read it back. During text generation, waiting on memory bandwidth is usually what limits your tokens per second.
2. **CPU overhead between steps:** Launching hundreds of tiny individual operations for every token leaves your GPU waiting on the CPU.
3. **Repeated memory allocation:** Creating and discarding temporary workspace buffers on every step wastes time and inflates peak memory usage.

Kompile's compiler eliminates all three bottlenecks automatically — while still supporting variable input sizes and local fine-tuning.

---

## 1. How Compilation Works (in Three Steps)

Rather than asking you to pre-compile fixed sizes by hand, Kompile adapts to your real workload automatically:

```text
  1. Observe (First Few Steps)
     Runs initial steps normally to see your model's real input sizes
     (such as batch size or prompt length).
                        │
                        ▼
  2. Optimize & Compile
     Combines adjacent math steps into fused hardware programs, plans
     memory reuse, removes redundant work, and compiles for your device.
                        │
                        ▼
  3. Replay at Full Speed
     Runs the compiled programs directly on your GPU, CPU, or NPU with
     minimal CPU overhead — and re-optimizes automatically if input
     sizes change significantly.
```

Because compiled plans and shaders are saved to disk, you only pay the short compilation step **once** for a given model and machine. Every launch after that loads directly from cache in milliseconds.

---

## 2. Optimizations Working Behind the Scenes

| Optimization | What It Does | What You Notice |
|---|---|---|
| **Operator Fusion** | Combines chains of math steps (normalizations, activations, residual additions, projections) into a single compiled program so intermediate values stay in fast on-chip memory | **Higher tokens/sec** — dramatically less time spent reading and writing GPU or system memory |
| **Whole-Graph Replay** | Bundles sequences of compiled operations into a single replayable device graph | **Lower latency** — your GPU stays busy instead of waiting on hundreds of per-token CPU launches |
| **Smart Memory Reuse** | Automatically reuses memory between layers as soon as intermediate results are no longer needed | **Lower peak memory** — larger models and longer contexts fit on consumer hardware without slowdowns |
| **Skipping Redundant Work** | Pre-computes constant values once during compilation and strips unnecessary format conversions between layers | **Less wasted compute** — constant and shape overhead disappears during generation |
| **Batched Execution & Speculative Decoding** | Batches compatible matrix operations together and verifies multi-token speculative predictions in a single pass | **Faster generation** without changing output quality |
| **Accurate by Default** | Preserves reference precision and calculation order unless you explicitly opt into approximations | **Reliable embeddings and outputs** — compiled runs match standard execution instead of silently degrading quality |
| **Persistent Disk Caching** | Saves compiled plans and hardware programs to disk, automatically refreshing them when you update Kompile | **Fast startup** — warmup happens once, and later runs start immediately |

---

## 3. One Op Definition, Every Accelerator

Most local AI tools either optimize for only one GPU vendor, or maintain separate hand-written ports for every accelerator that slowly drift out of sync. Kompile combines three cleanly separated layers:

- **Trusted accuracy baseline:** Standard implementations define the exact math of every operation and act as a safe fallback for uncommon operations.
- **Single-source compilation:** Every operation is defined **once** and lowered automatically to each hardware compiler. When a new model architecture arrives, it works consistently across NVIDIA, AMD, Apple Silicon, Intel, Vulkan, and CPUs — and produces matching results across machines.
- **Vendor math libraries where hardware shines:** For heavy matrix multiplications, convolutions, and attention blocks, Kompile delegates directly to each hardware vendor's peak tuned libraries rather than reinventing them.

```text
                       Single Op Definition
                                │
         ┌──────────────────────┼──────────────────────┐
         ▼                      ▼                      ▼
  Compiled Fused Kernels   Whole-Graph Compilers   Vendor Math Libraries
  (Triton, Vulkan, GPU     (OpenVINO, MLX,         (cuBLAS/cuDNN, oneDNN,
   & CPU Compilers)         oneDNN Graph, TPU)      MIOpen, Accelerate, ACL)
```

---

## 4. Per-OS Backend Map

Kompile detects your operating system and hardware automatically and selects the strongest available backend from left to right (with automatic fallback if a specific accelerator isn't present):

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
- **Vulkan (Linux, Windows & Android):** Gives portable GPU acceleration across vendors and caches compiled shaders and pipelines on disk so subsequent startups skip shader compilation.
- **Apple Silicon (MLX / Metal):** Uses unified memory so CPU and GPU operate on the same memory space without copy stalls.
- **CPUs (OpenVINO, oneDNN, Arm Compute Library & CPU Compiler):** Combines broad transformer graph fusion with SIMD vector instructions and a single unified thread pool so workloads don't fight over CPU cores.
- **Mobile NPUs & TPUs (Hexagon, NNAPI, Cloud TPU):** Runs quantized models on dedicated matrix/vector silicon, with precompiled model bundles on mobile devices so phones never have to compile models on device.

---

## 5. How This Connects to `local-runtime`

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

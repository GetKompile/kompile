# DSP & Underlying Compilation Architecture

Kompile's **`local-runtime`** companion runs on **Eclipse DeepLearning4j (`org.eclipse.deeplearning4j:*`) / ND4J / SameDiff** and its native **DynamicShapePlan (DSP)** compilation framework. Rather than wrapping a third-party inference-only binary, Kompile compiles models once through a unified op specification (`KernelSpec`), plans pointer-stable memory reuse with interval graph coloring, lowers fusible subgraphs to each accelerator's native compiler stack, and persists both compiled plans and device binaries on disk.

This page documents how the DSP compiler and runtime work under the hood in `libnd4j` and how Kompile's `local-runtime` packages, configures, caches, and isolates them.

> [!TIP]
> Looking for installation commands, `kompile local-models`, or the high-level runtime rationale first? Start with **[Local Models & `local-runtime`](/local-models/)** and **[How the Local Runtime Works](./runtime-architecture.md)**.

---

## End-to-End Architecture

Every local LLM decode turn, dense embedding batch, OCR/VLM pass, and LoRA/QLoRA training step flows through the same native compilation pipeline:

```text
  Kompile CLI / Web Harness / MCP Tools / Model Staging (:8090)
                         │
                         ▼
       local-runtime Overlay & Managed Subprocesses
       • LocalServingRuntimePool (VRAM lease pooling, idle keep-warm, prefix cache)
       • SubprocessBackendResolver (bundle lib/backends/<lane> first, -compile preferred)
       • nd4j-environment-config.json (auto-provisioned GPU capture workspace & eviction)
                         │
                         ▼
       SameDiff Graph  ──►  PlanDefinition (immutable, ref-counted, shared across threads)
                         │
                         ▼
       NativeDynamicShapePlan (DSP) — Per-Thread ExecutionState
       1. SLOT_BY_SLOT   → Warmup & live shape observation (symbolic ranges)
       2. SHAPES_FROZEN  → Constant folding, segment merging, buffer coloring, compilation
       3. REPLAYING      → Compiled kernels & native GPU/command-buffer replay
                         │
                         ▼
       GraphBackendResolver & ModeContract (per-artifact priority + per-op route policy)
       ┌────────────────────────────────────┬────────────────────────────────────────┐
       │ KernelSpec ("One Meta Emitter")    │ Composed DelegationBackend             │
       │ Single op/math table lowered via   │ BoundDelegationExecutor + reusable     │
       │ Triton · NVRTC · PTX · Vulkan      │ OperandAdapters → oneDNN · cuDNN ·     │
       │ SPIR-V · CPU-MLIR · Level Zero ·   │ MIOpen · ACL · Accelerate · MPS        │
       │ MLX · OpenVINO · Hexagon · TPU     │                                        │
       └────────────────────────────────────┴────────────────────────────────────────┘
                         │
                         ▼
       Persistent Disk Caches (~/.kompile/cache/)
       • DspPlanDiskCache (FNV-1a .bin + .meta, invalidated by LIBND4J_BUILD_STAMP)
       • KernelArtifactStore (Triton PTX/MLIR, NVRTC, Vulkan SPIR-V; 4 GiB/tier LRU)
```

---

## 1. The DynamicShapePlan (DSP) Execution Model

In ND4J and Kompile, **DSP** stands for **DynamicShapePlan** — an execution and compilation framework built for graphs whose **topology stays fixed** while **tensor shapes evolve step by step** (such as autoregressive KV-cache decoding, variable-length document embedding batches, and iterative training loops).

### Immutable `PlanDefinition` vs. Per-Thread `ExecutionState`

When a SameDiff graph is compiled into a native DSP plan, DSP splits static structure from live execution state:

- **`PlanDefinition` (immutable, reference-counted):** Constructed once during plan compilation and shared across threads via atomic ref-counting. It holds the flat array of `NativeSlot` descriptors (op hashes, input/output wiring, arguments, flags), segment boundaries and capturability classification, the buffer release schedule, `SlotLivenessData`, KV-cache mapping definitions, `LoopRegion` control flow, external input metadata, and backend priority order.
- **`NativeDynamicShapePlan` / `ExecutionState` (per-thread):** Owns the live output slots, buffer pool bindings, per-segment compiled handles, and captured device graphs for one executing thread. Multiple threads can execute the same model concurrently by sharing one `PlanDefinition` without duplicating graph metadata.

### Plan-Level Phase Progression (`PlanPhase`)

Every `NativeDynamicShapePlan` advances through three guarded phases (enforced at method entry points by `DSP_REQUIRE_PLAN_PHASE_*` guards):

| Phase | Name | What happens |
|---|---|---|
| **0** | **`SLOT_BY_SLOT`** | Runs ops individually through flat array-indexed slots while recording real input/output shapes, view offsets, and keyed shape-control values (`lastExternalInputRecords_`). Symbolic shape ranges stabilize after warmup (`kSymbolicShapeWarmup = 2`). |
| **1** | **`SHAPES_FROZEN`** | Freezes observed shapes, runs `detectFrozenConstants()` to seal value-independent/constant chains, merges adjacent fusible segments (`_freezeMergeSegments`), computes compile-time interval-graph buffer colors (`DspBufferColorMap`), and hands segments to `GraphBackendResolver` for compilation. |
| **2** | **`REPLAYING`** | Steady-state execution. Replays compiled fused kernels and captured native command buffers / CUDA Graphs with minimal host overhead. |

### Segment Lifecycle State Machine (`SegmentLifecycle`)

Graphs are partitioned into contiguous **`GraphSegment`** ranges so fusible or capturable regions compile cleanly even when an op in the middle requires host interaction or a specialized gap path. Each segment tracks its own `SegmentLifecycleState`:

```text
  NEEDS_WARMUP ──► NEEDS_COMPILE ──► CAPTURE_PENDING ──► REPLAYING (steady state)
                                           │
                                           ├──► OOM_DEFERRED (retry after pool trim/eviction)
                                           └──► FAILED (terminal until invalidateForRebuild)
```

- **No double-execution invariant (`DspExecutionResult`):** A pre-execution backend rejection (`Status::BAD_GRAPH` with `executionStarted == false`) can safely fall through to the next admitted backend in the resolver's candidate list. Once `executionStarted == true`, DSP **never** falls back mid-segment because stateful, in-place, or KV-scatter ops may have already mutated plan state. Likewise, `invocationSatisfiedByWarmup` guarantees that a first-call warmup never applies a segment's side effects twice in the same invocation.
- **Shape drift handling:** If input shapes change outside the frozen contract, `invalidateForRebuild()` cleanly ejects buffer colors, resets affected segments to `NEEDS_WARMUP`, and recompiles for the new shape profile.

### Core Graph & Compilation Passes (`DspConfig`)

Before and during the freeze transition, DSP applies a coordinated set of native graph passes (all configurable through `DspConfig`):

- **Frozen-constant folding (`_frozenConstantFolding`, default ON):** `detectFrozenConstants()` seals slots whose outputs cannot change across steps (constant-only chains, value-independent shape metadata) as `FROZEN_CONSTANT`; segments containing only frozen constants are skipped completely during replay.
- **Cast elimination (`_castElimination`, default ON):** Removes redundant dtype casts across slot boundaries before lowering.
- **Freeze-time segment merging (`_freezeMergeSegments`, default ON):** Re-segments the graph once live shapes are known, coalescing adjacent compatible segments into larger compilation and capture units.
- **Batched GEMM & batch-zero consolidation (`_batchedGemm`, `_batchZero`, default ON):** Coalesces compatible matrix multiplications and zero-initialization ops (`_batchZeroGapOnly`) to cut launch latency across gap segments.
- **Deterministic reference precision by default:** TF32 contractions on cuBLAS (`_cublasTf32Enabled`) and MLX (`_mlxTf32Enabled`, env `ND4J_MLX_TF32`) and FP16 compute (`_fp16Compute`) default **OFF** unless explicitly opted in, ensuring slot-by-slot parity tests and embeddings match reference FP32 accumulation.
- **Lossless speculative multi-row commit (`_mtpMultiRowCommit`, default ON):** In `autoregressive_decode`, commits verified multi-token speculative windows bit-identically to width-1 decoding (override with `-Dnd4j.mtp.multiRowCommit=0` or `SD_MTP_MULTI_ROW_COMMIT=0`).

---

## 2. Memory Planning: Interval-Graph Buffer Coloring & Capture Safety

Allocating and freeing device buffers per token breaks GPU graph replay (which requires fixed device pointers) and wastes memory bandwidth. DSP solves this with compile-time buffer coloring:

- **Liveness analysis (`SlotLivenessData`):** Computed once on `PlanDefinition` during compilation, recording the exact `producerStep` and `lastConsumerStep` of every output slot.
- **Interval-graph coloring (`DspBufferColorMap`):** Analogous to register allocation where "registers" are physical device `DataBuffer`s. After `SHAPES_FROZEN`, `DspBufferColorMap::compute()` assigns the same color to slots with non-overlapping live ranges and compatible shapes, and `apply()` binds shared pooled buffers from `DspBufferPool`. On shape change or OOM, `eject()` undoes coloring cleanly.
- **Safe external input staging (`DspStagingSyncResult`):** Captured graphs must never bake raw caller-owned `NDArray` pointers that could move or be freed between calls. DSP stages external inputs into pointer-stable buffers and aborts capture on any staging failure (`MISSING_EXECUTION_CONTEXT`, `ALLOCATION_FAILED`, `TRANSFER_FAILED`, `SYNCHRONIZATION_FAILED`).
- **Capture-pressure & OOM resilience:** DSP caps capture buffer pools (`_capturePoolMaxBytes`, default 1 GiB) and workspaces (`_captureWorkspaceMb`, `_cublasWorkspaceMb`), proactively trims/evicts before capture (`_proactiveEvictBeforeCapture`, `_lruEviction`), and supports bounded OOM retries (`_captureOomMaxRetries = 3`, deferring segments via `OOM_DEFERRED` rather than crashing).

---

## 3. `KernelSpec` vs. Native Ops vs. Vendor Delegation

Historically, compiled backends each owned their own op table, per-op emitters, and segment fusion logic (elementwise math was implemented ~9 times and `canFuseSegment` ~12 times), while ~171 hand-written vendor helper files re-decoded arguments and drifted from native semantics. `libnd4j` replaced that sprawl with a strict three-way split (`ADR 0131`, `ADR 0141`, `ADR 0159`):

| Execution Path | Role in the Runtime | Where Op Semantics Live | Fusion & Codegen | Parity & Fallback Contract |
|---|---|---|---|---|
| **Native `libnd4j` Ops** (`SLOT_BY_SLOT` / C++ & CUDA kernels) | **The numerical oracle** and universal execution baseline (`samediff::ThreadPool` on CPU, CUDA streams on GPU) | C++ / CUDA `DeclarableOp` & legacy op implementations (`ADR 0131`: dense output strides, view proofs, VALUE-input dtype staging, index/scatter/segment rules, counter-based RNG) | Single-op dispatch (or captured op-by-op inside CUDA Graphs / native replay handles) | Defines exact ground truth — including floating-point fold/accumulation order |
| **`KernelSpec` Lowering Lanes** ("One Meta Emitter") | **Compiler backends** that fuse segments and emit hardware code (`Triton`, `NVRTC`, `PTX`, `Vulkan`, `Level Zero`, `CPU-MLIR`, `MLX`, `OpenVINO`, `oneDNN Graph`, `Hexagon`, `TPU`, `ACL`, `NNAPI`) | **One central op table** (`KernelSpecOpTable`) composed from scalar/tensor/kernel tokens and `RowGraph` — backends hold **zero** op-keyed switch tables | Multi-op segment fusion, epilogue fusion, shared SSA registers, target IR → device binary | **Bit-exact with native** (fold order included); tiny ULP tolerances allowed only for centrally declared transcendental/contraction leaves (`TranscendentalUlpBounds`, `ContractionUlpBounds`, `FoldUlpBounds`). **Admission equals build** — no silent post-admission fallback |
| **Composed Delegation** (`DelegationBackend`) | **Vendor library primitives** (`oneDNN`, `cuDNN`, `MIOpen`, `ACL`, `Accelerate`, `MPS`, `cuBLAS`) | Vendor op inventory mapped onto central semantic regions (`ProgramApiMapping` + `VendorPrimitive` + stateless `OperandAdapter` chains) | Single-op or vendor-fused primitive executed by one central `BoundDelegationExecutor` | Vendor executes only what it supports natively — **no software emulation** inside a delegation lane and **no native repair** of vendor results |

### How `KernelSpec` Works Under the Hood

Every op is described **once** as a `KernelSpec` row over three token tiers — never duplicated per backend:

```text
  One Op Table (KernelSpecOpTable) + Composite RowGraph (native step order + adjoint backprop)
                                       │
                                       ▼
                     One Central Dispatcher (RowDispatch.h)
              ┌────────────────────────┼────────────────────────┐
              ▼                        ▼                        ▼
       Scalar Tokens             Tensor Tokens            Kernel Tokens
     (ExprOp / ExprGraph)    (MAP, REDUCE, CONTRACT,    (iteration space, view-safe
     One walk & admission     LAYOUT, index movement,    offsets, masked load/store,
     via emitExpr()           FILL / IOTA / RNG)         loops, block reductions)
              │                        │                        │
              └────────────────────────┴────────────────────────┘
                                       │
                     Materialized by Each Lane's Value Type
         ┌─────────────────────────────┼─────────────────────────────┐
         ▼                             ▼                             ▼
   Block-Tile Lane         Per-Invocation Kernel Lane       Whole-Tensor Graph Lane
   (Triton)                (Vulkan, NVRTC, PTX, CPU-MLIR,   (OpenVINO, MLX, oneDNN Graph,
                            Level Zero, Hexagon)             StableHLO/TPU, ACL, NNAPI)
```

- **Device capability ABI (`DeviceProfile`, `capab-v6`):** Every lane declares capability requirements as data; admission checks them against the target device's serialized capability profile (`engine`, `storage`, `compute`, `caps`, 7 `FloatEnvironment` subnormal/NaN/signed-zero flags, `subgroup`, `workgroup`, `matrix`, `atomic`, `quant`). Device limits are legalized in lowering rather than silently narrowing types.
- **Admission equals build (`LaneSegmentAdmission`):** Admission reads the exact same lane tables as emission, using immutable shape-info snapshots (`externalInputShapeInfos`, `externalInputOffsets`, `externalInputValues`) rather than transient `NDArray*` pointers.
- **One central eager path (`EagerDispatch.h`):** Eager op calls outside a DSP plan bind into the exact same `NativeSlot` → `KernelSpec` row → `admitOnRegisteredLane` flow used by compiled DSP segments (shared by CPU-MLIR, Vulkan, ACL, and TPU eager helpers), eliminating duplicate op lists.
- **Exact reduction & fold parity:** Reduction accumulation order is part of the `KernelSpec` definition. Even on graph-level backends whose native primitives regroup floating-point reductions (such as MLX on GPU), ordered regions (`MlxKernelRegion`: unroll, `mx::cumsum`/`cumprod`, or custom `mx::fast::metal_kernel` / `cuda_kernel`) preserve native element-by-element association.

---

## 4. What Everything Lowers To (All Backends Covered)

Below is the complete map of every lowering lane, vendor delegation library, and native replay path in `../deeplearning4j`, showing the exact intermediate representation, compiled artifact, and execution target each one produces.

### Compiler Lowering Lanes (`KernelSpec` → Target IR → Executable)

| Backend / Lane (`kEngine*`) | Hardware Target | Lane Style | What `KernelSpec` Lowers To | Runtime & Replay Target |
|---|---|---|---|---|
| **Triton** (`kEngineTriton`) | NVIDIA CUDA, AMD (ROCm / ZLUDA), Intel GPU | Block-tile | **Triton MLIR** (`tt` / `ttg` dialects) → **PTX / CUBIN** (NVIDIA), **AMDGPU `.hsaco`** linked in-process via `amd_comgr` (AMD), or **Intel SPIR-V / GPU binary** (Level Zero) | CUDA / HIP / Level Zero driver API; non-fusible gap ops captured in **CUDA Graphs** |
| **NVRTC JIT** (`kEngineNvrtc`) | NVIDIA CUDA | Per-invocation kernel | **CUDA C++ source** → NVRTC → **CUBIN** (`nvrtc-ptx-libm` → **PTX**) | CUDA driver module launch; SHA-256 cached in `JitArtifactDiskCache` |
| **PTX Template JIT** (`kEnginePtx`) | NVIDIA CUDA | Per-invocation kernel | **PTX assembly** directly → CUDA driver JIT → **SASS** | CUDA driver launch (SASS persisted by NVIDIA driver compute cache) |
| **Vulkan** (`kEngineVulkan`) | NVIDIA, AMD, Intel, Android mobile GPUs | Standalone chip, per-invocation kernel | **MLIR → SPIR-V compute shaders** → driver **Vulkan compute pipelines** | `VulkanGraphBackend` compute command buffers (`VulkanMemoryPool`, 3-tier disk cache) |
| **Intel Level Zero** (`kEngineLevelZero`) | Intel discrete & integrated GPUs | Standalone chip (`SD_LEVEL_ZERO`), per-invocation kernel | **KERNEL-flavor SPIR-V** (plus Intel Triton lane) → Level Zero GPU kernels | Level Zero **mutable command lists** |
| **CPU-MLIR** (`kEngineCpuMlir`) | x86_64 (AVX2 / AVX-512) & ARM64 (NEON / SVE) CPUs | Per-invocation scalar/vector | **MLIR → LLVM IR** → **LLVM ORC JIT** (`MLIREngine`) → native CPU machine code | Direct native function pointer execution on `samediff::ThreadPool` |
| **Apple MLX / Metal** (`kEngineMlx`) | Apple Silicon GPU (Metal) & CPU | Whole-tensor graph + ordered regions | **MLX array graphs** + custom **`mx::fast::metal_kernel`** (or `cuda_kernel` / `mx::Primitive`) for association-sensitive folds, scans, and loops | Metal GPU command stream / Apple Silicon unified memory |
| **OpenVINO** (`kEngineOpenVino`) | Intel x86_64 CPUs & NPUs (~200 opset13 ops) | Whole-tensor graph (mixed islands) | **OpenVINO IR (opset13)** → `ov::CompiledModel` (LATENCY mode, P-core pinning) | `ov::InferRequest` interleaved with `NativeSlotExecutor` for unmapped ops |
| **oneDNN Graph** (`kEngineOneDnnGraph`) | x86_64 & ARM64 CPUs (~40 core fused ops) | Whole-tensor graph | **oneDNN Graph partitions** → JIT AVX2 / AVX-512 / AMX / NEON microkernels | oneDNN Graph compiled partition execution |
| **Qualcomm Hexagon** (`kEngineHexagon`) | Qualcomm Snapdragon Hexagon NPUs (`v66` / `v68` / `v73` / `v79`) | Per-invocation / HVX vector | **Hexagon-MLIR → HVX / HTP** (INT8 / INT16 vector instructions, 256 KB–1 MB TCM DMA staging) | `HexagonReplayHandle` command lists via `libhexagon_mlir_runtime.so` |
| **Google Cloud TPU** (`kEngineTpu`) | Google Cloud TPU (plus PJRT CPU oracle) | Standalone chip, whole-tensor graph | **StableHLO MLIR** → XLA compiler → **PJRT executable** | `TpuReplayHandle` keyed per boundary shape over `libtpu.so` / PJRT |
| **Arm Compute Library** (`kEngineAcl`) | ARM64 servers & mobile CPUs | Graph & delegation lane | **ACL NEON / SVE** operator graphs (validated via vendor `validate()`) | ARM64 native execution (`ArmHybridGraphBackend` placement) |
| **Android NNAPI** (`kEngineNnapi`) | Android NPUs / DSPs / GPUs (e.g., Tensor G3) | Graph & delegation lane | **Android NNAPI compiled models** (including Q4 calibrated SDZ bundles) | Android NNAPI runtime execution (fails closed on missing calibration) |

### Vendor Delegation Libraries (`DelegationBackend` — No Kernel Codegen)

When an op matches a vendor library's native inventory, `BoundDelegationExecutor` hands it straight to the library with automatic operand adaptation (`ProgramApiMapping` + `OperandAdapter`):

| Vendor Library | Target Hardware | Primary Delegated Families |
|---|---|---|
| **oneDNN** | x86_64 & ARM64 CPUs | Convolutions, pooling, matmul, LayerNorm/BatchNorm/Softmax (`NORM/1`), RNNs |
| **cuDNN** | NVIDIA GPUs | Convolutions, pooling, attention, normalization, RNNs |
| **MIOpen** | AMD GPUs (via ZLUDA / ROCm) | Convolutions, pooling, normalization, activations |
| **cuBLAS / OpenBLAS / `ggml_qmatmul`** | NVIDIA / AMD (ZLUDA) / CPU | Dense GEMM, batched GEMM, and quantized GGUF matmul contractions |
| **Arm Compute Library (ACL)** | ARM64 CPUs | Convolutions, GEMM, pooling, normalization, elementwise |
| **Apple Accelerate & MPS** | macOS / iOS CPUs & Metal GPUs | BLAS/vDSP/BNNS and Metal Performance Shaders primitives |

### Native Execution & Platform Replay (No Compiler Lowering)

- **Native `libnd4j` C++ / CUDA kernels (`GEM_SLOT_BY_SLOT`):** Executes each op individually against `samediff::ThreadPool` (CPU, zero OpenMP contention) or CUDA streams (GPU). Serves as the numerical reference oracle and safe fallback for ops outside compiled segments.
- **CUDA Graphs (`GEM_CUDA_GRAPHS`) & Portable Replay (`GEM_PORTABLE_REPLAY`):** Captures sequences of native, cuBLAS, cuDNN, and gap kernels into a single device-side graph/command-buffer replay handle without invoking JIT segment compilers.

### `GraphExecutionMode`, `ModeContract` & Per-Artifact `AUTO` Order

`ModeContract` (`libnd4j/include/graph/ModeContract.h`) defines the exact compilation, capture, sync, and fallback contract for every `GraphExecutionMode`:

- **Default (`GEM_AUTO`):** Ranks only the backends compiled into the active native artifact, narrowed by optional per-op routing rules (`nd4j.dsp.opBackendPriority` / `nd4j.dsp.opLaneRoute`):
  - **Linux / Windows NVIDIA:** `Triton → NVRTC → PTX → CUDA Graphs → slot-by-slot`
  - **Linux AMD (ZLUDA / ROCm):** `Triton (AMD) → fallback` (AMD codegen via `amd_comgr`, CUDA calls translated through ZLUDA to HIP)
  - **macOS / iOS Apple Silicon:** `MLX → oneDNN → ACL → CPU-MLIR → slot-by-slot`
  - **Intel CPU:** `OpenVINO → oneDNN Graph → CPU-MLIR → slot-by-slot`
  - **Intel GPU:** `Triton (Intel) / Level Zero → fallback`
  - **Android arm64:** `NNAPI / Hexagon / Vulkan → ACL → ARM Hybrid → CPU-MLIR → slot-by-slot`
- **Forced strict modes:** `GEM_TRITON`, `GEM_NVRTC_JIT`, `GEM_PTX_JIT`, `GEM_CUDA_GRAPHS`, `GEM_VULKAN`, `GEM_LEVELZERO`, `GEM_MLX` / `GEM_METAL`, `GEM_OPENVINO`, `GEM_ONEDNN`, `GEM_ARM_HYBRID`, `GEM_NNAPI`, `GEM_HEXAGON`, `GEM_TPU`, `GEM_PORTABLE_REPLAY`, and `GEM_SLOT_BY_SLOT`. *(Legacy `GEM_HIP_GRAPHS` and `GEM_TVM` are retired.)*
- **Runtime JIT vs. Precompiled AOT (`GraphCompilationPolicy`):** Desktop/workstation plans run with `runtimeCompilationAllowed = true`; offline bundle generation sets `artifactOutputDirectory` to export immutable precompiled objects into `.sdz` archives; mobile/edge deployments run with `runtimeCompilationAllowed = false` (`requiresPrecompiledArtifact()`) so target devices fail closed rather than attempting on-device JIT.

---

## 5. Persistent Caching & Warmup Lifecycle

Compiling fused Triton PTX, Vulkan SPIR-V, NVRTC CUBINs, or OpenVINO models and constructing DSP plans takes a few seconds the first time a model topology/shape runs. Both layers persist cleanly across JVM and subprocess restarts under **`~/.kompile/cache/`** (and the shared `KernelArtifactStore` replay cache):

| Cache Tier / Directory | Managed By | What It Stores | Invalidation & Eviction |
|---|---|---|---|
| `~/.kompile/cache/dsp/dsp_plan_cache/` | `DspPlanDiskCache` (Tier 0) | Serialized DSP plan bytes (`dsp_<16-hex>.bin`) + `.meta` sidecars, keyed by 64-bit FNV-1a structure hash (`DSP_VERSION = 7`) | Atomic temp-file + rename. Automatically invalidated whenever `LIBND4J_BUILD_STAMP` changes across native library rebuilds. |
| `~/.kompile/cache/dsp/dsp_plan_override/` | `DspPlanDiskCache` | Optional pinned plan overrides checked before the standard cache | Manual / developer-managed |
| `~/.kompile/cache/triton/` | `KernelArtifactStore` | Compiled Triton MLIR/PTX/AMDGPU kernels + ABI `.meta` sidecars | Per-tier LRU disk cap (default **4 GiB**, `_kernelArtifactCacheMaxBytes`) |
| `~/.kompile/cache/vulkan/` | `KernelArtifactStore` | Tier 1 **SPIR-V modules** (`VulkanSpirvDiskCache`) + Tier 2 **driver pipeline binaries** (`VulkanPipelineCache`), written only after driver acceptance | Emitter-only ABI hash + per-tier LRU disk cap (default **4 GiB**) |
| `<replay_cache>/jit/<engine>/` | `JitArtifactDiskCache` (`KernelArtifactStore`) | SHA-256 verified **NVRTC `.cubin`** and **`nvrtc-ptx-libm` `.ptx`** modules (source byte-verified + payload hash-checked on load) | Per-tier LRU disk cap (default **4 GiB**) |
| `<replay_cache>/openvino/` | `KernelArtifactStore` (`openvino_model`) | Serialized `ov::CompiledModel` binaries shared across identically structured transformer layers | Per-tier LRU disk cap (default **4 GiB**) |

- **First run vs. warm runs:** On the first run after a new native build, DSP compiles and persists the plan and backend artifacts; subsequent launches across any Kompile CLI or subprocess load straight from disk (**`DSP disk cache HIT`**) in milliseconds.
- **Safe cleanup:** Kompile's `ManagedCacheCatalog` tracks DSP, Triton, and Vulkan caches so you can inspect or reclaim disk space safely anytime with `kompile gc` (or `/gc` in chat) — everything rebuilds automatically on demand.

---

## 6. How Kompile's `local-runtime` Ties It Together

Kompile deliberately separates the **slim, zero-ML `cli-harness`** from the **hardware-coupled `local-runtime` overlay** (`kompile-local-runtime`) so laptops without GPUs stay tiny while workstations and servers get the full compiler stack automatically.

### `-compile` Lanes vs. Standard Backend Lanes

When you run `kompile install local-runtime` without `--backend`, Kompile probes your host platform, GPU vendor, and driver version (`RemoteInstallProbe`) and selects the best published lane:

- **Prefers `-compile` overlays by default:** Where a release publishes a `-compile` classifier (for example `cuda-13.1-compile` or `cuda-12.9-compile`), Kompile installs it automatically over the base lane. The `-compile` lane bundles the runtime compiler toolchain (Triton/MLIR/JIT compilation support) so DSP can emit and fuse hardware-specific kernels on your machine instead of relying solely on prebuilt eager ops.
- **Bundle-first classpath isolation (`SubprocessBackendResolver`):** Every local serving, embedding, crawl, and graph subprocess resolves its `org.eclipse.deeplearning4j:*` backend jars from the installed bundle (`lib/backends/<backend>`, `lib/backends`, `lib`) **first** — never accidentally mixing bundled native libraries with stale local Maven caches.
- **Automatic feature activation:** As soon as `lib/kompile-local-runtime.jar` is present, Kompile unlocks local LLM serving (`kompile-local`), dense SameDiff embeddings (`kompile-embedding-anserini`), 18+ document loaders, `.kgraph` reasoning, and local pipelines — all sharing `LocalServingRuntimePool` (1 resident GPU model by default, 120s idle keep-warm, 128 MB prefix cache) so background crawls and chat turns never OOM each other.

### Auto-Provisioned DSP Config (`nd4j-environment-config.json`)

When Kompile initializes a workspace or detects a GPU (`ProjectHardwareProvisioner`), it writes safe DSP capture defaults into `<project>/config/nd4j-environment-config.json` (project config overrides global `~/.kompile/config/` per key):

| Key | GPU Auto-Default | Purpose |
|---|---|---|
| `dspCaptureWorkspaceMb` | `2048` (≥16 GB VRAM) / `1024` (<16 GB) | Reserves headroom for CUDA Graph / GPU segment capture without capture-time OOMs |
| `dspProactiveEvictBeforeCapture` | `true` | Evicts stale cached allocations before starting a new graph capture |
| `dspLruEviction` | `true` | Enables LRU eviction across device-resident compiled modules and pools |
| `optimizerFp16` | `false` | Kept `false` by default so dense embedding models (e.g., BGE) retain full FP32 numerical stability |

### Standalone & Edge Deployment (SDX C ABI & `.sdz` Bundles)

The exact same DSP plan and compiler stack also compiles down to **JVM-free native deployments** via the **SDX runtime** (`libnd4j/include/dsp/runtime/dsp_runtime_c.h`):

- **Portable `.sdz` / `.sdnb` model contract:** Self-contained model archives that can embed precompiled target objects under `META-INF/sdx-cache/` so edge accelerators load immediately with zero on-device compilation.
- **Standalone C ABI (`libsdx_cpu.so` / `libsdx_cuda.so`):** Fixed `SDX_RUNTIME_ABI_VERSION`, opaque C handles, zero STL types, and structured `sdx_execution_report_t` telemetry (applied backend, fallback marker, duration, and plan phase).
- **Multi-platform packaging:** Ships as Android `.aar` bundles (Vulkan, Qualcomm Hexagon, Tensor NNAPI), Apple `.xcframework` archives (MLX/Metal), and `kompile-local-dist` server/desktop distributions (both JVM JAR tier and GraalVM native tier).

---

## 7. Inspecting & Troubleshooting DSP in Kompile

```bash
# Check installed local-runtime lane, hardware probe, and backend status
kompile install local-runtime --status
kompile local-models status

# Inspect disk usage of DSP, Triton, and Vulkan caches (dry-run)
kompile gc

# Override or pin a backend lane explicitly
kompile install local-runtime --backend cuda-12.9-compile
kompile install local-runtime --backend cpu-avx2
```

Useful runtime diagnostics when verifying compilation behavior:

- **Confirm cache hits:** Check `~/.kompile/logs/subprocesses/<id>.log` for `DSP disk cache HIT` on warm starts after the initial build warmup.
- **Isolate numerical parity vs. compiled replay:** Compare a run with `GraphExecutionMode` forced to `GEM_SLOT_BY_SLOT` against `GEM_AUTO` or `GEM_TRITON` (both enforce deterministic cuBLAS math mode by default).
- **Trace phase transitions & timing:** Enable `DspConfig` diagnostics (`_diagnosticsTrace`, `_diagnosticsTiming`) to log per-segment lifecycle transitions (`NEEDS_WARMUP → NEEDS_COMPILE → CAPTURE_PENDING → REPLAYING`) and exact fallback reasons.

---

## Related Documentation

- **[How the Local Runtime Works](./runtime-architecture.md)** — platform spins, hardware overview, and compiler-first philosophy
- **[Local Models & `local-runtime` Overview](/local-models/)** — installation, `kompile local-models`, lease pooling, and `kompile-peer` GPU sharing
- **[Embeddings, Serving & Pipelines](./workloads.md)** — how RAG embeddings, semantic memory, local chat, OCR/VLMs, and QLoRA run on the runtime
- **[Import, Optimization, Fine-Tuning & Abliteration](./model-engineering.md)** — 23-pass `GraphOptimizer`, 8 PEFT methods, distillation, alignment, and abliteration
- **[Disk Space & GC (`/gc`)](../concepts/gc-and-storage.md)** — inspecting and reclaiming DSP, Triton, and Vulkan caches

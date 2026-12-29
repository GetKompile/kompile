# Browser WebGPU Runner

Kompile can compile local `.sdz` models ahead of time into portable **WebGPU + WebAssembly** bundles and run them directly on the user's browser GPU — with zero server GPU required, zero browser extensions, and offline weight caching in the browser's Origin Private File System (OPFS).

All kernel lowering and fusion (range fusion, direct-dequant quantized `ggml_qmatmul`, mixed-precision `FP32 × FP16` GEMV, fused `causal_conv1d`, and SPIR-V signedness/precision legalization) happens in **Layer 2** (`VulkanOpLowerings` + `WebPlanExporter` + `WebGpuSpirvLowering`) at compile time. The browser WASM runtime (`sdx_web_runtime_bg.wasm`) ships with zero hand-coded compute shaders: it translates the exported SPIR-V shaders to WGSL in-browser via Naga, hoists strictly weight-invariant setup steps, and executes the plan directly on WebGPU.

> [!TIP]
> Need to download or convert a model first? See **[Local Models & `local-runtime`](./README.md)** and **[Import, Optimization, Fine-Tuning & Abliteration](./model-engineering.md)**. For the underlying DSP graph compiler, see **[Compilation & Backends by OS (DSP)](./dsp-compilation.md)**.

---

## Quick Start

### 1. Check WebGPU runner availability

```bash
kompile local-models web-status
```

### 2. Compile a local model for WebGPU

`web-compile` exports a WebGPU-ready `.sdz` archive containing `plan.bin` (SDWP v1), deduplicated WebGPU-legal `artifacts/webgpu/*.spv` kernels, zero-copy `STORED` `.sdnb` weight shards, and companion tokenizer assets (`tokenizer.json`, `tokenizer_config.json`):

```bash
# Compile a cached model ID or direct .sdz path (WebGPU 1.0 core — runs on every compliant browser GPU)
kompile local-models web-compile <model-id|path.sdz> \
  --output ~/.kompile/models/web/<name>/model.sdz \
  --force

# Optional: enable WebGPU adapter extensions when targeting GPUs that expose them
# (e.g. modern AMD RDNA 3, NVIDIA RTX, Apple Silicon)
kompile local-models web-compile <model-id|path.sdz> \
  --output ~/.kompile/models/web/<name>/model.sdz \
  --allow-f16 --allow-subgroups --force
```

| Flag | Purpose |
|---|---|
| `--output <out.sdz>` | Destination path for the compiled WebGPU `.sdz` bundle |
| `--allow-f16` | Allow WebGPU `shader-f16` native 16-bit storage/math in exported SPIR-V |
| `--allow-subgroups` | Allow WebGPU `subgroups` (`wave32`/`wave64`) shuffle reductions in exported SPIR-V |
| `--force` | Recompile even if an exported WebGPU `.sdz` already exists |
| `--progress-jsonl` | Stream structured NDJSON compilation progress frames to stdout |

### 3. Run in the browser

**Option A — Inside the Kompile Web Harness (`:8081`):**
- Open **`/#/models`** (**Models & Post-Training Studio**), click **Prepare for WebGPU** (or pick an already-compiled `web/...` model), and click **Launch WebGPU Runner**.
- Or open a direct chat URL:
  ```text
  https://<host>:8081/#/chat?provider=browser-webgpu&model=web%2F<model-dir>%2Fmodel
  ```

**Option B — Standalone CLI web server:**
```bash
kompile local-models web-serve <model-id|path.sdz> --host 127.0.0.1 --port 8088 --open
```

> [!IMPORTANT]
> **Zero-Certificate LAN & Tailscale WebGPU Access (Default):** Browsers only expose `navigator.gpu` in a **Secure Context** (`http://localhost`, `http://*.localhost`, Chrome-trusted LAN origins, or browser-trusted `https://`). By default, `kompile web start` serves clean plain HTTP on `:8081` (auto-enabling HTTPS only when a real browser-trusted Let's Encrypt certificate is configured—never forcing remote browsers into an untrusted Local CA warning wall):
> - **Local (`http://localhost:8081`):** Zero-warning SecureContext out of the box.
> - **Any remote browser (Firefox, Chrome, Safari, Edge) — zero certs:** Run `kompile web connect <peer|host:port>` on your client machine. It starts a local loopback proxy and opens `http://<peer>.localhost:18081` — full WebGPU + OPFS with **zero certificates or CA installs**, over plain LAN or Tailscale.
> - **Direct Chrome / Edge / Brave LAN HTTP (`http://192.168.x.x:8081`) — zero certs:** Run `kompile web trust-browser` once (auto-discovers local LAN/Tailscale IPs and registered peers from `~/.kompile/sync/peers/*.json` and installs Chromium's official `OverrideSecurityRestrictionsOnInsecureOrigin` policy, or prints the `chrome://flags` entry).
> - **Real Let's Encrypt HTTPS for all browsers & phones (LAN or Tailscale):** Pass `--acme-domain <hostname>` (with `CLOUDFLARE_API_TOKEN` or `--acme-dns-cmd <hook>`) to `kompile web start` for built-in pure-Java ACME v2 DNS-01 issuance and auto-renewal (no exposed port 80/443 needed; works with private `192.168.x.x` / `100.x.x.x` `A` records). Tailscale HTTPS (`tailscale cert`) and custom PEM (`--tls-cert` / `--tls-key`) are also supported.

---

## Architecture: 3-Layer Compilation & Lowering

Kompile avoids bespoke runtime shader rewrites by compiling WebGPU plans through the same multi-layer compiler stack used for native Vulkan, CUDA, and CPU backends:

```text
  Layer 1 — SameDiff / GGUF Importer & Graph Cleanup
  ├── QuantizedLinear preserves packed GGML Q4_0 / Q8_0 / Q4_K / Q5_K / Q6_K weights (ggml_qmatmul)
  └── WebPlanCompileSubprocessMain prunes duplicate lm_logits and unused KV intermediates
                          │
                          ▼
  Layer 2 — DSP / KernelSpec + Vulkan MLIR→SPIR-V Lowering (libnd4j)
  ├── WebPlanExporter:
  │   ├── laneDispatchRuns + vulkanRowDispatchRangeCarrier (multi-op range fusion within WebGPU binding limits)
  │   ├── planVulkanDirectGgmlQmatmulCollapsed (stage 1001 standalone, stage 1002 inline fused epilogue, 0 scratch)
  │   ├── Single-consumer cast(HALF→FLOAT32) + matmul folding into mixed-dtype VulkanCoalescedMatmulToSpirv
  │   ├── planVulkanCausalConv1d single-dispatch conv collapse
  │   └── Reusable colored stage scratch arenas (WebBufferDesc.colorId)
  ├── VulkanOpLowerings:
  │   ├── Direct-dequant ggml_qmatmul for Q4_0, Q8_0, Q4_K (native i32 + vec4<f32>), Q5_K, Q6_K
  │   └── Subgroup shuffle fast path (--allow-subgroups) + uniform-control-flow workgroup shmem fallback (WebGPU 1.0 core)
  └── WebGpuSpirvLowering:
      ├── SPIR-V 1.3 Shader profile (no PushConstant, no BDA, no i64/f64/i8/i16 storage)
      ├── Shared legalization: soft-f64, i64→2×u32, packed u32 storage for i8/f16, subnormal-safe f32
      └── WebGpuSpirvPreparePass: WGSL signedness legalizations (SNegate, SDiv/SRem/SMod, ArithmeticShift,
          ConvertSToF, ConvertFToS), non-finite float bitcasts, magic-rounding → RoundEven
                          │
                          ▼
  Layer 3 — Browser WASM Executor (sdx_web_runtime_bg.wasm)
  ├── Zero-copy ZIP64 .sdz HTTP Range streaming (16 MiB chunks, ~64 MiB peak JS/WASM RAM)
  ├── OPFS browser weight cache keyed by modelId + ETag (0 network GETs on reload)
  ├── In-browser Naga SPIR-V → WGSL translation & validation
  ├── Generic dataflow weight-invariant init hoisting (executed once at load)
  └── Linear-scan GPU arena pooling, pre-built GPUBindGroups, on-GPU recurrent state loopbacks,
      pipelined command submission (64 dispatches/submit for GPU/CPU overlap & TDR safety)
```

### Why Quantized Direct-Dequant Matters on Integrated GPUs

Autoregressive LLM token generation is almost purely **memory-bandwidth bound**. Reading an unfused `FP16 → FP32` cast followed by an `FP32` matmul moves `2 + 4 + 4 = 10` bytes per weight across memory; Layer 2 direct-dequant reads only the packed weights once and accumulates in registers:

| LFM2.5-1.2B-Instruct Variant | Download | Peak GPU VRAM | DRAM Traffic / Token | Active Shaders / Steps | Chrome 131 RTX 4090 (E2E) | AMD Radeon 780M (RDNA 3) |
|---|---|---|---|---|---|---|
| Unfused FP16 (baseline) | 2.62 GB | 3,150 MiB | 12.43 GiB/tok | 65 / 1,003 | 34.5 → 56.1 tok/s | ~5 tok/s |
| **Layer 2 Fused FP16** | 2.62 GB | 2,495 MiB (`-655 MiB`) | **2.46 GiB/tok** (**5.1× less**) | 58 / 845 | **98.5 – 108.0 tok/s** | **26.4 – 28 tok/s** (~73.4 GB/s) |
| **Layer 2 Direct-Dequant Q4_K_M** | **1.20 GB** | **1,219 MiB** (`-1,931 MiB`) | **0.69 GiB/tok** (**18.0× less**) | **44 / 535** (`457` passes) | **165.1 – 166.4 tok/s** (`0.90 ms` encode + `4.98 ms` GPU) | ~55–70 tok/s bandwidth ceiling |

On an integrated APU sharing 60–100 GB/s DDR5/LPDDR5 memory (such as an AMD Radeon 780M), Layer 2 fused FP16 already reaches ~85–90% of physical memory bandwidth (`~73.4 GB/s` → `26.4 tok/s`), and **Q4_K_M direct-dequant** cuts per-token memory traffic another **3.6×** while halving download size and VRAM.

---

## OPFS Weight Caching & Deduplication

- On first load, the browser streams `.sdz` weight slices via HTTP `Range` requests (`GET /api/agents/chat/sources/local-models/web-runner/model?modelId=...`) and persists them into the browser's Origin Private File System (OPFS) keyed by `modelId` and the server's `ETag`.
- Subsequent page loads or chats read weights straight from OPFS with **0 network weight GETs** (status bar shows `cached locally`).
- When a model is recompiled on the server, its `ETag` changes and the browser automatically refreshes the cache. You can also click **Clear cache** or **Unload** directly in the WebGPU chat status bar.

---

## REST API & Diagnostics Telemetry

The Kompile Web Harness exposes the WebGPU runner and diagnostics collector under `/api/agents/chat/sources/local-models/web-runner`:

| Method & Endpoint | Description |
|---|---|
| `GET /status` | Runner health, bundled `sdx_web_runtime_bg.wasm` byte size, in-browser SPIR-V compiler status, and available models |
| `POST /prepare` | Start an asynchronous `web-compile` job for a local model |
| `GET /prepare` / `GET /prepare/{jobId}` | List or inspect WebGPU compilation jobs |
| `GET /prepare/{jobId}/stream` | Server-Sent Events (SSE) progress stream for a compilation job |
| `POST /prepare/{jobId}/cancel` | Cancel an in-progress compilation job |
| `GET/HEAD /model?modelId=...` | Range-capable `.sdz` streaming endpoint with `ETag` support for OPFS caching |
| `GET/HEAD /companion?modelId=...&file=...` | Serve companion tokenizer/config files (`tokenizer.json`, `tokenizer_config.json`, etc.) |
| `GET /app/` & `/app/pkg/sdx_web_runtime*` | Self-contained browser runner HTML, JS host, and WASM runtime |
| `POST /diagnostics` | Record a browser WebGPU telemetry snapshot (in-memory 100-entry ring buffer + JSONL append) |
| `GET /diagnostics?limit=25` | Retrieve recent browser WebGPU telemetry snapshots (newest first, hydrated from disk across restarts) |
| `GET /tls/status` | Inspect active HTTPS certificate mode (`ACME_LETS_ENCRYPT`, `TAILSCALE_LETS_ENCRYPT`, `CUSTOM_CERT`, `LOCAL_CA`, or `NONE`), SANs, and leaf validity days |
| `GET/HEAD /tls/ca.crt` | Download the public `kompile-root-ca.crt` PEM certificate (never exposes private keys) |
| `GET/HEAD /tls/kompile-ca.mobileconfig` | 1-tap Apple Configuration Profile (`com.apple.security.root`) for iOS, iPadOS, and macOS |
| `GET/HEAD /tls/kompile-root-ca.cer` | X.509 DER certificate for 1-tap Windows and Android trust installation |
| `GET/HEAD /tls/install-ca.sh` | Self-contained Linux 1-click CA installer (auto-detects Fedora/Debian/Arch/NSS and uses `pkexec` desktop dialog or `sudo`) |

### Inspecting Client GPU Telemetry from the Server

`BrowserWebGpuChatService` automatically posts structured telemetry on `load_ready`, `generation_complete`, `load_error`, `generation_error`, and `webgpu_unavailable`, and also exposes the latest snapshot in DevTools at `window.__kompileWebGpuDiagnostics`.

Each report is enriched server-side with `receivedAt`, `remoteAddr`, and `userAgent`, and appended to `~/.kompile/logs/webgpu-diagnostics.jsonl`. Captured fields include:
- **Adapter & browser profile**: `adapter.info` (`vendor`, `architecture`, `device`, `description`, `subgroupMinSize`, `subgroupMaxSize`), `isFallbackAdapter`, sorted `features` (`shader-f16`, `subgroups`, `timestamp-query`, etc.), `limits` (`maxBufferSize`, `maxStorageBufferBindingSize`, `maxStorageBuffersPerShaderStage`, `maxComputeWorkgroupStorageSize`), OS/browser/WebGL renderer summary, `isSecureContext`.
- **Plan & memory summary**: `numShaders`, `numSteps`, `allocatedGpuBytes`, `hoistedInitSteps`, `hoistedPersistentBytes`.
- **Separated prefill vs steady-state decode timings**: `promptTokens`, `prefillMs`, `ttftMs` (includes prefill GPU drain), `completionTokens`, `decodeTokPerSec`, `steadyAvgWriteMs`, `steadyAvgRunMs` (WASM command encoding), and `steadyAvgSampleMs` (GPU execution + logits readback).

Pull the latest remote browser reports directly from the harness:

```bash
curl -sk "https://localhost:8081/api/agents/chat/sources/local-models/web-runner/diagnostics?limit=10" | \
  jq '.entries[] | {event, remoteAddr, modelId, gpu: .adapter.info.description, decodeTokPerSec, ttftMs, steadyRunMs: .steadyAvgRunMs, steadySampleMs: .steadyAvgSampleMs, allocMiB: ((.planSummary.allocatedGpuBytes // 0) / 1048576 | floor)}'
```

---

## Troubleshooting

| Symptom | Cause & Fix |
|---|---|
| Browser reports WebGPU is unavailable on a remote LAN IP (`http://192.168.x.x:8081`) | Non-localhost HTTP is not a WebGPU Secure Context. Run `kompile web connect <peer\|host:port>` for zero-cert `http://*.localhost` access in **any** browser (Firefox/Chrome/Safari), run `kompile web trust-browser` once for direct LAN HTTP in Chrome/Edge, or pass `--acme-domain <domain>` for real Let's Encrypt HTTPS. |
| `buffer map_async failed (BufferAsyncError)` on Windows Firefox or multi-turn chat | Caused by queuing hundreds of unsynchronized prefill passes past Windows' 2s D3D12 TDR timeout. `sdx_web_runtime` now paces prefill adaptively via `sync_gpu()`, reuses exact multi-turn KV/conv prefixes, and automatically invalidates/reloads a lost WebGPU device on the next turn. Hard-refresh (`Ctrl+Shift+R`) to pick up the updated JS/WASM bundle. |
| Chrome on Linux (AMD/Intel APU) warns WebGPU is unavailable even over HTTPS | Ensure Vulkan is active in Chrome (`chrome://gpu` should show `WebGPU: Hardware accelerated` and Vulkan enabled; on Linux Mesa/RADV you may need `--enable-unsafe-webgpu` or `chrome://flags/#enable-unsafe-webgpu` depending on Chrome version and driver). |
| Slow first load over Wi-Fi/LAN | First load downloads the `.sdz` weight shards (`1.20 GB` for Q4_K_M vs `2.62 GB` for FP16) into OPFS; subsequent loads read locally with `0` weight GETs. Prefer Q4_K_M models for remote browsers and integrated GPUs. |
| Stale weights or shaders after recompiling a model | Click **Clear cache** in the WebGPU chat bar (or reload; `ETag` mismatch also triggers an automatic refresh). |

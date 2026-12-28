---
title: Docker, GPU Compose & Mobile Phone Harnesses
description: Pull Kompile from GitHub Container Registry (ghcr.io/getkompile/kompile), deploy Docker Compose stacks for CPU, NVIDIA CUDA, AMD ZLUDA, Vulkan, and companion apps, or install Kompile's Android and iOS mobile phone harnesses.
---

# Docker, GPU Compose & Mobile Phone Harnesses

Run Kompile from official multi-architecture containers on **GitHub Container Registry (GHCR)**, attach NVIDIA CUDA, AMD ROCm/ZLUDA, or Vulkan GPUs for `local-runtime`, or run Kompile directly on Android and iOS phones.

---

## 1. Pull from GitHub Container Registry (GHCR)

Official `linux/amd64` and `linux/arm64` images are built from verified GitHub Release archives and published automatically on every release at **[`ghcr.io/getkompile/kompile`](https://github.com/GetKompile/kompile/pkgs/container/kompile)**:

```bash
# Pull the latest release image (linux/amd64 and linux/arm64)
docker pull ghcr.io/getkompile/kompile:latest

# Or pin a specific release version
docker pull ghcr.io/getkompile/kompile:0.1.0-rc.3

# Verify the binary
docker run --rm ghcr.io/getkompile/kompile:latest --version
```

### Quick single-container launch

```bash
# Terminal CLI harness in your current project directory
docker run --rm -it \
  -v "$(pwd)":/workspace \
  -v kompile-home:/home/kompile/.kompile \
  ghcr.io/getkompile/kompile:latest chat

# Browser Web Harness on http://localhost:8081
docker run --rm -it \
  -p 8081:8081 \
  -v "$(pwd)":/workspace \
  -v kompile-home:/home/kompile/.kompile \
  ghcr.io/getkompile/kompile:latest chat --web --web-port 8081
```

---

## 2. Docker Compose Examples (`local-runtime` Hardware Matrix)

Ready-to-run Compose files live in **[`deploy/docker-compose/`](https://github.com/GetKompile/kompile/tree/main/deploy/docker-compose)** in the repository.

Every configuration mounts two persistent named volumes:

- `kompile-home` → `/home/kompile/.kompile` — persists your config, memory, `.kgraph` state, and any installed **`local-runtime`** overlay (`lib/kompile-local-runtime.jar` + `lib/backends/*`).
- `kompile-cache` → `/home/kompile/.cache/kompile` — persists downloaded HuggingFace GGUF and embedding weights across container restarts and image upgrades.

Because Kompile's launcher automatically loads `/home/kompile/.kompile/lib/kompile-local-runtime.jar` and `/home/kompile/.kompile/lib/backends/*`, you only run the one-time `local-runtime-init` bootstrap once per GPU profile.

| Hardware Profile | Compose Files | `KOMPILE_LOCAL_BACKEND` | Platforms |
|---|---|---|---|
| **Slim CLI + Web Harness (`:8081`)** | `compose.yml` | *(none — cloud APIs or remote peers)* | `linux/amd64`, `linux/arm64` |
| **CPU Local Runtime** | `compose.yml` | `cpu` or `cpu-avx2` | `linux/amd64`, `linux/arm64` |
| **NVIDIA CUDA 12.9** | `compose.yml` + `compose.cuda.yml` | `cuda-12.9` | `linux/amd64` |
| **NVIDIA CUDA 13.1 / Grace Blackwell / DGX Spark** | `compose.yml` + `compose.cuda.yml` | `cuda-13.1` | `linux/amd64`, `linux/arm64` |
| **AMD ROCm via ZLUDA** | `compose.yml` + `compose.amd-zluda.yml` | `zluda-rocm-7.2.4` or `zluda-rocm-10.0.0` | `linux/amd64` |
| **Vulkan GPU (AMD, Intel, NVIDIA)** | `compose.yml` + `compose.vulkan.yml` | `vulkan` or `vulkan-compile` | `linux/amd64`, `linux/arm64` |
| **Full Companion Workspace (`:8081`, `:8082`, `:8083`)** | `compose.yml` + `compose.companions.yml` (+ any GPU overlay) | Any of the above | `linux/amd64`, `linux/arm64` |

> [!NOTE]
> **Apple Silicon (macOS Metal / MPS):** Docker Desktop on macOS runs Linux containers inside a Linux VM without native Metal GPU passthrough. To use the `macosx-arm64-mps-compile` `local-runtime` backend on Apple Silicon, install Kompile natively via `install.sh` and run `kompile install local-runtime`.

### Base setup (`compose.yml`) — Slim Web Harness or CPU `local-runtime`

```yaml
# deploy/docker-compose/compose.yml
services:
  kompile:
    image: ghcr.io/getkompile/kompile:${KOMPILE_TAG:-latest}
    restart: unless-stopped
    command: ["chat", "--web", "--web-port", "8081"]
    ports:
      - "${KOMPILE_WEB_PORT:-8081}:8081"
    environment:
      - OPENAI_API_KEY=${OPENAI_API_KEY:-}
      - ANTHROPIC_API_KEY=${ANTHROPIC_API_KEY:-}
      - GEMINI_API_KEY=${GEMINI_API_KEY:-}
      - HF_TOKEN=${HF_TOKEN:-}
    volumes:
      - ${KOMPILE_WORKSPACE:-.}:/workspace
      - kompile-home:/home/kompile/.kompile
      - kompile-cache:/home/kompile/.cache/kompile
    working_dir: /workspace

  local-runtime-init:
    image: ghcr.io/getkompile/kompile:${KOMPILE_TAG:-latest}
    profiles: ["bootstrap"]
    command:
      - install
      - local-runtime
      - --dir
      - /home/kompile/.kompile
      - --backend
      - ${KOMPILE_LOCAL_BACKEND:-cpu}
      - --force
    volumes:
      - kompile-home:/home/kompile/.kompile
      - kompile-cache:/home/kompile/.cache/kompile

volumes:
  kompile-home:
  kompile-cache:
```

```bash
cd deploy/docker-compose

# Cloud-API / remote-peer Web Harness (no local-runtime needed)
docker compose up -d

# Or enable CPU local-runtime (dense embeddings, local .kgraph, CPU GGUF)
KOMPILE_LOCAL_BACKEND=cpu-avx2 docker compose --profile bootstrap run --rm local-runtime-init
docker compose up -d
```

### NVIDIA CUDA GPUs (`compose.cuda.yml`)

Requires the [NVIDIA Container Toolkit](https://docs.nvidia.com/datacenter/cloud-native/container-toolkit/latest/install-guide.html) on the host.

```yaml
# deploy/docker-compose/compose.cuda.yml (overlay on compose.yml)
services:
  kompile:
    environment:
      - NVIDIA_VISIBLE_DEVICES=${NVIDIA_VISIBLE_DEVICES:-all}
      - NVIDIA_DRIVER_CAPABILITIES=compute,utility
    shm_size: ${KOMPILE_SHM_SIZE:-4g}
    deploy:
      resources:
        reservations:
          devices:
            - driver: nvidia
              count: ${NVIDIA_GPU_COUNT:-all}
              capabilities: [gpu]
```

```bash
cd deploy/docker-compose

# 1. One-time install of CUDA local-runtime into the persistent volume
#    Use cuda-12.9 (x86_64) or cuda-13.1 (x86_64 / ARM64 Grace Blackwell / DGX Spark)
KOMPILE_LOCAL_BACKEND=cuda-12.9 \
  docker compose -f compose.yml -f compose.cuda.yml --profile bootstrap run --rm local-runtime-init

# 2. Start Web Harness (:8081) with GPU access
docker compose -f compose.yml -f compose.cuda.yml up -d

# 3. Verify GPU detection & download a local GGUF model
docker compose -f compose.yml -f compose.cuda.yml exec kompile kompile install local-runtime --status
docker compose -f compose.yml -f compose.cuda.yml exec kompile kompile local-models download Qwen/Qwen2.5-0.5B-Instruct-GGUF
```

**Share this NVIDIA GPU with laptops & mobile devices over pinned mutual TLS (`:7337`):**

```bash
docker compose -f compose.yml -f compose.cuda.yml --profile peer-gpu up -d kompile-peer-gpu
```

### AMD ROCm GPUs via ZLUDA (`compose.amd-zluda.yml`)

Passes `/dev/kfd`, `/dev/dri`, `video`/`render` groups, and host `/opt/rocm` into the container for AMD `zluda-rocm-7.2.4` (default) or `zluda-rocm-10.0.0` (ROCm 10 / TheRock):

```yaml
# deploy/docker-compose/compose.amd-zluda.yml (overlay on compose.yml)
services:
  kompile:
    devices:
      - /dev/kfd:/dev/kfd
      - /dev/dri:/dev/dri
    group_add:
      - video
      - render
    security_opt:
      - seccomp:unconfined
    ipc: host
    shm_size: ${KOMPILE_SHM_SIZE:-4g}
    environment:
      - ROCM_PATH=/opt/rocm
      - LD_LIBRARY_PATH=/opt/rocm/lib:/opt/rocm/lib64
      - HSA_OVERRIDE_GFX_VERSION=${HSA_OVERRIDE_GFX_VERSION:-}
      - HIP_VISIBLE_DEVICES=${HIP_VISIBLE_DEVICES:-0}
    volumes:
      - ${ROCM_HOST_PATH:-/opt/rocm}:/opt/rocm:ro
```

```bash
cd deploy/docker-compose

# 1. One-time install of AMD ZLUDA local-runtime (zluda-rocm-7.2.4 or zluda-rocm-10.0.0)
KOMPILE_LOCAL_BACKEND=zluda-rocm-7.2.4 \
  docker compose -f compose.yml -f compose.amd-zluda.yml --profile bootstrap run --rm local-runtime-init

# 2. Start Web Harness (:8081) with AMD GPU passthrough
docker compose -f compose.yml -f compose.amd-zluda.yml up -d
```

### Vulkan GPUs (`compose.vulkan.yml`) — AMD, Intel & NVIDIA

Works across AMD, Intel, and NVIDIA GPUs on both `linux/amd64` and `linux/arm64`. The overlay builds a minimal 4-line layer on top of `ghcr.io/getkompile/kompile` adding `libvulkan1` and `mesa-vulkan-drivers`, mounts `/dev/dri` and `/usr/share/vulkan/icd.d`, and installs the `vulkan` (or `vulkan-compile`) `local-runtime` backend:

```bash
cd deploy/docker-compose

# 1. One-time install of Vulkan local-runtime
KOMPILE_LOCAL_BACKEND=vulkan \
  docker compose -f compose.yml -f compose.vulkan.yml --profile bootstrap run --rm local-runtime-init

# 2. Build the Vulkan ICD layer and start Web Harness (:8081)
docker compose -f compose.yml -f compose.vulkan.yml up -d --build
```

### Running All Kompile Sub-Applications (`compose.companions.yml`)

Kompile splits its web surfaces into independent modular sub-applications so you can run only the surfaces you need — or launch the entire workspace together with inter-container service discovery (`KOMPILE_CHAT_URL`, `KOMPILE_CRAWL_MANAGER_URL`, `KOMPILE_CONTEXTUAL_INTELLIGENCE_URL`, `KOMPILE_CODING_TOOLS_URL`, `KOMPILE_MODEL_STAGING_URL`):

| Sub-Application | Service Name | Port | Launch Command Inside Container | What It Serves |
|---|---|---|---|---|
| **Web Chat Harness** | `kompile` *(base)* | **`:8081`** | `kompile chat --web --web-port 8081` | Interactive chat, `/channels`, `/integrations`, `/sources`, live MCP traces |
| **Crawl Manager** | `crawl-manager` | **`:8082`** | `kompile web --app crawl-manager --port 8082 --no-open` | Managed document/connector crawl pool, schedules, chunks, Graph-Matrix Authority (`:8096`) |
| **Contextual Intelligence** | `contextual-intelligence` | **`:8083`** | `kompile web --app contextual-intelligence --port 8083 --no-open` | Graph Explorer, `.kgraph`, Fact Sheets, OWL-RL, GraphRAG QA |
| **Coding Tools** | `coding-tools` | **`:8084`** | `kompile web --app coding-tools --port 8084 --no-open` | Diff Index, staged Drafts, Code Index, build provenance, Test Milestones, scripts |
| **Model Staging** | `model-staging` | **`:8090`** | `kompile web --app model-staging --port 8090 --no-open` | HuggingFace downloads, ONNX/TF/GGUF → `.sdz` conversion, quantization, OpenAI `/v1` API |
| **Pipeline Serving** | *(worker binary)* | *(on-demand)* | Staged by `companions-init` (`kompile install pipeline-serving`) | Isolated worker for versioned Unified Pipelines (`pipeline` MCP tool) |
| **Admin Console** *(optional)* | `admin-console` (`--profile admin`) | **`:8080`** | `kompile web --app admin --port 8080 --no-open --no-staging` | Full `kompile-app-main` / `kompile-server` admin console |

```bash
cd deploy/docker-compose

# 1. One-time: install all modular sub-applications into the shared persistent kompile-home volume
docker compose -f compose.yml -f compose.companions.yml --profile bootstrap run --rm companions-init

# 2. Launch the full workspace (:8081 Web Chat, :8082 Crawl Manager, :8083 Contextual Intelligence,
#    :8084 Coding Tools, :8090 Model Staging) — optionally stack a GPU preset like compose.dgx-spark.yml
docker compose -f compose.yml -f compose.companions.yml up -d

# Or launch just the sub-applications you want:
docker compose -f compose.yml -f compose.companions.yml up -d kompile coding-tools contextual-intelligence

# 3. Optional: also install and start the :8080 Admin Console (kompile-app)
docker compose -f compose.yml -f compose.companions.yml --profile admin-bootstrap run --rm admin-init
docker compose -f compose.yml -f compose.companions.yml --profile admin up -d admin-console
```

---

## 3. Multi-Peer Federated Docker Compose (`compose.multi-peer.yml`)

Run a full **3-peer encrypted Kompile mesh** (`peer-hub`, `peer-worker-a`, `peer-worker-b`) on an isolated Docker bridge network (`kompile-peers`) to test or deploy federated memories, transcripts, skills, artifact distribution, model offloading, and two-way agent mailboxes.

```mermaid
flowchart LR
    subgraph Hub["peer-hub (Web :8081 · TLS :7337)"]
      HL["peer-hub-listener\n--allow-artifacts --allow-models"]
      HW["peer-hub-web (:8081)"]
      HV[("peer-hub-home\n(isolated ~/.kompile)")]
      HL --- HV
      HW --- HV
    end

    subgraph WA["peer-worker-a (Web :18081 · TLS :7337)"]
      WAL["peer-worker-a-listener"]
      WAW["peer-worker-a-web (:18081)"]
      WAV[("peer-worker-a-home\n(isolated ~/.kompile)")]
      WAL --- WAV
      WAW --- WAV
    end

    subgraph WB["peer-worker-b (Web :28081 · TLS :7337)"]
      WBL["peer-worker-b-listener"]
      WBW["peer-worker-b-web (:28081)"]
      WBV[("peer-worker-b-home\n(isolated ~/.kompile)")]
      WBL --- WBV
      WBW --- WBV
    end

    WA <-->|"Pinned TLS\ntls://peer-hub:7337"| Hub
    WB <-->|"Pinned TLS\ntls://peer-hub:7337"| Hub
    WB <-->|"Pinned TLS\ntls://peer-worker-a:7337"| WA
```

> [!IMPORTANT]
> **Isolated `~/.kompile` volumes are mandatory per peer:** Kompile intentionally rejects pairing two processes that share the same `~/.kompile` home directory (`same Kompile home`). [`compose.multi-peer.yml`](https://github.com/GetKompile/kompile/blob/main/deploy/docker-compose/compose.multi-peer.yml) gives each peer its own named volume (`peer-hub-home`, `peer-worker-a-home`, `peer-worker-b-home`) while sharing only your project `/workspace`.

### Launch and pair the 3-peer mesh

```bash
cd deploy/docker-compose

# 1. Start all three peers (pinned-TLS listeners + Web Harnesses on :8081, :18081, :28081)
docker compose -f compose.multi-peer.yml up -d

# 2. Pair the peers into a two-way mesh and attach unified harness sources
docker compose -f compose.multi-peer.yml --profile pair run --rm peer-pair-init

# 3. Verify pinned-TLS reachability, federated search, and agent mailbox messaging
docker compose -f compose.multi-peer.yml exec peer-worker-a-web kompile peer status peer-hub
docker compose -f compose.multi-peer.yml exec peer-worker-a-web kompile sources test peer-hub
docker compose -f compose.multi-peer.yml exec peer-worker-a-web \
  kompile peer send peer-hub --message "Worker A ready for delegated subtasks"
docker compose -f compose.multi-peer.yml exec peer-hub-web kompile peer inbox
```

### Hardening for multi-host / VPN production deployments

`compose.multi-peer.yml` keeps `:7337` private to the internal `kompile-peers` bridge network. When federating **across separate physical hosts over WireGuard, Tailscale, or a corporate VPN**:

1. Add `--no-broadcast` to `kompile peer listen` so LAN UDP discovery (`:7338`) and TLS auto-pair stay disabled.
2. Pair explicitly with the listener's 64-character SHA-256 certificate fingerprint and an out-of-band `chmod 600` bearer token file:
   ```bash
   kompile peer add peer-hub \
     --address tls://<HUB_VPN_IP>:7337 \
     --fingerprint <HUB_SHA256_FINGERPRINT> \
     --token-file ~/.kompile/peer/hub.token \
     --yes
   ```
3. See **[Connecting Peers & Remote Storage](./peer-walkthroughs.md)** for full security guidance, write offloading (`default_write_for=transcripts,memories`), and GPU model sharing.

---

## 4. Hardware-Optimized Presets (DGX Spark, Strix Halo & RTX Workstations)

Beyond the generic GPU overlays above, [`deploy/docker-compose/`](https://github.com/GetKompile/kompile/tree/main/deploy/docker-compose) ships dedicated presets tuned for flagship **unified-memory APUs** and **discrete workstation GPUs**.

> [!TIP]
> **Why unified-memory APUs need a memory ceiling (`SD_MAX_DEVICE_BYTES`):** On 128 GB unified-memory systems like **NVIDIA DGX Spark (GB10)** and **AMD Strix Halo (`gfx1151`)**, Kompile's native engine automatically evicts duplicate host-primary copies of frozen GPU weights once a compiled plan reaches steady-state replay so a 20+ GB model is never held twice in LPDDR5X. Setting `SD_MAX_DEVICE_BYTES` caps the GPU memory pool cleanly below physical RAM so Linux and the JVM keep comfortable headroom.

### NVIDIA DGX Spark / Lenovo ThinkStation PGX (`compose.dgx-spark.yml`)

- **Target hardware:** NVIDIA GB10 (`sm_121` Blackwell, `linux/arm64`, 128 GB unified LPDDR5X)
- **Local runtime:** `cuda-13.1` (`local-runtime-linux-arm64-cuda-13.1-compile.zip`) running natively on `linux/arm64`
- **Container tuning:** `SD_MAX_DEVICE_BYTES=107374182400` (~100 GiB GPU ceiling), `shm_size: 16g`, `ulimits.memlock: -1`
- **Native acceleration highlights:** Built-in Blackwell FP8/NVFP4 kernels and automatic MTP speculative decoding (`nvidia/Qwen3.6-27B-NVFP4`, Gemma-4-31B, Qwen4)

```bash
cd deploy/docker-compose

# 1. One-time install of the ARM64 CUDA 13.1 local-runtime overlay
docker compose -f compose.yml -f compose.dgx-spark.yml --profile bootstrap run --rm local-runtime-init

# 2. Start Web Harness (:8081)
docker compose -f compose.yml -f compose.dgx-spark.yml up -d

# 3. Recommended large-context settings for 128 GB unified memory
docker compose -f compose.yml -f compose.dgx-spark.yml exec kompile \
  kompile local-models config <model-id> \
  --max-prefill 32k --max-kv-cache 64k --prefill-chunk 2048 --persistent-prefix-cache on

# 4. Optional: turn DGX Spark into a pinned-TLS LAN GPU peer (:7337) for laptops & phones
docker compose -f compose.yml -f compose.dgx-spark.yml --profile peer-gpu up -d kompile-peer-gpu
```

### AMD Ryzen AI Max+ 395 / Strix Halo (`compose.strix-halo.yml`)

- **Target hardware:** AMD Strix Halo (`gfx1151` RDNA 3.5 iGPU, `linux/amd64`, 32 / 64 / 128 GB unified LPDDR5X)
- **Local runtime (ROCm / ZLUDA):** Defaults to `zluda-rocm-10.0.0` (ROCm 10 / TheRock native `gfx1151` lane; override with `KOMPILE_LOCAL_BACKEND=zluda-rocm-7.2.4` on ROCm 7.2.x hosts)
- **Container tuning:** `/dev/kfd`, `/dev/dri`, `video`/`render` groups, `/opt/rocm:ro`, `ipc: host`, `shm_size: 16g`, `ulimits.memlock: -1`, and `SD_MAX_DEVICE_BYTES=103079215104` (~96 GiB default for 128 GB systems; set `KOMPILE_MAX_DEVICE_BYTES=51539607552` on 64 GB or `25769803776` on 32 GB)
- **Host Linux note:** Ensure your BIOS UMA split or Linux kernel `amdgpu` GTT/TTM pool (`amdgpu.gttsize` / `ttm.pages_limit`) permits large unified GPU allocations.

```bash
cd deploy/docker-compose

# 1. One-time install of ROCm 10 / ZLUDA local-runtime for Strix Halo (gfx1151)
docker compose -f compose.yml -f compose.strix-halo.yml --profile bootstrap run --rm local-runtime-init

# 2. Start Web Harness (:8081) on 128 GB Strix Halo (override KOMPILE_MAX_DEVICE_BYTES for 64/32 GB)
docker compose -f compose.yml -f compose.strix-halo.yml up -d

# 3. Optional: share your Strix Halo APU over pinned mutual TLS (:7337)
docker compose -f compose.yml -f compose.strix-halo.yml --profile peer-gpu up -d kompile-peer-gpu
```

**Prefer Mesa RADV Vulkan on Strix Halo (no `/opt/rocm` required)?** Use the Vulkan overlay with `vulkan-compile` and the same unified-memory cap:

```bash
KOMPILE_LOCAL_BACKEND=vulkan-compile \
  docker compose -f compose.yml -f compose.vulkan.yml --profile bootstrap run --rm local-runtime-init

docker compose -f compose.yml -f compose.vulkan.yml up -d --build
```

### NVIDIA Discrete Workstation GPUs (`compose.rtx-workstation.yml`)

- **Target hardware:** NVIDIA RTX 5090 (Blackwell `sm_120`, 32 GB), RTX 4090 (Ada `sm_89`, 24 GB), RTX 3090 / A6000, or multi-GPU workstations (`linux/amd64`)
- **Local runtime:** `cuda-13.1` default (recommended for RTX 5090 / Blackwell) or `KOMPILE_LOCAL_BACKEND=cuda-12.9` for CUDA 12.9 hosts
- **Container tuning:** `shm_size: 8g`, `ulimits.memlock: -1`, optional `KOMPILE_MAX_DEVICE_BYTES` to preserve 1–2 GB desktop display headroom (for example `22548578304` on a 24 GB RTX 4090 or `30064771072` on a 32 GB RTX 5090)

```bash
cd deploy/docker-compose

# 1. Install cuda-13.1 (RTX 5090) or cuda-12.9 (RTX 4090 / CUDA 12.9 host)
KOMPILE_LOCAL_BACKEND=cuda-13.1 \
  docker compose -f compose.yml -f compose.rtx-workstation.yml --profile bootstrap run --rm local-runtime-init

# 2. Start Web Harness (:8081)
docker compose -f compose.yml -f compose.rtx-workstation.yml up -d

# 3. Recommended KV-cache config for 24-32 GB VRAM
docker compose -f compose.yml -f compose.rtx-workstation.yml exec kompile \
  kompile local-models config <model-id> \
  --max-prefill 16k --max-kv-cache 32k --kv-quant FP8 --persistent-prefix-cache on
```

---

## 5. Mobile Phone Harnesses (Android & iOS)

Kompile ships **two layers of native mobile harnesses** on **[GitHub Releases](https://github.com/GetKompile/kompile/releases)** — zero cloud inference required, with full `.kgraph` knowledge graph reasoning and on-device acceleration:

### A. Standalone Offline Mobile Graph-Chat Apps (`kompile-chat-local`)

Install Kompile's ready-to-run mobile chat and local `.kgraph` reasoning app directly onto an Android phone or build/sign the iOS Metal archive:

| Platform & Accelerator | Release Asset (`v0.1.0-rc.3`) | On-Device Engine |
|---|---|---|
| **Android ARM64 (Vulkan GPU)** | [`kompile-chat-local-0.1.0-rc.3-android-vulkan-debug-release-provider.apk`](https://github.com/GetKompile/kompile/releases/download/v0.1.0-rc.3/kompile-chat-local-0.1.0-rc.3-android-vulkan-debug-release-provider.apk) ([`.sha256`](https://github.com/GetKompile/kompile/releases/download/v0.1.0-rc.3/kompile-chat-local-0.1.0-rc.3-android-vulkan-debug-release-provider.apk.sha256)) | SDX Vulkan GPU lowering & replay (`.sdz`) + `SDX_GGUF_AOT` (`.gguf`) + native `.kgraph` reasoning |
| **Android ARM64 (Google Pixel / Tensor G3)** | [`kompile-chat-local-0.1.0-rc.3-android-tensorG3-debug-release-provider.apk`](https://github.com/GetKompile/kompile/releases/download/v0.1.0-rc.3/kompile-chat-local-0.1.0-rc.3-android-tensorG3-debug-release-provider.apk) ([`.sha256`](https://github.com/GetKompile/kompile/releases/download/v0.1.0-rc.3/kompile-chat-local-0.1.0-rc.3-android-tensorG3-debug-release-provider.apk.sha256)) | libnd4j NNAPI pinned to Tensor G3 accelerator + native `.kgraph` reasoning |
| **Android ARM64 (Qualcomm Hexagon/HTP & Tensor G5)** | Build from source in [`kompile-chat-local/mobile/android/`](https://github.com/GetKompile/kompile/tree/main/kompile-chat-local/mobile/android) (`hexagon`, `tensorG5` flavors) | SDX Hexagon/HTP AOT replay / Google LiteRT-LM Tensor G5 NPU |
| **iOS ARM64 (Apple Metal)** | [`kompile-chat-local-0.1.0-rc.3-ios-ios-arm64-metal-Release-unsigned.xcarchive.zip`](https://github.com/GetKompile/kompile/releases/download/v0.1.0-rc.3/kompile-chat-local-0.1.0-rc.3-ios-ios-arm64-metal-Release-unsigned.xcarchive.zip) ([`.sha256`](https://github.com/GetKompile/kompile/releases/download/v0.1.0-rc.3/kompile-chat-local-0.1.0-rc.3-ios-ios-arm64-metal-Release-unsigned.xcarchive.zip.sha256)) | SDX Metal (`sdx.metal.v1`) + SwiftUI + native `KompileReasoning.xcframework` |

#### Sideloading an Android APK via ADB

```bash
# Verify the checksum first
sha256sum -c kompile-chat-local-0.1.0-rc.3-android-vulkan-debug-release-provider.apk.sha256

# Install on a connected Android ARM64 device (Android 9 / API 28+)
adb install -r kompile-chat-local-0.1.0-rc.3-android-vulkan-debug-release-provider.apk
```

### B. Embeddable Native AOT Mobile Harnesses (Android `.so` & iOS `.xcframework`)

Building your own Android (Kotlin/JNI) or iOS (Swift) app? Embed Kompile's ahead-of-time compiled native harness and local graph reasoning libraries directly — **zero JVM, zero Spring, and zero Gluon**:

| Library | Android ARM64 (`arm64-v8a`, API 28+) | iOS ARM64 (`iphoneos` + `iphonesimulator`, iOS 16+) |
|---|---|---|
| **Kompile CLI Harness (`kmh_*` 14-function C ABI)** | [`kompile-cli-mobile-aot-0.1.0-rc.3-android-arm64.zip`](https://github.com/GetKompile/kompile/releases/download/v0.1.0-rc.3/kompile-cli-mobile-aot-0.1.0-rc.3-android-arm64.zip) | [`kompile-cli-mobile-aot-0.1.0-rc.3-ios-arm64.xcframework.zip`](https://github.com/GetKompile/kompile/releases/download/v0.1.0-rc.3/kompile-cli-mobile-aot-0.1.0-rc.3-ios-arm64.xcframework.zip) |
| **Local Graph Reasoning (`kgr_*` C ABI)** | [`kompile-graph-reasoning-local-0.1.0-rc.3-android-arm64.zip`](https://github.com/GetKompile/kompile/releases/download/v0.1.0-rc.3/kompile-graph-reasoning-local-0.1.0-rc.3-android-arm64.zip) | [`kompile-graph-reasoning-local-0.1.0-rc.3-ios-arm64.xcframework.zip`](https://github.com/GetKompile/kompile/releases/download/v0.1.0-rc.3/kompile-graph-reasoning-local-0.1.0-rc.3-ios-arm64.xcframework.zip) |

See **[Embeddable AOT Mobile Harness (Android & iOS)](/concepts/mobile-embeddable-harness)** for the complete `kmh_*` C ABI reference, Kotlin/JNI & Swift integration walkthrough, and poll-based `hostTools` bridge.

---

## Next Steps

- **[Installation & Updates](./installation.md)** — native macOS, Linux, and Windows installation
- **[Local Models & `local-runtime`](/local-models/)** — managing GGUF models, dense embeddings, and offline `.kgraph` reasoning
- **[Embeddable AOT Mobile Harness (Android & iOS)](/concepts/mobile-embeddable-harness)** — embedding Kompile's native harness inside mobile apps
- **[Connecting Peers & Remote Storage](./peer-walkthroughs.md)** — pairing laptops and phones with your containerized GPU host over pinned TLS

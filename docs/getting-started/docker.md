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

### Full Companion Workspace (`compose.companions.yml`)

Adds **Contextual Intelligence (`:8083`)**, **Crawl Manager (`:8082`)**, and **Model Staging (`:8090`)** alongside the Web Harness (`:8081`), sharing the same workspace and `kompile-home` volume. Stack it with any GPU overlay:

```bash
cd deploy/docker-compose

# 1. Install companions into the shared persistent volume
docker compose -f compose.yml -f compose.companions.yml --profile bootstrap run --rm companions-init

# 2. Start Web Harness (:8081), Contextual Intelligence (:8083), and Crawl Manager (:8082)
#    Add -f compose.cuda.yml, -f compose.amd-zluda.yml, or -f compose.vulkan.yml for GPU acceleration
docker compose -f compose.yml -f compose.companions.yml -f compose.cuda.yml up -d
```

---

## 3. Mobile Phone Harnesses (Android & iOS)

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

# Kompile Docker & Docker Compose Configurations

Official multi-architecture container images (`linux/amd64` and `linux/arm64`) are published to **GitHub Container Registry (GHCR)**:

- **Package page:** https://github.com/GetKompile/kompile/pkgs/container/kompile
- **Pull latest:** `docker pull ghcr.io/getkompile/kompile:latest`
- **Pull pinned release:** `docker pull ghcr.io/getkompile/kompile:0.1.0-rc.3`

---

## Which Compose Stack Should I Use?

| Configuration | Command | Local Runtime Backend |
|---|---|---|
| **Slim CLI + Web Harness (`:8081`)** | `docker compose -f compose.yml up -d` | Cloud APIs or paired GPU peers (zero GPU required) |
| **CPU Local Runtime** | `docker compose -f compose.yml --profile bootstrap run --rm local-runtime-init` then `docker compose -f compose.yml up -d` | `cpu` / `cpu-avx2` |
| **NVIDIA CUDA GPU (x86_64 CUDA 12.9)** | `KOMPILE_LOCAL_BACKEND=cuda-12.9 docker compose -f compose.yml -f compose.cuda.yml --profile bootstrap run --rm local-runtime-init` then `docker compose -f compose.yml -f compose.cuda.yml up -d` | `cuda-12.9` |
| **NVIDIA CUDA 13.1 (x86_64 or ARM64 / DGX Spark)** | `KOMPILE_LOCAL_BACKEND=cuda-13.1 docker compose -f compose.yml -f compose.cuda.yml --profile bootstrap run --rm local-runtime-init` then `docker compose -f compose.yml -f compose.cuda.yml up -d` | `cuda-13.1` |
| **AMD ROCm GPU via ZLUDA (x86_64)** | `KOMPILE_LOCAL_BACKEND=zluda-rocm-7.2.4 docker compose -f compose.yml -f compose.amd-zluda.yml --profile bootstrap run --rm local-runtime-init` then `docker compose -f compose.yml -f compose.amd-zluda.yml up -d` | `zluda-rocm-7.2.4` or `zluda-rocm-10.0.0` |
| **Vulkan GPU (AMD / Intel / NVIDIA, x86_64 & ARM64)** | `KOMPILE_LOCAL_BACKEND=vulkan docker compose -f compose.yml -f compose.vulkan.yml --profile bootstrap run --rm local-runtime-init` then `docker compose -f compose.yml -f compose.vulkan.yml up -d --build` | `vulkan` or `vulkan-compile` |
| **All Kompile Sub-Applications (`:8081`–`:8084`, `:8090`, opt `:8080`)** | `docker compose -f compose.yml -f compose.companions.yml --profile bootstrap run --rm companions-init` then `docker compose -f compose.yml -f compose.companions.yml up -d` | Web Chat `:8081`, Crawl Manager `:8082`, Contextual Intelligence `:8083`, Coding Tools `:8084`, Model Staging `:8090`, Pipeline Serving, optional Admin `:8080` (`--profile admin`) |
| **Multi-Peer Federated Mesh (3 Isolated Peers)** | `docker compose -f compose.multi-peer.yml up -d` then `docker compose -f compose.multi-peer.yml --profile pair run --rm peer-pair-init` | `peer-hub` (`:8081`/`:7337`), `peer-worker-a` (`:18081`), `peer-worker-b` (`:28081`) over pinned TLS on a private Docker bridge network |

### Hardware-Optimized Presets

Pre-tuned overlays for flagship unified-memory APUs and discrete workstation GPUs (with `SD_MAX_DEVICE_BYTES` headroom, `memlock: -1`, elevated `shm_size`, and `--profile peer-gpu` pinned-TLS LAN model sharing):

| Machine / Hardware | Overlay | Default Backend | Tuned For |
|---|---|---|---|
| **NVIDIA DGX Spark / ThinkStation PGX (GB10, ARM64, 128 GB UMA)** | `compose.dgx-spark.yml` | `cuda-13.1` (`linux/arm64`) | 100 GiB GPU pool cap (`SD_MAX_DEVICE_BYTES`), `16g` SHM, NVFP4 / MTP 27B–32B local serving & LAN peer GPU sharing |
| **AMD Ryzen AI Max+ 395 / Strix Halo (`gfx1151`, up to 128 GB UMA)** | `compose.strix-halo.yml` | `zluda-rocm-10.0.0` (or `compose.vulkan.yml` + `vulkan-compile`) | 96 GiB default GPU pool cap (adjustable for 64/32 GB), `/dev/kfd` + `/dev/dri` + `/opt/rocm`, `16g` SHM, APU frozen-weight eviction |
| **NVIDIA Discrete Workstation (RTX 5090 / 4090 / 3090 / A6000)** | `compose.rtx-workstation.yml` | `cuda-13.1` (or `cuda-12.9`) | `8g` SHM, `memlock: -1`, optional VRAM desktop headroom cap (`SD_MAX_DEVICE_BYTES`), multi-GPU & FP8 KV cache |

> **Apple Silicon (macOS Metal / MPS):** Linux containers on macOS run inside a Linux VM without direct Metal GPU passthrough. For Apple Silicon Metal acceleration (`local-runtime-macosx-arm64-mps-compile`), install Kompile natively via `install.sh` and run `kompile install local-runtime`.

---

## How Persistent `local-runtime` Works Across Restarts

Kompile's container launcher automatically discovers `lib/kompile-local-runtime.jar` and native `lib/backends/*` libraries inside `/home/kompile/.kompile` (persisted by the `kompile-home` named volume) as well as model weights in `/home/kompile/.cache/kompile` (`kompile-cache`).

That means you only run `local-runtime-init` **once per host GPU profile**; subsequent `docker compose pull && docker compose up -d` upgrades preserve your `local-runtime` backend, downloaded GGUF models, memory, and `.kgraph` data automatically.

### Verify Hardware Detection & Local Models

```bash
# Inspect detected backend & local-runtime installation
docker compose exec kompile kompile install local-runtime --status

# Search & download a local GGUF model into the persistent model cache
docker compose exec kompile kompile local-models search qwen3
docker compose exec kompile kompile local-models download Qwen/Qwen2.5-0.5B-Instruct-GGUF

# Start an interactive terminal session against your local model
docker compose --profile cli run --rm kompile-cli chat --provider kompile-local
```

---

## Sharing Your Container GPU with Laptops & Mobile Phone Harnesses

With the NVIDIA overlay, start the pinned-TLS peer listener (`:7337`):

```bash
docker compose -f compose.yml -f compose.cuda.yml --profile peer-gpu up -d kompile-peer-gpu
```

Then pair your laptop or mobile app over pinned mutual TLS (`kompile peer pair <gpu-host-ip>:7337`) to share local models and synced `.kompile` recall without copying multi-GB weights onto every device.

For on-device offline mobile apps and embeddable native mobile harnesses (Android Vulkan / Tensor G3 APKs, iOS Metal archives, and Android/iOS AOT C ABI libraries), see:

- **[Docker, GPU Compose & Mobile Harnesses Guide](https://docs.getkompile.com/getting-started/docker)**
- **[Embeddable AOT Mobile Harness (Android & iOS)](https://docs.getkompile.com/concepts/mobile-embeddable-harness)**
- **[GitHub Releases (Android APKs, iOS Archives & AOT SDKs)](https://github.com/GetKompile/kompile/releases)**

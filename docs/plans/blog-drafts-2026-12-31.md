# Ready-to-Publish Content Pack — 2026-12-31

> **Publishing Order:** Publish canonical posts on [Kompile Substack](https://getkompile.substack.com/) first (alongside the anchor posts in `blog-drafts-2026-12-30.md`), then import to [Kompile Medium](https://medium.com/kompile) with canonical links pointing back to Substack and `?utm_source=medium&utm_medium=blog` on outbound links.

---

## Article #1 (GPU/Mobile Traffic Spike — Substack + Medium + Discourse Replies)

**Title:** Why JVM GPU Memory Leaks Happen (and How DL4J 1.0.0-Rewrite Workspaces, Memory Pools & Android SDX Fix Them)  
**Subtitle:** Solving `CUDA failed to allocate bytes`, off-heap VRAM creep, and mobile ARM packaging without abandoning Java  
**Suggested Slug:** `jvm-gpu-memory-dl4j-rewrite-workspaces-sdx`

The #1 support question on [community.konduit.ai](https://community.konduit.ai/) today is a classic production headache: *"My GPU memory keeps growing across inference calls and never gets freed—until CUDA throws `failed to allocate bytes`."*

### Why It Happens in Plain English

In Java, normal objects live on the JVM heap and get cleaned up by the garbage collector. Tensors (`INDArray`s) live **off-heap** in native RAM or GPU VRAM. If an inference loop allocates intermediate tensors on every request without scoping their lifetime, the JVM sees plenty of free Java heap, rarely triggers GC, and your GPU fills up before Java's garbage collector ever notices.

### Three Fixes — From Immediate `1.0.0-M2.1` Relief to `1.0.0-rewrite`

1. **Scope every inference call in a `MemoryWorkspace` (and close detached outputs):** Scoped workspaces reuse the same pre-allocated off-heap buffer across requests instead of asking CUDA for fresh memory on every call.
2. **Avoid per-element GPU sync loops:** Always bulk-read tensors with `array.data().asFloat()` instead of calling `getFloat(i)` in a loop on CUDA.
3. **Move modern workloads to `1.0.0-rewrite` (`org.eclipse.deeplearning4j:*`) SameDiff + DSP:** Instead of allocating ad-hoc buffers op-by-op, Dynamic Shape Plan (DSP) compiles execution plans with explicit `CudaMemoryPool` / `VulkanMemoryPool` tiers and deterministic lifecycle reuse—and for Android, Wear OS, or ARM edge devices, the ahead-of-time **SDX mobile runtime** ships compact native artifacts instead of desktop fat jars.

### Worked Fix: Scoped `MemoryWorkspace` Inference Loop

```java
WorkspaceConfiguration cfg = WorkspaceConfiguration.builder()
    .initialSize(64 * 1024L * 1024L)
    .policyAllocation(AllocationPolicy.STRICT)
    .policyLearning(LearningPolicy.FIRST_LOOP)
    .build();

INDArray result;
try (MemoryWorkspace ws = Nd4j.getWorkspaceManager().getAndActivateWorkspace(cfg, "INF_WS")) {
    INDArray out = model.output(input);
    result = out.detach(); // survives workspace exit; caller must close
}
try (INDArray toClose = result) {
    float[] values = toClose.data().asFloat(); // single bulk copy, zero per-element CUDA sync
}
```

- [DL4J 1.0.0-rewrite Snapshots & Daily Builds](https://deeplearning4j.konduit.ai/en-1.0.0-rewrite/getting-started/snapshots)
- [Memory Pools, Failover & DSP Lifecycle](https://deeplearning4j.konduit.ai/en-1.0.0-rewrite/core-concepts/memory-pools-failover-and-dsp-lifecycle)
- [Need production GPU profiling or mobile bring-up? Talk to Konduit Consulting →](https://www.konduit.ai/dl4j-consulting?utm_source=substack&utm_medium=dl4j_gpu_post)
- [Want a ready-to-run local AI workbench built on this stack? Try Kompile →](https://www.getkompile.com/?utm_source=substack&utm_medium=dl4j_gpu_post)

**LinkedIn / X Hook:**  
Why do JVM GPU workloads hit `CUDA failed to allocate bytes` while Java heap usage looks flat? Because off-heap VRAM fills up before GC ever triggers. Here's the 3-step fix—from `MemoryWorkspace` to DL4J `1.0.0-rewrite` DSP memory pools & Android SDX: https://getkompile.substack.com/

---

## Article #2 (Docker & Open-Source Activation — Substack + LinkedIn)

**Title:** Run Local AI Agent Workbenches Anywhere: One-Line CLI, GHCR Docker, and GPU Compose Presets  
**Subtitle:** Keep Claude Code, Codex, or OpenCode while adding peer-synced memory, staged drafts, and grounded `.kgraph` checks in under 5 minutes  
**Suggested Slug:** `run-kompile-anywhere-cli-ghcr-docker-gpu-compose`

Teams adopting local-first AI agent tooling hit two opposite constraints: individual engineers want a zero-friction CLI on macOS/Linux/Windows, while platform teams want reproducible containers with clean credential isolation and GPU passthrough.

Kompile ships Apache-2.0 open source in three drop-in forms—with identical `~/.kompile/` (global credentials) vs `<project>/.kompile/` (per-repo index, drafts, and rules) separation:

1. **One-line local CLI:** Keep your existing coding CLI (Claude Code, Codex, OpenCode, or local models) and attach Kompile via MCP:
   ```bash
   curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash
   kompile chat --web
   ```
2. **Zero-host-dependency GHCR Docker (`amd64` & `arm64`):** Run the `:8081` browser workspace without touching host toolchains:
   ```bash
   docker pull ghcr.io/getkompile/kompile:latest
   docker run --rm -it -p 8081:8081 \
     -v "$(pwd)":/workspace -v kompile-home:/home/kompile/.kompile \
     ghcr.io/getkompile/kompile:latest chat --web --web-port 8081
   ```
3. **GPU Docker Compose presets:** Ready-to-run profiles for DGX Spark, Strix Halo, NVIDIA CUDA, AMD ZLUDA, and Vulkan—plus optional Managed Cloud & On-Premise enterprise deployments when teams want turnkey hosting.

- [Kompile Open Source & Docker Overview](https://www.getkompile.com/open-source?utm_source=substack&utm_medium=docker_post)
- [Docker & GPU Compose Guide](https://docs.getkompile.com/getting-started/docker?utm_source=substack&utm_medium=docker_post)
- [Managed Cloud & On-Premise Pilot](https://www.getkompile.com/#contacts?utm_source=substack&utm_medium=docker_post)
- [Join Kompile Discord](https://discord.gg/wjbxqVZFdF)

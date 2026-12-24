# Underneath the Hood: How the Engine Works

This section is for readers who want to inspect **Kompile's underlying infrastructure** — how the local runtime compiles and executes models across CPUs and GPUs, how the MCP server compacts schemas and runs guardrail middleware, how companion apps isolate process boundaries and interoperate, and how distributed crawls, `.kgraph` archives, and release distributions work beneath the harness.

> [!NOTE]
> **Looking to use Kompile as an end user?** You do not need anything in this section to run agent fleets, crawl documents, or use hybrid reasoning — start with **[Quick Start](/getting-started/)** or **[Small Models + Graph Decision Support](/getting-started/small-model-local-reasoning)** instead.
>
> **Looking to embed Kompile as a multi-language SDK or build from source?** Multi-language SDKs, REST APIs, extension authoring, and source-build contributor guides live separately in the **Library Development** documentation (`docs-library/`).

---

## Runtime, Compiler & MCP Engine

| Page | What It Explains |
|---|---|
| **[How the Local Runtime Works](/local-models/runtime-architecture)** | Why Kompile ships a unified compiler-first runtime (`local-runtime`), supported OS/hardware targets, and how local inference, embeddings, OCR, and training share one engine |
| **[Compilation & Backends by OS (DSP)](/local-models/dsp-compilation)** | How DynamicShapePlan (DSP) graph compilation, kernel lowering, memory planning, and disk plan caching map across Linux, macOS, Windows, Android, and cloud hardware |
| **[How the MCP Server Works](/mcp/server-architecture)** | Stdio, shared daemon, and HTTP/SSE transports, dynamic tool activation, schema compaction, out-of-band `ref:ID` caching, and guardrail middleware inside every tool call |
| **[Embeddable AOT Mobile Harness (Android & iOS)](/concepts/mobile-embeddable-harness)** | Embedding Kompile's ahead-of-time compiled native harness (`libkompile_harness_android.so` and `kompile-harness-ios-arm64.xcframework`) inside your own native apps via the 14-function `kmh_*` C ABI and poll-based `hostTools` bridge |

---

## System & Distributed Infrastructure

| Page | What It Explains |
|---|---|
| **[System Architecture Overview](/architecture/)** | End-to-end process topology connecting the slim CLI/Web harness (`:8081`), `local-runtime`, modular companion apps (`:8082`, `:8083`, `:8084`, `:8090`), and distributed server personas |
| **[App Interop Framework](/architecture/app-interop-framework)** | How companion web apps discover, deep-link, invoke MCP tools, and launch one another symmetrically over `/api/interop` |
| **[App Persona Boundary](/architecture/app-persona-boundary)** | Classpath-enforced isolation boundaries between Admin (`:8080`), Chat (`:8081`), Crawl Manager (`:8082`), Contextual Intelligence (`:8083`), Coding Tools (`:8084`), and Model Staging (`:8090`) |
| **[CLI Extension Composition](/architecture/cli-extensions)** | How built-in capability families (`builtin.*`), drop-in packages, and process extensions are discovered, validated, and composed |
| **[Distributed Crawl Cluster](/architecture/distributed-crawl-cluster)** | Multi-node crawl pools, worker heartbeats, partitioning, and failover for team-scale ingestion |
| **[Distributed Crawl Hardening](/architecture/distributed-crawl-hardening)** | Backpressure, retry semantics, checkpointing, and failure isolation in distributed crawls |
| **[KGraph Portability Contract](/architecture/kgraph-portability)** | On-disk `COMPACT_V3` storage vs. `PORTABLE_V2` `.kgraph` interchange format, provenance guarantees, and cross-machine compatibility |
| **[Release Distributions](/architecture/release-distribution-unification)** | Unified archive layout, SHA-256 verification, and update channels across platforms and hardware backends |
| **[Curated Spin Distributions](/architecture/curated-spin-distributions)** | Packaging prompts, bundled tools, policies, and optional local models into isolated `.kspin` distributions |

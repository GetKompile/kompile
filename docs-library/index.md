---
layout: home
title: Library Development | Kompile
titleTemplate: false
description: Separate developer & library documentation for embedding Kompile as a multi-language SDK, writing custom extensions, integrating via REST/C ABI, or building Kompile from source.

hero:
  name: Library Development
  text: Embedding Kompile, SDKs & Codebase Internals
  tagline: Separate site for engineers building with Kompile as a library, SDK, REST/C ABI target, extension host, or source contributor. End users of the Kompile harness should use the main Kompile Harness documentation instead.
  actions:
    - theme: brand
      text: Multi-Language Harness SDK
      link: /sdk/
    - theme: alt
      text: System Architecture
      link: /architecture/
    - theme: alt
      text: Contributor Guide
      link: /development/
---

# Library Development

> [!IMPORTANT]
> **Separate Library & Contributor Documentation**
>
> This site encapsulates all **Library Development** documentation — multi-language SDKs (Java/Kotlin, TypeScript, Python, Go, Rust), REST/OpenAPI programmatic integration, C ABI mobile embedding, Java SPI & native-image extensions, custom spin module architecture, runtime/compiler internals, and building Kompile from source.
>
> **Looking to use Kompile as an end-user harness (CLI, Web UI, MCP tools, hybrid reasoning, reasoning traces, local models, Krucible, or Kronicle)?** Use the main **Kompile Harness Documentation** (`docs/`) instead — no code or library integration is required there.

## Sections in Library Development

| Area | What It Covers | Entry Point |
|---|---|---|
| **Multi-Language SDKs** | Scripting the harness from Java/Kotlin, TypeScript, Python, Go, and Rust, plus `kompile sdk` CLI tooling | [Harness SDK](/sdk/) · [CLI SDK Commands](/sdk/cli-sdk) |
| **Programmatic APIs** | REST HTTP endpoints across Chat, RAG, Graph, Crawl, and Model Staging, plus OpenAPI 3.1 schema | [REST API Reference](/api/rest-api) |
| **Embedding & Custom Harnesses** | Embedding Kompile into IDEs, custom harnesses, and mobile apps (Android AAR / iOS XCFramework / C ABI) | [Custom Harness Integration](/embedding/custom-harness-integration) · [Mobile Embeddable Harness (C ABI)](/embedding/mobile-embeddable-harness) |
| **Writing Extensions & Apps** | Java SPI JARs (`ServiceLoader`), GraalVM native-image plugins, and generating custom Maven apps (`kompile build app`) | [Extension Walkthrough](/extensions/extension-walkthrough) · [CLI Extensions Architecture](/architecture/cli-extensions) · [Build Applications](/apps/build-app) |
| **Spin Architecture (Developers)** | Standalone module layouts, Maven reactors, and custom loader wiring for Krucible and Kronicle spins | [Krucible for Developers](/spins/krucible-developers) · [Kronicle for Developers](/spins/kronicle-developers) |
| **Runtime, Compiler & MCP Internals** | DL4J / ND4J / SameDiff runtime architecture, DynamicShapePlan (DSP) lowering, and MCP server execution pipelines | [Local Runtime Architecture](/runtime/runtime-architecture) · [DSP Compilation & Backends](/runtime/dsp-compilation) · [MCP Server Internals](/mcp/server-architecture) |
| **System Architecture & Building from Source** | App persona boundaries, interop framework, release distribution unification, distributed crawl cluster, and Maven module development | [Architecture Overview](/architecture/) · [Development Guide](/development/) |

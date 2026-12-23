# Development Guide

> [!NOTE]
> **Library Development** — This page is part of Kompile's separate **Library Development** site (SDKs, embedding, extensions, and codebase internals). End users running the Kompile harness do not need anything on this page.


This section covers building Kompile from source, extending the harness with companion web applications, and contributing to its major libraries.

> [!TIP]
> **Building or extending a Kompile companion app?** Read **[Kompile App Interop Framework](/architecture/app-interop-framework)** first. It explains how the CLI harness hosts Web Chat (`kompile-app-chat-harness :8081`), how **Contextual Intelligence (`:8083`)**, **Coding Tools (`:8084`)**, and **Model Staging (`:8090`)** plug into the shared `/api/interop` discovery/launch mesh (`AppInteropRegistry`, `kompile-app-web-interop`, `AppInteropService`), and how companion backends call harness tools via `HarnessMcpClient`.

## Prerequisites

- Java 17
- Maven 3.9+
- 10 GB RAM minimum (16 GB+ recommended for native builds)
- Docker (optional, for containerized builds)
- GraalVM 21 (optional, for native image builds — 17 fails on these images; the CLI image needs ~8 GB, app-main runs with `-J-Xmx80g`)

## Building from source

```bash
# Full build
mvn clean install -DskipTests

# CLI only
cd kompile-cli && mvn clean package

# RAG application (kompile-app-main only, not the entire parent)
cd kompile-app/kompile-app-main && mvn clean package

# Native images / distribution archives (requires GraalVM 21)
# Backends (CPU/CUDA), DL4J snapshot bootstrap, memory needs, custom install
# dirs: see build-your-own-dist.md
./build-dist.sh cpu-intel

# Full distribution tarball
kompile build dist
```

## Key dependencies

| Dependency | Version | Purpose |
|-----------|---------|---------|
| Java | 17 | Runtime |
| Spring Boot | 3.2.5 | Web framework |
| Spring AI | 1.0.0 | LLM abstraction |
| Picocli | 4.7.7 | CLI framework |
| ND4J | 1.0.0-SNAPSHOT | BLAS compute |
| Lucene | via Anserini | Text + vector search |
| JavaCPP | 1.5.13 | JNI bindings |
| GraalVM SDK | 24.0.1 | Native compilation |
| Jackson | 2.15.3 | JSON/YAML |
| Lombok | 1.18.42 | Boilerplate reduction |

## Repository structure

```
kompile/
  kompile-cli/                       CLI (Picocli)
  kompile-project-store/             Project manifest read/write
  kompile-app/                       Spring Boot RAG framework (40+ modules)
    kompile-app-core/                  Core interfaces
    kompile-app-web-interop/           Slim zero-ML/zero-JPA /api/interop controller shared across apps
    kompile-app-chat-harness/          Slim zero-ML Web Harness (:8081) driven by the CLI harness
    kompile-app-contextual-intelligence/ Standalone Graph Explorer, Fact Sheets & Reasoning app (:8083)
    kompile-app-coding-tools/          Slim zero-ML/zero-JPA Diff Index, Drafts & Code Review app (:8084)
    kompile-app-main/                  Main admin application + Angular web UI (:8080)
    kompile-model-manager/             Model download and cache
    kompile-model-staging/             Standalone model lifecycle service (:8090, /api/interop via StagingInteropController)
    kompile-embedding-*/               Embedding implementations
    kompile-vectorstore-*/             Vector store implementations
    kompile-loader-*/                  Document loaders
    kompile-source-*/                  Data sources
    kompile-chunker-*/                 Chunking strategies
    kompile-tool-*/                    Spring AI / MCP tools
    kompile-kvcache/                   Paged KV cache for local LLMs
    kompile-graph-neo4j/               Graph RAG with Neo4j
    kompile-ocr-*/                     OCR pipeline
  kompile-pipelines-framework/       Pipeline execution engine
  anserini/                          Lucene IR toolkit + SameDiff dense encoders
  tokenizers-rust/                   HuggingFace tokenizers -> JavaCPP JNI bindings
  kompile-model-importer-*/          Model importers (TensorFlow, ONNX, Keras)
```

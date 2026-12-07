# Hands-On Walkthroughs

Once Kompile is installed and you have run your first session ([Quick Start](/getting-started/)), use these step-by-step walkthroughs to wire Kompile into your daily environment, customize its guardrails, connect multiple machines, or package your own extensions and personas.

## Pick your goal

| If you want to… | Start with | Time | What you will build or configure |
|---|---|---|---|
| **Start chatting, sign in remotely (SSH/headless), or switch between CLI and browser** | **[Starting & Remote Sign-In Walkthroughs](./agent-walkthroughs.md)** | ~5 min | First agent run, remote OAuth / device-code / API-key sign-in over SSH, and launching `kompile chat --web` |
| **Configure guardrails, subagent budgets, hooks, and project rules interactively** | **[Customizing the Harness With an Agent](./customize-harness-with-agent.md)** | ~10 min | Numbered interactive wizards (`/enforcer`, `/judge`, `/subagent-config`, `/hooks`, `/resources`), project `.kompile/` files, and reusable workflows |
| **Delegate research, parallel edits, and quorum reviews to governed child agents** | **[Hands-On Guide to Subagents](./subagent-walkthrough.md)** | ~10 min | `/subagent-config` caps & failover, `task` / `multi_task` / `quorum_task`, live Process & Subagent Browser, `subagent_resume`, custom `/roles`, and `/subagent-breakdown` |
| **Share memories, transcripts, artifacts, or remote GPUs across two machines** | **[Connecting Peers & Remote Storage](./peer-walkthroughs.md)** | ~10 min | Pinned-TLS peer pairing (`kompile peer`), `kompile sync`, and S3/R2/blob-store `kompile sources` |
| **Add standalone Contextual Intelligence (`:8083`), Crawl Manager (`:8082`), Model Staging (`:8090`), or Pipeline Serving** | **[Modular Companion Apps Quickstart](./companion-modules.md)** | ~5 min | Overlay independent companion apps onto `cli-harness`, auto-detect them from CLI/Web Chat (`:8081`), and share the `:8096` graph-matrix authority |
| **Crawl PDFs into a queryable, verifiable knowledge graph (local or remote)** | **[Crawling PDFs & Querying Knowledge Graphs](./pdf-crawl-graph-walkthrough.md)** | ~10 min | Tool/runtime verification, local (`local-runtime`) vs remote (`kompile-app`) PDF + scanned-PDF crawls, and `ask_graph_*` / `graph_reasoning_query` |
| **Package a curated agent persona with prompts, tools, and optional models** | **[Building a Kompile Spin](./spin-walkthrough.md)** | ~15 min | `kompile.spin.yaml`, bundled prompts/skills/MCP config, and installable `kompile spin` archives |
| **Add custom tools, process extensions, drop-in SPI JARs, or GraalVM plugins** | **[Building & Managing Extensions](./extension-walkthrough.md)** | ~15 min | Default built-in extensions, declarative JSON & executable process packages, `kompile extension install <file.jar>`, and native-image SPI plugins |

## Companion module walkthroughs (what each does, how it works, what it requires)

Every optional Kompile companion overlays onto a slim `cli-harness` install (`kompile install <component>`). Pick the walkthrough for the module you want to add:

| Module | Walkthrough | What It Does | Core Requirements |
|---|---|---|---|
| **Contextual Intelligence (`:8083`)** | **[Contextual Intelligence Walkthrough](./contextual-intelligence-walkthrough.md)** | Graph Explorer, Fact Sheets, GraphRAG QA (`/ask`), OWL RL entailment traces, entity extraction controls, PSL/MEBN/FOL reasoning, simulation | `cli-harness`, Java 21, local ND4J backend (`local-runtime` or `lib/backends/*` via `-Dloader.path`); optional `:8082` Crawl Manager |
| **Crawl Manager (`:8082`)** | **[Crawl Manager Walkthrough](./crawl-manager-walkthrough.md)** | Managed document/connector crawl pool, Quartz schedules, chunk/vector browser, and shared `:8096` graph-matrix authority | `cli-harness`, Java 21 (CPU `nd4j-native` included in platform archive); optional LLM creds or Model Staging (`:8090`) |
| **Local Runtime (`local-runtime`)** | **[Local Runtime Walkthrough](./local-runtime-walkthrough.md)** | In-process folder-local dense embeddings, hybrid RAG, 18+ document loaders, `.kgraph` reasoning, and local GGUF LLMs (no server) | `cli-harness`, Java 21, matching GPU driver if selecting CUDA/ROCm/ZLUDA/Vulkan |
| **Model Staging (`:8090`)** | **[Model Staging Walkthrough](./model-staging-walkthrough.md)** | HuggingFace downloads, `ONNX`/`TF`/`GGUF`/`SafeTensors` → `.sdz` conversion, 23-pass optimizer, PEFT/abliteration, OpenAI `/v1` serving | `cli-harness`, Java 21, disk & RAM/VRAM for weights; optional `HF_TOKEN` & `:8080` callback |
| **Pipeline Serving (`pipeline-serving`)** | **[Pipeline Serving Walkthrough](./pipeline-serving-walkthrough.md)** | Process-isolated execution of versioned `SequencePipeline`, `GraphPipeline`, `VLM_DOCUMENT`, and `CHAT_MODEL` pipelines | `cli-harness`, Java 21; model bindings via `model_runtime`/`localPath` (or chat provider creds for `CHAT_MODEL`-only chains) |

## Recommended progression

If you are setting up Kompile for a team or a long-lived codebase, work through the walkthroughs in order:

```
1. Starting & Remote Sign-In   → get authenticated on local or remote machines
2. Customize With an Agent     → lock in enforcer, judge, and subagent budgets
3. Hands-On Subagents          → delegate research, parallel edits, and quorum reviews safely
4. Peers & Remote Storage      → sync memory, transcripts, and artifacts across hosts
5. Extensions & Plugins        → add repo-specific tools, hooks, or Java SPI JARs
6. Kompile Spins               → bundle your setup into a shareable installable persona
```

## Before and after these walkthroughs

- **Haven't installed or picked a provider yet?** Start with **[Quick Start](/getting-started/)** or **[Quickstarts by Audience](./quickstarts.md)** (Codex, Claude, Antigravity `agy`, GitHub Copilot, OpenCode, OpenRouter, Fireworks, Together, or Local Models).
- **Want the architecture behind what these walkthroughs configure?** Continue to the **[Harness Deep Dive Overview](../concepts/harness.md)**.
- **Want the full command and file reference?** Jump to **[CLI Overview](/cli/)** or **[Configuration Reference](/configuration/)**.

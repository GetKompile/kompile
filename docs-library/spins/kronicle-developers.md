# Kronicle for Developers & Integrators

> [!NOTE]
> **Library Development** — This page is part of Kompile's separate **Library Development** site (SDKs, embedding, extensions, and codebase internals). End users running the Kompile harness do not need anything on this page.


This page documents the technical design, curated spin profile, flexible model slots, integration defaults, and dedicated personal-brain MCP toolset behind **[Kronicle](/kronicle/)**.

Kronicle follows the same lean, isolated spin architecture pioneered by **Elthoria** and **[Krucible](/krucible/developers)** — reusing Kompile's existing runtime, loaders, integrations, memory gardening, and knowledge graph engine rather than duplicating backend infrastructure.

---

## 1. Design Goal: Lighter Than Krucible, Built for Personal Knowledge

Krucible and Kronicle share Kompile's folder-local knowledge base (local knowledge graph + hybrid BM25/dense RAG + MCP stdio/HTTP server), but diverge cleanly in how much schema structure they enforce:

| Dimension | Krucible (Messy Ops & Catalogs) | Kronicle (Personal Brain & Recording) |
|---|---|---|
| **Primary input** | Multi-tab Excel workbooks, CSV/SKU feeds, scanned invoices, 11 ERPs | Quick notes, voice memos & meetings, web clips, books/articles, screenshots/PDFs, Obsidian/Notion/mail/chat |
| **Type / ontology weight** | **Heavy:** multi-inheritance category trees, fuzzy membership thresholds, disjointness checks, SKU alias reconciliation | **Light:** minimal built-in entry kinds (`note`, `voice`, `clip`, `journal`, `meeting`, `document`) + emergent `[[wikilinks]]`, `#tags`, and soft entity links (`person`, `topic`, `project`, `place`, `source`) |
| **Conflict handling** | Strict side-by-side operational conflict gates (`SUPPORTED` / `REFUTED` / `UNKNOWN`) + counterfactual simulation | Gentle **thinking-evolution nudges** ("earlier note said X; newer note says Y") and optional duplicate-note merge suggestions |
| **Maintenance loop** | Explicit reconciliation audits and batch ERP/catalog crawls | Lightweight **background gardening** (`ambient_garden` pattern): inbox triage, link suggestions, open-loop/TODO surfacing, periodic digests |
| **Isolated home (target spin)** | `~/.krucible` (`ai.kompile.krucible`) | `~/.kronicle` (`ai.kompile.kronicle`) |

---

## 2. Spin Architecture & Module Plan

When packaged as a standalone spin repository (`kronicle-harness`, mirroring `krucible-harness` rather than Elthoria's large multi-module tree), Kronicle stays compact:

```text
  Capture & Sync Surfaces
  (CLI · Web Capture/Timeline Panels · Voice/Audio · Obsidian · Notion · Google · Email · Slack/Discord)
         │
         ▼
  ┌─────────────────────────────────────────────────────────────────────┐
  │  Upstream Kompile Harness (shared runtime & local-runtime workers)  │
  │  • Chat TUI / Web Harness (:8081), OAuth/API auth, local-runtime    │
  │  • kompile-loader-audio (Whisper), OCR/VLM pipeline, NoteSync       │
  │  • Hybrid lexical + dense search, memory + ambient_garden           │
  │  • Folder-local knowledge graph & portable knowledge base           │
  └──────────────────────────────┬──────────────────────────────────────┘
                                 │ stdio (.mcp.json) / loopback HTTP
                                 ▼
  ┌─────────────────────────────────────────────────────────────────────┐
  │  Kronicle Personal-Brain MCP Server (planned 3-module reactor)      │
  │  • kronicle-bom, kronicle-domain, kronicle-mcp-server               │
  │  • Entry inbox, daily chronicle, soft link/tag index, starter packs │
  │  • Focused personal-brain MCP tools, resources & prompts            │
  │  • Curated spin profile (kronicle-profile.json + model/sync presets)│
  └─────────────────────────────────────────────────────────────────────┘
```

### Curated Component Toggle Profile (`kronicle-profile.json`)

| Category | Enabled by Default | Disabled by Default (Opt-In) |
|---|---|---|
| **Built-in extensions** | `builtin.knowledge`, `builtin.graph`, `builtin.crawl`, `builtin.model`, `builtin.pipeline` | `builtin.code` (coding AST/LSP tools) |
| **Loaders & capture** | `audio-loader` (`kompile-loader-audio`), `dictation`, `obsidian-vault` & NoteSync, `workspace-feeds` (Notion, Google, Microsoft, Email IMAP, Slack, Discord), `vlm-ocr-pdf` (lazy on scans/images), Markdown/web clip loader | `erp-11-connectors`, `excel-formula-graph` (opt-in if a user tracks complex spreadsheets), `reddit-crawler` (opt-in) |
| **Graph pipeline stages** | `LOADING`, `MARKDOWN_EXTRACTION`, `CHUNKING`, `LEXICAL_INDEX`, `GRAPH_EXTRACTION` (lightweight entity/link pass), `VECTOR_INDEXING`, lightweight `ENTITY_RESOLUTION` | Heavy `step.LEARNING` (KGE/PSL rule-weight training) & formal OWL/ontology governance (opt-in) |
| **Companion surfaces** | `companion.local-runtime` (optional offline models), Web Harness (`:8081`) | `companion.coding-tools` (`:8084`), `companion.contextual-intelligence` (`:8083`, opt-in for visual graph exploration), `companion.crawl-manager` (`:8082`, opt-in for large scheduled syncs) |

---

## 3. Flexible Model Presets & Unified Local Bootstrap {#flexible-model-presets}

Kronicle ships **declarative, swappable model slots** in `config/model-presets.json` (`kompile.model-presets.v1`) rather than hardcoding model weights, dimensions, context lengths, or download logic in the spin. All inspection, download, dynamic metadata extraction (`config.json`, `tokenizer_config.json`, `1_Pooling/config.json`, real file byte sizes), and optional ONNX→SameDiff conversion are handled upstream by Kompile's unified local model bootstrap (`kompile local-models`, `model_library` MCP, and `model_runtime` MCP — zero upscaled app or project manifest required):

- **`kronicle models status`** → delegates to `kompile local-models presets --workspace "$KRONICLE_WORKSPACE"` (shows real on-disk state: `READY`, `NEEDS_CONVERSION`, `RUNTIME_MISSING`, `NOT_INSTALLED`, `PROVIDER_DELEGATED`, or `DISABLED`, plus dynamically resolved metadata).
- **`kronicle models install [--slot NAME] [--all] [--dry-run] [--scope shared|workspace]`** → delegates to `kompile local-models bootstrap` (stores weights in Kompile's shared local cache by default so spins never duplicate gigabytes; keeps `optimizerFp16: false` in managed ND4J config so BGE dense embeddings never produce NaNs).
- **`kronicle models select <slot> <owner/model|active-provider|none>`** → persists user overrides in `config/model-selections.json` without modifying shipped presets.

| Slot | Recommended Default(s) | Alternatives / Swappable Options | Notes |
|---|---|---|---|
| **Speech / Audio (STT)** | **`openai/whisper-base`** (`kompile-loader-audio` + `dictation`) | `openai/whisper-tiny`, `small`, `medium`, any compatible Whisper model, or custom `KOMPILE_STT_COMMAND` | De facto standard for voice memos, interviews, lectures, and audio/video files (`.wav`, `.mp3`, `.m4a`, `.ogg`, `.flac`, `.opus`, `.mp4`, `.mkv`, `.mov`); emits timestamped `audio.segments` for graph & citation links. |
| **Embeddings — English** | **`BAAI/bge-base-en-v1.5`** *(or compact `BAAI/bge-small-en-v1.5`)* | `BAAI/bge-large-en-v1.5`, any HuggingFace dense encoder, or zero-model TF-IDF fallback | Dimensions, sequence limits, and disk/RAM footprints are derived dynamically from the model's `config.json` and file sizes. |
| **Embeddings — Multilingual *(optional)*** | **`BAAI/bge-m3`** | `intfloat/multilingual-e5-small`, or `none` | Install on demand (`kronicle models install --slot embeddingMultilingual`) for multi-language notes and long transcripts. |
| **Cross-Encoder Reranker *(optional)*** | **`cross-encoder/ms-marco-MiniLM-L-6-v2`** | `cross-encoder/ms-marco-MiniLM-L-12-v2`, or `none` | Install on demand (`kronicle models install --slot reranker`) to sharpen hybrid BM25 + dense retrieval. |
| **Vision & OCR *(flexible / lazy)*** | **`active-multimodal-chat`** *(user-selectable slot)* | `ds4sd/SmolDocling-256M-preview`, `microsoft/Florence-2-base`, `microsoft/Florence-2-large`, or any local VLM via `vlm_model_definition` / `model_runtime` | Lazy-triggered only on scanned PDFs, screenshots, receipts, book photos, and whiteboard images. |
| **Synthesis / Chat LLM** | User's existing provider (Claude, ChatGPT, Gemini, Copilot, OpenRouter, etc.) | Any local GGUF / SameDiff model via `kompile local-models` (`ServingSubprocessMain`) | Supports 100% offline personal journaling when paired with `local-runtime`. |

---

## 4. Pre-Configured Personal Integrations

Kronicle enables Kompile's existing zero-secret **[Integrations](/concepts/integrations)** (`CredentialStore` in isolated home auth storage; no environment variables required and secrets never exposed to LLM tool calls):

| Integration | Mode | What Kronicle Brings In |
|---|---|---|
| **Obsidian Vaults & NoteSync** | Local folder + optional Local REST API + file watcher | Plain Markdown notes, `[[wikilinks]]`, YAML frontmatter, `.canvas`, Excalidraw, Dataview — with bidirectional sync |
| **Notion** | Browser OAuth or Internal Integration Token | Pages, databases, reading lists, and NoteSync updates |
| **Google Workspace** | Browser OAuth (selectable read-only scopes, multi-account) | Google Drive files, Gmail threads, Google Docs, and Google Calendar events |
| **Email (IMAP/POP3)** | Local app password *(bilateral credential sharing with Channels)* | Newsletters, receipts, reference emails, and personal notes-to-self |
| **Slack & Discord** | OAuth or Bot Token *(bilateral credential sharing with Channels)* | Saved channels, research threads, and self-DM capture channels |
| **Web Clips & Local Markdown Folders** | Folder watch + `crawl_source` / URL capture | Articles, bookmarks, PDFs, EPUB/text exports, and plain folders of `.md` / `.txt` / audio files |

> Read-only ERP connectors remain part of **[Krucible](/krucible/)** and stay disabled in Kronicle by default.

---

## 5. Dedicated Personal-Brain MCP Tools (Draft Contract) {#personal-brain-mcp-tools}

Alongside Kompile's core `memory`, `semantic_memory`, `ambient_garden`, `dictation`, `crawl_source`, `graph_search`, `rag_search`, `integrations`, and `model_runtime` tools, the planned `kronicle-mcp-server` exposes a focused, low-friction personal-brain surface (both stdio JSON-RPC 2.0 for Claude Desktop / Claude Code / Codex / Cursor and loopback HTTP for web capture panels):

### Capture & Recording
- `capture_note` — write a Markdown entry immediately into the Inbox or Daily Chronicle with optional soft tags and `[[wikilinks]]`
- `append_daily_log` — append a timestamped bullet/thought to today's chronicle entry (`YYYY-MM-DD.md`)
- `transcribe_audio_entry` — run Whisper transcription over an audio/video file (or live dictation recording), save the timestamped transcript as a `voice` entry, and link extracted topics/people
- `clip_source` — capture a URL, excerpt, or quote with source attribution and optional personal commentary
- `capture_visual_note` — ingest a screenshot, whiteboard photo, book page, or scanned PDF using the configured flexible Vision/OCR slot

### Light Graph & Background Gardening
- `link_entries` — add or inspect lightweight relationships (`mentions`, `relates_to`, `follows_up`, `supersedes`, `inspired_by`) without requiring a formal ontology
- `supersede_entry` — record a correction or updated decision that supersedes an older entry so recall automatically promotes the newest version and suppresses stale TODOs
- `tag_entry` / `list_topics` — inspect emergent topics, people, projects, and soft tags across the brain
- `find_related_entries` — embedded SQLite FTS5 BM25 + 2-hop hub-isolated semantic bridge traversal with relation-first `bridgePath` trails and `author` / `synced` / `external_clip` trust weighting
- `garden_inbox` — triage raw inbox notes and voice dumps: propose clean titles, `[[wikilinks]]`, duplicate merges, and extracted open tasks (preview or apply)
- `list_open_threads` — surface unfinished questions, recurring ideas, and unchecked follow-ups across current (non-superseded) notes and meeting transcripts

### Chronological Recall & Synthesis
- `recall_timeline` — build a chronological view of everything recorded about a topic, person, or project across a date window
- `ask_personal_brain` — grounded Q&A over your personal graph and notes with exact file, line, and audio-timestamp citations, relation-first `graphPaths`, `supersededCount`, `trustNotice` for external clips, and explicit `NO_RECORD` abstention
- `summarize_period` — generate daily, weekly, monthly, or project digests linked back to underlying entries

### Workspace, Sync & Profile
- `kronicle_dashboard` — live snapshot of recent captures, inbox count, connected vaults/integrations, active model slots, SQLite FTS5 index count, and local graph status
- `sync_brain_source` — trigger dry-run preview or sync for Obsidian, Notion, Google, Email, Slack, Discord, or watched folders
- `kronicle_profile` / `kronicle_models` — inspect or toggle enabled loaders, BGE English/multilingual variants, Whisper settings, and the Vision/OCR slot
- `load_starter_notebook` — load lightweight sample notebooks (e.g., *Reading & Research Notes*, *Voice Memos & Weekly Projects*) so first-time users can try Kronicle in under 2 minutes

### Bundled Resources (`kronicle://...`) & One-Command Client Setup
- **Resources:** `kronicle://dashboard` · `kronicle://inbox` · `kronicle://timeline/recent` · `kronicle://topics` · `kronicle://profile` · `kronicle://integrations`
- **External AI Client Wiring:** `kronicle setup <claude-code|codex|cursor|all> [--dry-run] [--uninstall]` wires `mcpServers.kronicle` and fenced brain-first instructions cleanly without disturbing existing client settings.

---

## 6. Benchmark-Backed Graph Workload Design

Kronicle's default graph and retrieval settings are informed by Kompile's controlled evaluation across **118 public and enterprise benchmarks** (`112` RAG/Graph/OfficeQA + `6` full-dataset AI Agent Memory suites; see **[Graph & Grounded RAG Benchmarks](/concepts/graph-benchmarks)** and **[Running Evaluations](/concepts/running-evals)**), testing the underlying Kompile graph, memory, and retrieval stack that Kronicle runs on.

> [!NOTE]
> **Evaluation Setup & Disclaimer**
> - **Model & thinking budget:** Every paired arm below was evaluated using **Claude Opus 5.5 on low thinking (`--effort low`)** as the reasoning model (with **Claude Haiku** as the graph extractor on crawled semantic graph runs).
> - **How it was evaluated:** Paired cases ran natively through Kompile's built-in evaluation harness ([`kompile eval builtin`](/concepts/running-evals), zero synthetic mocks, `0` runtime errors across `1,380+` live RAG/Graph/OfficeQA cases and `2,566` full-dataset memory cases) comparing the exact same model across five arms: **Raw (`no-kb`)** (question only), **Chunk RAG (`rag`)** (BM25 lexical chunks), **Semantic Graph RAG / Symbolic Verification (`graph-rag` / `symbolic-kb`)** (2-hop hub-isolated graph traversal or symbolic verification), **Agentic Graph Tools (`kompile-kb-agent`)** (autonomous MCP tool calls with direct disk access forbidden), and **Oracle Docs (`oracle-docs`)** (ground-truth source documents pasted directly into the prompt).
> - **Benchmarks are not perfect:** Most live suites used **stratified sample sizes of `N = 8–20` cases** on a single model at low thinking so we could iterate rapidly on root causes across many domains. Public benchmarks never perfectly mirror your own notes, voice memos, or workflow — treat these scores as **transparent initial numbers to help you decide** where graphs and Kompile's retrieval tools are worth enabling, not as a guaranteed score on every corpus.

### Initial Headline Scores (Claude Opus 5.5, Low Thinking)

| Benchmark | What It Tests | Cases | Opus 5.5 Raw (`no-kb`) | Chunk RAG (`rag`) | Graph RAG / Symbolic KB | Agentic Graph Tools (`kb-agent`) | Oracle Docs (`oracle-docs`) | Key Context |
|---|---|---:|---:|---:|---:|---:|---:|---|
| **Multi-Domain Grounding** | Unanswerable abstention + multi-hop grounding | 20 | `0.100` *(16.7% abstain)* | — | **`0.863`** *(symbolic)* | — | — | **`100%` abstention (12/12)**, **`0.0%` fabrication** (`+76.3 pp` vs raw) |
| **MuSiQue** | 2–4 hop entity bridging (F1) | 8 | `0.000` | `0.425` | **`0.675`** | **`0.883`** | `0.883` | 2-hop graph beats chunk RAG by **`+25.0 pp`**; agentic graph tools match oracle (`+45.8 pp`) |
| **2WikiMultiHopQA** | 4-type multi-hop + bridge comparison (F1) | 8 | `0.500` | `0.625` | **`0.750`** | **`0.875`** | `0.875` | Hub isolation lifted bridge comparison `0.000 → 0.500`; agentic tools match oracle (`+25.0 pp` vs RAG) |
| **HotpotQA** | Bridge + comparison QA (F1) | 10 | `0.100` | `0.900` | **`0.938`** | — | `0.833` | Beats `oracle-docs` by **`+10.5 pp`** (`1.000` GoldDocCov, `0.967` MAP@10) |
| **WikiTableQuestions** | Counting & rollups over unseen tables (Acc@1%) | 12 | `0.167` *(2/12)* | `0.917` | — | **`1.000`** *(12/12)* | `0.917` | Deterministic table-to-graph + live `graph_aggregate` beats even `oracle-docs` (`+83.3 pp` vs raw) |
| **HybridQA** | Table + linked-entity multi-hop (F1) | 8 | `0.125` | `0.375` | — | **`0.625`** | `0.625` | **`+25.0 pp`** over chunk RAG, matching `oracle-docs` |
| **NarrativeQA** | Full 370 KB book/play comprehension (F1) | 10 | `0.435` | `0.271` | — | **`0.521`** | `0.418` | Targeted retrieval beats full-document `oracle-docs` by **`+10.3 pp`** |
| **TAT-QA / FinQA** | Hybrid table + text & 10-K math (Acc@1%) | 20 / 12 | `0.000` / `0.083` | **`0.850`** / **`0.917`** | — | — | `0.800` / `0.833` | IDF-weighted BM25 + clean chunking beats `oracle-docs` on both suites |
| **RAGBench (8-Domain Mean)** | Enterprise adherence (`SUPPORTED` vs `HALLUCINATED`) | 96 | `0.427` | **`0.802`** | — | — | `0.781` | **`+37.5 pp`** vs raw Opus 5.5 and **`+2.1 pp`** above `oracle-docs` across all 8 verticals |

### How Those Findings Map to Kronicle's Defaults

| Graph Mechanism | Why Kronicle Uses It | Default Setting in Kronicle |
|---|---|---|
| **2-hop hub-isolated semantic bridging + relation-first paths** | Naive graph expansion collapses when degree-100+ container hubs (`DOCUMENT`, `CHUNK`, `FOLDER`, `TOPIC`, `KNOWLEDGE_BASE`, or generic tags like `daily` / `voice-memo` / `clip`) flood 2-hop results. Isolating container hubs and serializing relation-first paths drove the **`+12.5 to +45.8 pp`** multi-hop gains above. | `semanticPprHops: 2`, `serializeRelationFirst: true`, `excludeHubTypes` + container tag exclusion in `PersonalBrainService` |
| **IDF-weighted BM25 + heading/table-preserving chunking** | Flat term-overlap misses rare entity names, and splitting Markdown headings/tables across chunks causes counting drift (`14` vs `17` on WTQ `nu-4` before fixing chunk headers). BM25 + heading/table preservation lifted rare-term & long-document QA by **`+14.3 to +40.0 pp`**. | Embedded SQLite FTS5 BM25 (`brain-index.sqlite`) + `preserveHeadings`, `preserveTableHeaders`, `newlineAlignedOverlap` |
| **Zero-LLM deterministic table projection + `graph_aggregate`** | Personal vaults frequently store Markdown/CSV tables (reading lists, expense logs, workout trackers, vendor quotes). Projecting raw tables deterministically into row entities and counting via `graph_aggregate` eliminated LLM counting errors (`12/12 = 1.000` on `WikiTableQuestions`). | `preserveRawTextForTables: true`, `deterministicTableGraphExtraction: true`, `graph_aggregate` enabled in `product-chat-policy.json` |
| **Open-schema grounded verification & abstention** | Enforcing open-schema verification (`ask_graph_verify`, `ask_graph_query`) and explicit `NO_RECORD` abstention eliminated fabrication (**`0.0%` fabrication, `100%` abstention**) without requiring users to maintain a rigid ontology. | `enforceStrictOntology: false`, `openSchemaVerification: true`, `supersede_entry` + `trustLevel` labels |

---

## 7. How Kronicle Compares to Existing Personal Knowledge Tools

| Category | Examples | What They Do | How Kronicle Differs |
|---|---|---|---|
| **Local Markdown Vaults** | Obsidian, Logseq, Dendron | Excellent plain-text editors, backlinks, and community plugins. | Kronicle **syncs with Obsidian** instead of replacing it — adding built-in local Whisper transcription, flexible BGE/reranker semantic search, cross-app connectors (Gmail/Drive/Notion/Slack/Discord), background gardening, and an MCP personal-brain server. |
| **Cloud AI Note & Read-Later Apps** | Notion AI, Readwise Reader, Mem, Reflect, Tana | Hosted workspaces with cloud AI search and proprietary sync. | Your thoughts, journals, and voice recordings live in vendor clouds and subscription silos. Kronicle is **Apache-2.0, local-first, and portable** (plain Markdown + a local knowledge graph on your own disk). |
| **Always-On Capture / Meeting Recorders** | Limitless, Granola, Otter, Screenpipe | Record meetings or desktop audio/video into cloud or local logs. | Focus on raw capture streams without a unified personal knowledge graph across your notes, books, vaults, and external tools. Kronicle connects Whisper transcripts directly to your Markdown vault, links, and MCP clients. |
| **Operational Decision Workbenches** | **[Krucible](/krucible/)**, Enterprise Knowledge Graphs | Formal category trees, multi-source SKU/invoice reconciliation, strict audit verdicts, and ERP pulls. | Purpose-built for enterprise operational correctness. Kronicle keeps the same local graph foundation while **dropping the ontology/ERP weight** for effortless daily recording and personal recall. |

---

## Deep-Dive References in Kompile

- **[Integrations: Obsidian, Notion, Google, Email, Slack & Discord →](/concepts/integrations)**
- **[Walkthrough: Connecting & Using Integrations →](/getting-started/integrations-walkthrough)**
- **[Persistent Memory & Ambient Gardening →](/concepts/memory)**
- **[Graphs & Grounded Reasoning →](/concepts/graphs-and-reasoning)**
- **[Portable Knowledge Bases & Graphs →](/concepts/portable-knowledge-bases)**
- **[Local Models & `local-runtime` Workloads →](/local-models/workloads)**
- **[Kompile Spins CLI →](/cli/spins)** · **[Building a Kompile Spin Walkthrough →](/getting-started/spin-walkthrough)**
- **[Project-Backed Curated Spin Distributions →](/architecture/curated-spin-distributions)**
- **[Krucible for Developers & Integrators →](/krucible/developers)**

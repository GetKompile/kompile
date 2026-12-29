# Ready-to-Publish Content Pack — 2026-12-30

> **Publishing Order:** Publish canonical posts on [Kompile Substack](https://getkompile.substack.com/) first, then import to [Kompile Medium](https://medium.com/kompile) with the canonical URL pointing back to Substack and `?utm_source=medium&utm_medium=blog` on outbound links. Post Article #2's pinned summary on [community.konduit.ai](https://community.konduit.ai/).

---

## Article #1 (Substack Anchor + Medium Cross-Post)

**Title:** Why Frontier Models Still Miss Multi-Hop & Table Questions (and How Local Knowledge Graphs Fix It)  
**Subtitle:** Lessons from 118 live Claude Opus 5.5 benchmarks across financial filings, multi-hop reasoning, and unanswerable prompts  
**Suggested Slug:** `why-frontier-models-still-miss-multi-hop-tables`  
**Medium Canonical URL:** `https://getkompile.substack.com/p/why-frontier-models-still-miss-multi-hop-tables`

Most teams assume that once you move to a frontier reasoning model and drop your PDFs and spreadsheets into standard chunk-based search (splitting files into fixed text snippets and retrieving the top few matches), accuracy is mostly a solved problem.

When we ran **118 live evaluation suites** (1,380+ live cases across financial filings, multi-hop research questions, tables, contracts, and unanswerable prompts) against the exact same frontier model (**Claude Opus 5.5**, zero mocks, zero runtime errors), three systematic failure modes showed up over and over:

1. **Unanswerable questions trigger confident fabrication.** Across 20 multi-domain clinical, financial, and enterprise verification cases, the raw model scored **`0.100`** overall and abstained on only **`16.7%`** of unanswerable prompts.
2. **Multi-hop questions break chunk search.** When the answer requires connecting Person A in Document 1 to Organization B in Document 2—and Document 2 shares no keywords with the question—standard chunk search misses the bridge document. On **MuSiQue** (2-hop, `N = 8`), chunk search stalled at **`0.425` F1**; on **MuSiQue-Hard v2** (3-hop and 4-hop chains, `N = 8`), chunk search scored **`0.500`** on 3-hop chains.
3. **Long tables cause quiet arithmetic and counting drift.** Even when you paste the exact ground-truth filing directly into the prompt (`oracle-docs`), frontier models miscount rows or misread multi-column financial tables. On **FinQA** (12 S&P 500 10-K tables), raw Opus scored **`0.167`** and `oracle-docs` scored **`0.833`**. On **WikiTableQuestions** (12 unseen tables), raw Opus scored **`0.167`** and `oracle-docs` scored **`0.917`**.

### How a Local Knowledge Graph Fixes All Three

Before an agent answers, [Kompile](https://www.getkompile.com/?utm_source=substack&utm_medium=post1) builds a portable local index file (a `.kgraph`) inside your project folder that connects people, organizations, clauses, and structured table rows explicitly—and exposes verification tools the agent queries instead of guessing from raw text:

| Benchmark (Claude Opus 5.5) | Cases (`N`) | Raw Opus (`no-kb`) | Chunk RAG (`rag`) | Full Ground-Truth Prompt (`oracle-docs`) | Kompile Graph Tools |
|---|---:|---:|---:|---:|---:|
| **Multi-Domain Grounding** (Score / Abstain / Fab) | 20 | `0.100` (16.7% / 8.3%) | — | — | **`0.863`** (**100% / 0.0% fab**) |
| **MuSiQue** (2-hop F1) | 8 | `0.000` | `0.425` | `0.883` | **`0.883`** (`+45.8 pp` vs RAG) |
| **MuSiQue-Hard v2** (3-hop accuracy) | 8 | `0.208` overall | `0.500` (3-hop) | `0.750` overall | **`1.000` (3-hop)** / **`8/8` factual** |
| **FinQA** (10-K tables, Acc@1%) | 12 | `0.167` | `0.917` | `0.833` | **`1.000`** (`12/12`, beats oracle) |
| **WikiTableQuestions** (Unseen tables, Acc@1%) | 12 | `0.167` | `0.917` | `0.917` | **`1.000`** (`12/12`, beats oracle) |

- **Explicit verification (`ask_graph_verify`)** returns `SUPPORTED`, `REFUTED`, or `UNKNOWN` with citations. On Multi-Domain Grounding, abstention reached **100% (12/12)** and fabrication dropped to **0.0%**.
- **Relationship traversal (`graph_search`)** follows links between entities across documents even when vocabulary changes—closing the multi-hop gap by `+25.0` to `+50.0 pp` over chunk RAG.
- **Deterministic table aggregation (`graph_aggregate`)** turns spreadsheets and PDF tables into queryable rows with zero LLM crawl cost and computes sums/counts deterministically—sweeping **12/12** on both FinQA and WikiTableQuestions.

*(Transparency note: individual deep-dive suites above use `N = 8–20` paired cases alongside our broader 118-suite corpus so every run stays reproducible and auditable in `evals/GRAPH_BENCHMARK_FINDINGS.md`.)*

### Try It on Your Own Folder in Under 5 Minutes

```bash
curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash
```

- [Quick Start & Docs](https://docs.getkompile.com/getting-started/?utm_source=substack&utm_medium=post1)
- [Full 118-Suite Graph Benchmark Report](https://docs.getkompile.com/concepts/graph-benchmarks?utm_source=substack&utm_medium=post1)
- [Managed Cloud & On-Premise Deployments](https://www.getkompile.com/#contacts?utm_source=substack&utm_medium=post1)
- [Join the Kompile Discord](https://discord.gg/wjbxqVZFdF)

**LinkedIn Hook:**  
Even when you hand Claude Opus the exact ground-truth 10-K filing (`oracle-docs`), it scored `0.833` on FinQA (`N = 12`) and `0.917` on WikiTableQuestions (`N = 12`). Turning tables into a local, queryable graph with deterministic aggregation pushed both to `1.000` (`12/12`)—and dropped fabrication to `0.0%` on unanswerable verification cases (`N = 20`). Full breakdown + Apache-2.0 install in our first Substack post: https://getkompile.substack.com/

**X / Short Hook:**  
Chunk RAG breaks when doc #2 shares zero keywords with your query—and LLMs still miscount 20-row tables. Across 118 live Claude Opus benchmarks, local `.kgraph` traversal + deterministic table aggregation hit 12/12 on FinQA & WikiTableQuestions and 0% fabrication on unanswerables. Full numbers: https://getkompile.substack.com/

---

## Article #2 (DL4J 2026 Bridge Post — Substack + Medium + Discourse Pinned Notice)

**Title:** Eclipse Deeplearning4j in 2026: The 1.0.0-Rewrite, SameDiff, PyTorch/ONNX Import, and CUDA 12 — Plus How It Powers Kompile  
**Subtitle:** A plain-English status update from the maintainers for developers hitting `1.0.0-M2.1` limits, snapshot POM questions, or modern GPU bring-up  
**Suggested Slug:** `eclipse-deeplearning4j-2026-rewrite-samediff-cuda12-kompile`

If you have visited [community.konduit.ai](https://community.konduit.ai/) or [deeplearning4j.konduit.ai](https://deeplearning4j.konduit.ai/) recently, you probably ran into one of the questions developers ask us every week: *Is DL4J still actively developed? Where is CUDA 12 support? Why does `1.0.0-M2.1` hit errors on modern PyTorch `.pt` or SameDiff graphs? How do I run on Android, ARM, or edge? And how does Kompile fit in?*

Here is the direct status update from the maintainers:

1. **The active development line is `1.0.0-rewrite` (`org.eclipse.deeplearning4j:*`).** If your POM still references `1.0.0-beta7` or `1.0.0-M2.1` under legacy `org.deeplearning4j` / `org.nd4j` coordinates, you are on the legacy line. Start with the [1.0.0-rewrite Snapshots & Daily Builds guide](https://deeplearning4j.konduit.ai/en-1.0.0-rewrite/getting-started/snapshots) and the [Namespace Migration Guide](https://deeplearning4j.konduit.ai/en-1.0.0-rewrite/migration/namespace-migration).
2. **SameDiff + Dynamic Shape Plan (DSP) is the primary execution path.** New workloads—transformers, LLMs, VLMs, embeddings, audio, diffusion, and model imports—run on SameDiff + DSP across CPU (x86_64/ARM64), NVIDIA CUDA 12/13, Vulkan, Apple Silicon, Android/iOS AOT (SDX), and WebGPU/WASM. *(See the [1.0.0-rewrite Hardware Backends matrix](https://deeplearning4j.konduit.ai/en-1.0.0-rewrite/nd4j/backends/hardware-backends) for tested vs. experimental backends.)*
3. **Battle-tested daily inside [Kompile](https://www.getkompile.com/?utm_source=dl4j_blog&utm_medium=post2):** We build and run Kompile—an Apache-2.0 local-first AI agent workbench, reasoning knowledge-graph runtime, and local model platform—directly on top of the rewrite stack.
4. **Commercial support & custom AI systems:**
   - Need help upgrading a production DL4J stack, tuning custom C++/CUDA/Vulkan kernels, or building a custom enterprise AI system on Kompile? Talk to **[Konduit Consulting](https://www.konduit.ai/dl4j-consulting?utm_source=dl4j_blog&utm_medium=post2)**.
   - Want ready-to-run open-core agent software (Apache-2.0, Managed Cloud, or On-Premise)? Start at **[www.getkompile.com](https://www.getkompile.com/?utm_source=dl4j_blog&utm_medium=post2)** or [docs.getkompile.com](https://docs.getkompile.com/?utm_source=dl4j_blog&utm_medium=post2).

### Ready-to-Pin Discourse Banner Copy (`community.konduit.ai`)

> **2026 Maintainer Update:** Active Eclipse DL4J development lives on the `1.0.0-rewrite` branch (`org.eclipse.deeplearning4j:*`, SameDiff + DSP, CUDA 12/13, Vulkan, Android/SDX). Start with the [1.0.0-rewrite Snapshots Guide](https://deeplearning4j.konduit.ai/en-1.0.0-rewrite/getting-started/snapshots). Need commercial DL4J/runtime engineering? Visit [Konduit Consulting](https://www.konduit.ai/dl4j-consulting?utm_source=dl4j_community&utm_medium=banner). Looking for our Apache-2.0 local AI agent & knowledge-graph workbench built on DL4J? Explore [Kompile](https://www.getkompile.com/?utm_source=dl4j_community&utm_medium=banner).

---

## Article #3 (Developer Conversion Post — Substack + LinkedIn)

**Title:** Keep Your Existing Coding CLI — Add Peer-Synced Memory, Staged Drafts, and Fail-Closed Checks in 5 Minutes  
**Subtitle:** Drop-in MCP governance underneath Claude Code, Codex, OpenCode, and local models—with zero cloud database

You do not have to throw away Claude Code, Codex, OpenCode, or Antigravity to stop agents from losing context between machines, burning tokens grepping blindly, or overwriting your working tree without review.

Kompile plugs underneath your existing tools via standard MCP (Model Context Protocol):

- **Clean global vs. project separation:** Global credentials and settings live in `~/.kompile/`; project-specific memory, local code indexes, and rules stay inside `<project>/.kompile/` so your repository remains portable.
- **Staged drafts instead of surprise edits:** Agents write multi-file refactors into a reviewable draft overlay (CLI or `:8084` Coding Tools browser view) before a single line hits your working tree.
- **Fail-closed language-server checks:** Before an agent marks work complete, Kompile runs real compiler/LSP diagnostics across every touched file and refuses to pass when a server fails to respond.
- **Peer-synced recall on your own hardware:** Share verified project memory across laptops and build workstations without cloud vendor lock-in.

Install in one command and run `kompile onboard`:
```bash
curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash
```
[Quick Start Guide →](https://docs.getkompile.com/getting-started/?utm_source=substack&utm_medium=post3) · [Discord Community →](https://discord.gg/wjbxqVZFdF)

---

## Worked Example #1: Zero-Fabrication Financial Table Audit in 5 Minutes

*Targets visitors landing on `www.getkompile.com/finance`, `www.getkompile.com/knowledge`, and `krucible.getkompile.com`.*

1. **Install & initialize a local project workspace:**
   ```bash
   curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash
   mkdir -p ~/demos/q4-audit && cd ~/demos/q4-audit
   kompile onboard
   ```
2. **Crawl a local folder of spreadsheets / 10-K tables into `.kgraph`:**
   Drop CSV/Excel/PDF tables into `./data/` and run `crawl_source(path="./data")`. Kompile automatically projects tables and rows into queryable graph entities (`LocalTableGraphExtractor`, zero LLM crawl cost).
3. **Compute exact deterministic rollups (no LLM mental math):**
   Run `graph_aggregate(entityType="TABLE_ROW", groupBy="segment", metric="revenue", op="SUM")` to get exact sums, row counts, and source table provenance.
4. **Verify executive claims with strict abstention:**
   Run `ask_graph_verify(atom="exceededMarginTarget(NorthAmerica, Q4_2025)")`. Returns `SUPPORTED`, `REFUTED`, or `UNKNOWN` with citations—never fabricates when evidence is absent (`0.0%` fabrication across 12/12 unanswerables on Multi-Domain Grounding).
5. **Next step:** Connect live read-only ERPs with [Krucible Playbooks](https://krucible.getkompile.com/playbooks/) or request a [Managed Cloud / On-Premise pilot](https://www.getkompile.com/#contacts).

---

## Worked Example #2: 5-Minute Staged-Draft Safety Loop Under Claude Code or Codex

*Targets visitors landing on `docs.getkompile.com/getting-started/` and `docs.getkompile.com/server/`.*

1. **Install Kompile and attach it to your existing coding CLI:**
   ```bash
   curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash
   cd /path/to/your-repo && kompile onboard
   ```
2. **Index the repository locally:** Ask your agent to run `local_code_index` and inspect symbol callers via `lsp` `references` instead of blind recursive greps.
3. **Stage changes in a reviewable draft:** Ask your agent to place multi-file edits into a Kompile `draft` and inspect every hunk in the Coding Tools browser view (`kompile web --app coding-tools`, `:8084`) or via `kompile draft diff`.
4. **Enforce fail-closed verification before applying:** Run `lsp` `check` across all touched files; apply the draft only after every file returns `PASS` (`OVERALL PASS`).

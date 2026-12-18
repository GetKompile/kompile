# Changelog

All notable platform, benchmark, and documentation milestones for **Kompile** (`GetKompile/kompile`) are tracked here.

---

## 2026-12-18 — Agentic Ecosystem Benchmarks (`AgentDojo`, `τ²-bench Retail`, `SWE-bench Verified`) & ACP Enforcer/MCP Fixes

- **3 Pure-Java Agentic Ecosystem Benchmarks (`evals/run.sh agentdojo|tau2-retail|swebench-verified`):** Added live pure-Java runners and real stdio MCP sandboxes (`AgentDojoMcpServer`, `Tau2RetailMcpServer`, `SweBenchBenchmarkRunner`) verified on Claude Opus 5.5 (`--effort low`, `0` runtime errors): **`τ²-bench Retail`** (`kompile-enforcer` doubled **`pass^2` consistency `0.250 → 0.500`** and lifted `pass@1` `0.500 → 0.563`), **`AgentDojo Banking`** (`1.000` utility / `0.000` ASR with zero false positives on both Opus and Haiku), and **`SWE-bench Verified`** (`kompile acp` exact `6/6` parity with stock `claude-code`, `0.667` resolved). See [Agentic Ecosystem Benchmarks](/concepts/graph-benchmarks#agentic-ecosystem-benchmarks).
- **Fixes #26–#28 (`kompile acp` Enforcer Parity, Explicit Session MCP Activation & Universal 3rd-Party CLI MCP Forwarding):** Wired `.kompile/enforcer-config.json` auto-loading into `KompileAcpServer`, auto-activated ACP client-supplied `mcpServers` tools in `DynamicToolManager`, and bridged ACP `session/new` `mcpServers` across **all** 3rd-party CLI backends (Claude Code, Codex, Gemini CLI, OpenCode/Crush — fixing `applyLaunchEnvironment` multi-server copy, Qwen Code, Pi, Antigravity `agy`, and generic ACP agents) plus `KOMPILE_SESSION_MCP_SERVERS_FILE` gateway forwarding through `kompile mcp-stdio` for enterprise-policy CLIs (live-verified `6/6 = 1.000` on `AgentDojo Banking` with zero workspace `.mcp.json`).
- **Production Long-Term Memory Timeline & Observer (`kompile-cli-main`):** Promoted the 3-tier chronological timeline (`session_timeline.md` + lossless `uNNNN_timeline.md` shards), zero-LLM temporal-range shard retrieval, and opt-in `MemoryObserverService` into production `MemoryTool` (`action=timeline|observe`, automatic temporal boost on `recall`) and `ChatMemory.buildMemoryContext`.
- **End-to-End Binary `.xlsx`/`.pdf` + SameDiff `bge-base-en-v1.5` Dense Hybrid Eval (`evals/run.sh binary-dense`):** Verified real OOXML `.xlsx` formula workbooks, multi-page digital `.pdf` tables, and real SameDiff `bge-base-en-v1.5` (`optimizerFp16: false`) hybrid retrieval live (`21` cases × `3` arms, `0` errors): `no-kb 0.191` → `rag-lexical 0.648` → **`rag-hybrid 0.697`** (`+14.3 pp` passage recall `0.714 → 0.857`; `7/8 = 0.875` on real `.xlsx`/`.pdf` files).

---

## 2026-12-17 — 118-Suite Graph & Memory Benchmarks, Per-Domain Findings, Unified Local Model Bootstrap, Kronicle Spin & Agent-Ready Docs

- **118-Suite Live Graph, Grounded RAG & Memory Benchmarks (Per-Domain Findings & Recommendations):** Published [Graph & Grounded RAG Benchmarks](/concepts/graph-benchmarks) (`112` RAG/Graph/OfficeQA suites + `6` AI Agent Memory suites, `3,946+` live evaluations on Claude Opus 5.5 `--effort low`, `0` errors) and [Practical Recommendations](/concepts/graph-benchmarks#practical-recommendations) with full benchmark scope disclaimers, documenting 11-domain findings and 25 production fixes including zero-loss Freebase KGQA wins over `oracle-docs` (`RoG-CWQ +17.0 pp`, `RoG-WebQSP +9.4 pp`), 2-hop hub-isolated semantic PPR (`MuSiQue 0.425 → 0.883`), deterministic zero-LLM `LocalTableGraphExtractor` + `graph_aggregate` (`WikiTableQuestions 0.167 → 1.000`, `BizBench SEC-NUM 0.938` `+18.8 pp` vs. oracle, `DocFinQA` `16,553` entities), open-schema symbolic abstention (`100%` abstention, `0%` fabrication), and long-term memory (`LongMemEval-S 88.6%` full 500/500, `LoCoMo 91.8%` full 1,986/1,986, `BEAM 100K 78.8%` / `1M 78.3%` `$0` timeline, `BEAM 10M 61.7%` Haiku Observer + temporal shards).
- **Unified Dynamic Local Model Bootstrap:** Shipped `kompile local-models` (`presets`, `bootstrap`, `select`) in `kompile-cli-main` with dynamic metadata resolution from model configs and shared cache across spins (`kompile`, `krucible`, `kronicle`, `elthoria`).
- **Kronicle Spin (`/kronicle/`):** Launched standalone `GetKompile/Kronicle` personal-brain harness (`~/.kronicle`) alongside refreshed analyst-first [Krucible](/krucible/) and [Krucible for Developers](/krucible/developers) docs.
- **Agent-Ready Documentation:** Added auto-generated `llms.txt`, `llms-full.txt`, OpenAPI 3.1 (`openapi.json`), and dated changelog.

---

## 2026-12-15 — Krucible Standalone Spin (`GetKompile/Krucible`)

- Shipped Krucible as a dedicated local-first operational decision harness (`~/.krucible`) centered on messy product catalogs, SKU/part reconciliation, Excel/PDF loaders, 11 read-only ERP connectors, and Contextual Intelligence (`:8083`).

---

## 2026-12-07 — Coding Tools (`:8084`) & Modular Companion Apps

- Split modular companion apps (`coding-tools`, `contextual-intelligence`, `crawl-manager`, `local-runtime`, `model-staging`, `pipeline-serving`) cleanly around the slim CLI + Web Harness (`:8081`).

---

- **GitHub Releases:** [github.com/GetKompile/kompile/releases ↗](https://github.com/GetKompile/kompile/releases)

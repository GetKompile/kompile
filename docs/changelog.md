# Changelog

All notable harness, reasoning, benchmark, and documentation milestones for **Kompile** are tracked here.

---

## 2026-12-23 — Pure End-User Harness Documentation, Hybrid Reasoning & Reasoning Traces

- **Dedicated End-User Harness Site & Library Development Split:** Separated all library, SDK, embedding, extension authoring, and internal architecture guides into the standalone **Library Development** documentation site, keeping the main Kompile docs focused strictly on end-user harness workflows, CLI/Web interfaces, MCP tools, and conceptual/mathematical frameworks.
- **Hybrid Reasoning & Reasoning Traces:** Added dedicated conceptual and mathematical documentation for **[Hybrid Reasoning](/concepts/hybrid-reasoning)** (neuro-symbolic verification loops, Datalog/FOL/OWL-RL, fuzzy type membership, PSL/HL-MRF, MEBN/Bayesian networks, Subjective Logic fusion, QBAF/DF-QuAD dialectical adjudication, and quantitative models) and rebuilt **[Reasoning Traces & Explainability](/concepts/reasoning-traces)** around the external proof-tree model, deterministic gap analysis, W3C PROV lineage, and MCP inspection tools.

---

## 2026-12-18 — Agentic Ecosystem Benchmarks (`AgentDojo`, `τ²-bench Retail`, `SWE-bench Verified`) & ACP Enforcer/MCP Parity

- **Agentic Ecosystem Benchmarks:** Added live benchmark suites verified on Claude Opus 5.5 (low effort, `0` runtime errors): **`τ²-bench Retail`** (the Enforcer doubled **`pass^2` consistency `0.250 → 0.500`** and lifted `pass@1` `0.500 → 0.563`), **`AgentDojo Banking`** (`1.000` utility / `0.000` attack success rate with zero false positives), and **`SWE-bench Verified`** (ACP parity with stock `claude-code`, `0.667` resolved). See [Agentic Ecosystem Benchmarks](/concepts/graph-benchmarks#agentic-ecosystem-benchmarks).
- **ACP Enforcer Parity & Universal 3rd-Party CLI MCP Forwarding:** Auto-loaded project enforcer rules into `kompile acp`, auto-activated client-supplied session MCP tools, and bridged session MCP servers cleanly across external CLI agents (Claude Code, Codex, Gemini CLI, OpenCode, Qwen Code, Pi, Antigravity `agy`, and generic ACP clients).
- **Long-Term Memory Timeline & Observer:** Promoted the 3-tier chronological session timeline, fast temporal-range recall, and opt-in background memory observer into the `memory` MCP tool (`action=timeline|observe`, with automatic temporal boosting during `recall`).
- **End-to-End Spreadsheet/PDF & Dense Hybrid Retrieval Evaluation:** Verified real formula spreadsheets, multi-page digital PDF tables, and local dense hybrid retrieval live (`21` cases across `3` arms, `0` errors): no-KB `0.191` → lexical RAG `0.648` → **hybrid RAG `0.697`** (`+14.3 pp` passage recall `0.714 → 0.857`; `7/8 = 0.875` on real `.xlsx`/`.pdf` files).

---

## 2026-12-17 — 118-Suite Graph & Memory Benchmarks, Unified Local Model Bootstrap, Kronicle Spin & Agent-Ready Docs

- **118-Suite Live Graph, Grounded RAG & Memory Benchmarks:** Published [Graph & Grounded RAG Benchmarks](/concepts/graph-benchmarks) (`112` RAG/Graph/OfficeQA suites + `6` AI Agent Memory suites, `3,946+` live evaluations on Claude Opus 5.5 low effort, `0` errors) and [Practical Recommendations](/concepts/graph-benchmarks#practical-recommendations), documenting 11-domain findings including zero-loss KGQA gains over oracle documents (`RoG-CWQ +17.0 pp`, `RoG-WebQSP +9.4 pp`), 2-hop hub-isolated semantic PPR (`MuSiQue 0.425 → 0.883`), deterministic table-to-graph extraction + `graph_aggregate` (`WikiTableQuestions 0.167 → 1.000`, `BizBench SEC-NUM 0.938` `+18.8 pp` vs. oracle, `DocFinQA` `16,553` entities), strict symbolic abstention (`100%` abstention, `0%` fabrication), and long-term memory (`LongMemEval-S 88.6%` full 500/500, `LoCoMo 91.8%` full 1,986/1,986, `BEAM 100K 78.8%` / `1M 78.3%`, `BEAM 10M 61.7%`).
- **Unified Local Model Bootstrap:** Shipped `kompile local-models` (`presets`, `bootstrap`, `select`) with dynamic model discovery and a shared local cache across Kompile, Krucible, Kronicle, and Elthoria.
- **Kronicle Spin (`/kronicle/`):** Launched standalone personal-brain harness (`~/.kronicle`) alongside refreshed analyst-first [Krucible](/krucible/) documentation.
- **Agent-Ready Documentation:** Added auto-generated `llms.txt`, `llms-full.txt`, `.well-known/mcp.json`, and dated changelog.

---

## 2026-12-15 — Krucible Standalone Spin

- Shipped Krucible as a dedicated local-first operational decision harness (`~/.krucible`) centered on messy product catalogs, SKU/part reconciliation, spreadsheet/PDF loaders, 11 read-only ERP connectors, and Contextual Intelligence (`:8083`).

---

## 2026-12-07 — Coding Tools (`:8084`) & Modular Companion Apps

- Split modular companion apps (`coding-tools`, `contextual-intelligence`, `crawl-manager`, `local-runtime`, `model-staging`, `pipeline-serving`) cleanly around the CLI + Web Harness (`:8081`).

---

- **GitHub Releases:** [github.com/GetKompile/kompile/releases ↗](https://github.com/GetKompile/kompile/releases)

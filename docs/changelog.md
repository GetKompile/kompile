# Changelog

All notable platform, benchmark, and documentation milestones for **Kompile** (`GetKompile/kompile`) are tracked here.

---

## 2026-12-17 — 37-Suite Graph Benchmarks, Unified Local Model Bootstrap, Kronicle Spin & Agent-Ready Docs

- **37-Suite Live Graph & Grounded RAG Benchmarks:** Published [Graph & Grounded RAG Benchmarks](/concepts/graph-benchmarks) (tested head-to-head on Claude Opus, `424+` live cases, `0` errors), documenting 7 production fixes including 2-hop hub-isolated semantic PPR (`MuSiQue 0.425 → 0.883`), deterministic zero-LLM `LocalTableGraphExtractor` + `graph_aggregate` (`WikiTableQuestions 0.167 → 1.000`), and open-schema symbolic abstention (`Multi-Domain Grounding 0.100 → 0.863`, `100%` abstention, `0%` fabrication).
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

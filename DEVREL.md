---
spec: devrel.md/0.2
product: Kompile
url: https://docs.getkompile.com/
repo: https://github.com/GetKompile/kompile
stage: unknown
updated: 2026-12-28
---

# DEVREL.md — Kompile

## Product
- **Name:** Kompile (`GetKompile/kompile`)
- **License:** Apache-2.0 open source
- **Category:** Local-first coding-agent workbench, peer-synced memory/search layer, and grounded knowledge-graph runtime
- **Surfaces:** Slim CLI & Web Harness (`:8081`), Coding Tools (`:8084`), Local Runtime (`local-runtime`), Model Staging (`:8090`), plus dedicated spins ([Krucible](https://krucible.getkompile.com/) for messy operational data/catalogs, [Kronicle](https://github.com/GetKompile/Kronicle) for personal knowledge, and [Elthoria](https://elthoria.getkompile.com/) for interactive worlds).

## Value proposition
Kompile lets engineers running Claude Code, Codex, OpenCode, Hermes, or local models keep their existing agents while gaining peer-synced local recall, deterministic guardrails, staged drafts, and grounded `.kgraph` verification on their own hardware — in under 5 minutes without a cloud database.

## ICPs

### 1. Teams & senior engineers running multi-agent coding workflows across machines
- **Technical context:** Already using Claude Code, Codex, OpenCode, Antigravity, or local open-weight models across laptops and build workstations; wants shared recall, code navigation, and safety rails without switching harnesses.
- **Company stage & team size:** Startup to mid-market engineering teams (1–50 engineers) and open-source maintainers *(inferred)*.
- **Use case:** Multi-repo feature delivery, parallel subagents, diff/draft review (`:8084`), fail-closed LSP verification, and local/remote mTLS peer sync.
- **Hiring moment:** When agents lose context across sessions/machines, burn tokens grepping blindly, or make unreviewed edits directly to the working tree *(inferred)*.
- **Goals & pains:** Higher pass rate from smaller/cheaper/local models; reproducible builds and edit locks; zero cloud memory vendor lock-in.
- **Alternatives:** Standalone coding CLIs with flat `MEMORY.md`/`CLAUDE.md` files, hosted cloud memory SaaS (Mem0, Honcho, Supermemory), or cloud coding sandboxes *(inferred)*.
- **Switching forces:** Push: context drift and cloud-sandbox friction *(inferred)*. Pull: drop-in MCP/ACP integration underneath existing CLIs. Anxiety: setup complexity or interfering with existing `~/.claude` / `~/.codex` configs. Habit: raw CLI usage.
- **Decision:** Bottom-up developer adoption (free Apache-2.0 install).
- **Activation event:** Installing `kompile`, connecting an existing provider or CLI via `kompile onboard` / MCP, and completing a real multi-file edit or search session in a project folder.

### 2. Platform & AI engineers building grounded graph/RAG workflows over messy enterprise data
- **Technical context:** Building citation-backed verification, table aggregation, or multi-hop reasoning over spreadsheets, PDFs, ERPs, or internal documents — either directly in Kompile or via the standalone **Krucible** spin.
- **Company stage & team size:** Mid-market to enterprise data/AI engineering teams *(inferred)*.
- **Use case:** Replacing fragile chunk-only RAG with `.kgraph` semantic PPR, `LocalTableGraphExtractor` + `graph_aggregate`, and `ask_graph_verify` (`0%` fabrication on missing evidence across 37 live Claude Opus benchmarks).
- **Alternatives:** Plain vector RAG, cloud document parsers (Reducto, LlamaParse), or Snowflake-locked decision platforms (Palantir AIP, RelationalAI) *(inferred)*.
- **Activation event:** Crawling a local folder into `.kgraph` and getting a cited `SUPPORTED`/`REFUTED`/`UNKNOWN` verdict or exact `graph_aggregate` rollup.

## Anti-personas
- **IT/SecOps teams looking solely for a network-layer MCP proxy** (centralized SSO/DLP/SIEM gateway like Obot or ToolHive) — Kompile operates inside the agent execution loop and runs *behind* those gateways.
- **Non-technical buyers expecting a turnkey SaaS cloud platform** with no local CLI or self-hosted footprint *(inferred)*.

## North Star
- **North Star metric:** `unknown` *(team has not published a single North Star metric yet)*
- **Target Time to Hello World:** `< 5 minutes` *(proposed)*
- **Measured Time to Hello World:** `unknown`

## Activation
- **Activation event:** Completing `kompile onboard` and executing one real managed-tool session (edit, search, or crawl) inside a local project folder *(proposed)*.
- **Activation rate:** `unknown`
- **Retention:** `unknown`

## Funnel health

| Stage | Gate | Now | Pass |
| --- | --- | --- | --- |
| Awareness | `<X>%` target audience reach | `unknown` | `unknown` |
| Onboarding | Median time to first success `< 5 min`, first-run success `> 80%` | Prerequisites, expected output, and dry-run modes documented (2026-12-17); telemetry not measured | `unknown` |
| Activation | Activated developers / month | `unknown` | `unknown` |
| Engagement | Retention `<X>%` over `<window>` | `unknown` | `unknown` |
| Monetization | Open-source Apache-2.0 core | `n/a` | `n/a` |

## Docs map
- **Marketing site:** https://getkompile.com/
- **Docs home:** https://docs.getkompile.com/
- **Quick Start:** https://docs.getkompile.com/getting-started/
- **Agent discovery:** `llms.txt`, `llms-full.txt`, `SKILL.md`, `openapi.json`, `robots.txt`, `sitemap.xml`
- **Benchmarks (118 suites):** https://docs.getkompile.com/concepts/graph-benchmarks
- **Changelog:** https://docs.getkompile.com/changelog
- **Krucible spin docs:** https://krucible.getkompile.com/
- **Elthoria spin docs:** https://elthoria.getkompile.com/
- **Library Development docs:** https://library.getkompile.com/
- **Blog (Substack):** https://getkompile.substack.com/
- **Medium publication:** https://medium.com/kompile
- **LinkedIn company page:** https://www.linkedin.com/company/getkompile/
- **Discord community:** https://discord.gg/wjbxqVZFdF
- **Cross-portfolio funnel telemetry (PostHog + read-only MCP):** `docs/plans/portfolio-analytics-funnel.md`

## Voice and guardrails
- **No preemptive low-level technology jargon on landing pages or quickstarts:** Keep Java/JVM/JDK/JBang, GPU drivers, CUDA/ZLUDA/ROCm classifiers, and internal framework names (`ND4J`, `DL4J`, `Spring Boot`) out of landing pages and quickstarts — keep them on `/local-models/`, `/architecture/`, and `/development/`.
- **Define concepts before naming them:** Always explain `~/.kompile/` vs `<project>/.kompile/`, MCP, ontologies, `.kgraph`, Fact Sheets, and Enforcer/Judge in plain English before using the terms.
- **Facts over hype:** Cite exact live-verified benchmark numbers (`evals/GRAPH_BENCHMARK_FINDINGS.md`) and disclose sample sizes (`N = 8–20`, `424+` live cases) honestly.

## Open questions
- What is the monthly count of activated developers (needed to move `stage` out of `unknown`)?
- What privacy-preserving opt-in or local diagnostic signal should measure median time to first successful session?

<!-- Generated with devrel.md -->

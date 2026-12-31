#!/usr/bin/env node
/**
 * Generates docs/public/llms.txt and docs/public/llms-full.txt for AI agent
 * discovery and full-context ingestion during the Kompile VitePress build.
 */
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const __dirname = path.dirname(fileURLToPath(import.meta.url))
const docsRoot = path.resolve(__dirname, '..')
const publicDir = path.join(docsRoot, 'public')
const baseUrl = (process.env.DOCS_SITE_URL || 'https://docs.getkompile.com').replace(/\/+$/, '')

const curatedSections = [
  {
    heading: 'Start Here & Ecosystem',
    pages: [
      { file: 'index.md', url: '/', title: 'Kompile Home', summary: 'Standardize how you operate AI agent fleets at scale across grounded knowledge work & research, data collection, coding, and local model execution.' },
      { file: 'getting-started/README.md', url: '/getting-started/', title: 'Quick Start', summary: 'Two-folder mental model (~/.kompile and <project>/.kompile), install, onboard, and first session in under 5 minutes.' },
      { file: 'getting-started/gradual-onboarding.md', url: '/getting-started/gradual-onboarding', title: 'Gradual Onboarding (Workspace · Fork · Complementary Grounding)', summary: 'Three single-machine-first entry paths into Kompile: Path 1 Complete Workspace (easiest visual start via Web Harness :8081 -> Kourier :8085 -> use-case tracks), Path 2 Build a Fork / Keep Your Own Harness (Web Harness side-by-side CLIs, filtered MCP/ACP sidecar for Hermes/Claude/Codex/custom loops, headless tmux/evals, Spins like Krucible/Kronicle/Elthoria, and Step 2 multi-machine/phone sync via /#/sources or kompile peer pair), and Path 3 Add Complementary Reasoning & Grounding (.kgraph, hybrid reasoning, Contextual Intelligence :8083, Crawl Manager :8082).' },
      { file: 'getting-started/quickstarts.md', url: '/getting-started/quickstarts', title: 'Quickstarts by Audience', summary: 'Setup guides for Codex, Claude Code, Antigravity, Copilot, OpenCode, OpenRouter, Fireworks, Together, and Local Models.' },
      { file: 'getting-started/companion-modules.md', url: '/getting-started/companion-modules', title: 'Modular Companion Apps', summary: 'Install Kourier (:8085), local-runtime, Coding Tools (:8084), Contextual Intelligence (:8083), Crawl Manager (:8082), and Model Staging (:8090).' },
      { file: 'concepts/why-kompile.md', url: '/concepts/why-kompile', title: 'Why Kompile (vs. Alternatives)', summary: 'Comparison against standalone CLIs, hosted memory SaaS, cloud factories, and IT MCP gateways.' },
      { file: 'changelog.md', url: '/changelog', title: 'Changelog', summary: 'Dated release notes and major platform/benchmark milestones.' }
    ]
  },
  {
    heading: 'Harness, Coding Workbench, Guardrails & Peers',
    pages: [
      { file: 'concepts/harness.md', url: '/concepts/harness', title: 'Harness Overview', summary: 'CLI, Web Harness (:8081), Enforcer, Judge, subagent budgets, and peer sync.' },
      { file: 'concepts/multiplayer.md', url: '/concepts/multiplayer', title: 'Multiplayer (Shared Context, Peer Queries & Owner Task Dispatch)', summary: 'How paired Kompile peers share context without copying files (federated search/read, chat/log browsing), coordinate live via Kourier (:8085) and agent mailboxes, and dispatch tasks directly to owners/machines (task(peer=..., project_dir=...), PeerTaskScheduler, opt-in listener flags).' },
      { file: 'concepts/computer-use.md', url: '/concepts/computer-use', title: 'Computer Use (Desktop, Browser & Phone)', summary: 'Permission-gated desktop, browser, Android phone, and paired remote PC control with live Web viewing, standardized v1 replays, and built-in grounding & safety evals.' },
      { file: 'coding/README.md', url: '/coding/', title: 'Coding Tools (:8084)', summary: 'Dedicated PR/diff, staged-draft, Code Index, and Test Milestone review UI.' },
      { file: 'concepts/memory-layer-for-other-harnesses.md', url: '/concepts/memory-layer-for-other-harnesses', title: 'Peer-Synced Recall & Local Search', summary: 'Local hybrid recall synced across machines over pinned mTLS or S3/R2.' },
      { file: 'mcp/README.md', url: '/mcp/', title: 'MCP Tools & Integration', summary: 'Model Context Protocol stdio and local HTTP server exposing Kompile tools to external agents.' },
      { file: 'cli/README.md', url: '/cli/', title: 'CLI & Slash Commands', summary: 'Kompile CLI reference and interactive slash commands.' }
    ]
  },
  {
    heading: 'Hybrid Reasoning, Reasoning Traces, Graphs & Spins (Krucible · Kronicle)',
    pages: [
      { file: 'getting-started/small-model-local-reasoning.md', url: '/getting-started/small-model-local-reasoning', title: 'End-to-End: Small Local Model + Knowledge Graph + Hybrid Reasoning', summary: 'Complete local pipeline pairing a small open-weight model via local-runtime with document/table crawling, .kgraph construction, hybrid reasoning, proof traces, and decision support.' },
      { file: 'concepts/hybrid-reasoning.md', url: '/concepts/hybrid-reasoning', title: 'Hybrid Reasoning', summary: 'Neuro-symbolic verification loop uniting deductive logic, OWL-RL ontologies, fuzzy types, PSL/HL-MRF, MEBN/Bayes, Subjective Logic fusion, QBAF dialectical adjudication, and quantitative models via MCP tools.' },
      { file: 'concepts/reasoning-traces.md', url: '/concepts/reasoning-traces', title: 'Reasoning Traces & Explainability', summary: 'Unified proof-tree model, 11 step kinds, PSL rule forces, QBAF rebuttals, deterministic gap analysis, W3C PROV lineage, and MCP inspection tools.' },
      { file: 'concepts/graphs-and-reasoning.md', url: '/concepts/graphs-and-reasoning', title: 'Knowledge Graphs & Grounded Reasoning', summary: 'Portable .kgraph containers, five-step golden path, ontologies & fuzzy types, deployment tiers, and 118-suite benchmark highlights.' },
      { file: 'concepts/ontologies-and-type-schemas.md', url: '/concepts/ontologies-and-type-schemas', title: 'Ontologies, Type Schemas & Fuzzy Types', summary: 'Declarative type schemas, OWL-RL axioms, crisp vs. graded fuzzy memberships, monotonic inheritance, and conformance audits.' },
      { file: 'concepts/running-evals.md', url: '/concepts/running-evals', title: 'Running Evaluations (kompile eval)', summary: 'How to run Kompile native evaluations across CLI (kompile eval), chat (/eval), MCP (builtin_eval / eval), and Web UI (/#/evals), how paired arms & scoring work, and full 11-family suite coverage.' },
      { file: 'concepts/graph-benchmarks.md', url: '/concepts/graph-benchmarks', title: 'Graph & Grounded RAG Benchmarks (118 Suites)', summary: 'Full 118-suite scoreboard (112 RAG/Graph/OfficeQA + 6 Memory), 11-domain findings, and mode-selection playbook.' },
      { file: 'getting-started/data-wrangling-and-logistics.md', url: '/getting-started/data-wrangling-and-logistics', title: 'Large-Scale Data Wrangling & Catalogs', summary: 'Organizing high-volume SKUs, parts, supplier spreadsheets, PDFs, invoices, and ERP exports.' },
      { file: 'krucible/index.md', url: '/krucible/', title: 'Krucible (Messy Catalogs & Ops Data)', summary: 'Plain-English analyst workbench for product catalogs, parts/SKUs, Excel, PDFs, and 11 read-only ERPs.' },
      { file: 'kronicle/index.md', url: '/kronicle/', title: 'Kronicle (Personal Brain & Knowledge Recorder)', summary: 'Local-first voice memos, notes, clippings, and emergent personal graphs.' },
      { file: 'local-models/README.md', url: '/local-models/', title: 'Local Models & local-runtime', summary: 'Zero-server local embeddings, OCR/VLM, and open-weight model serving.' },
      { file: 'local-models/webgpu-browser-runner.md', url: '/local-models/webgpu-browser-runner', title: 'Browser WebGPU Runner', summary: 'Client-side browser LLM execution via WASM + WebGPU, 3-layer DSP/Vulkan MLIR-to-SPIR-V compilation (direct-dequant Q4_K/Q6_K and mixed FP32xFP16 GEMV), OPFS caching, CLI/REST API, and diagnostics telemetry.' },
      { file: 'under-the-hood/README.md', url: '/under-the-hood/', title: 'Underneath the Hood: How the Engine Works', summary: 'Underlying infrastructure: local runtime architecture, DSP compilation & backends, MCP server architecture, embeddable AOT mobile harness, app persona boundaries, distributed crawls, and .kgraph portability.' },
      { file: 'concepts/mobile-embeddable-harness.md', url: '/concepts/mobile-embeddable-harness', title: 'Embeddable AOT Mobile Harness (Android & iOS)', summary: 'Embed Kompile ahead-of-time compiled native harness (Android .so and iOS XCFramework) in your own apps via the 14-function kmh_* C ABI and poll-based hostTools bridge.' }
    ]
  }
]

function stripFrontmatter(md) {
  const match = md.match(/^---\r?\n[\s\S]*?\r?\n---\r?\n?/)
  return match ? md.slice(match[0].length).trim() : md.trim()
}

fs.mkdirSync(publicDir, { recursive: true })

const llmsLines = [
  '# Kompile',
  '',
  '> Open-source (Apache-2.0), local-first harness to standardize operating AI agent fleets at scale across grounded knowledge work & research (knowledge graphs, ontologies, hybrid reasoning, reasoning traces), data collection & ingestion, coding & software delivery, and local model execution.',
  '',
  '## Machine-Readable Exports & Agent Files',
  '',
  `- [Full Documentation Export (llms-full.txt)](${baseUrl}/llms-full.txt): Single-file Markdown export of Kompile's core quickstarts, harness guides, hybrid reasoning, reasoning traces, graph benchmarks, and spin docs.`,
  `- [Agent Skill (SKILL.md)](${baseUrl}/SKILL.md): Concise operating contract for AI agents using Kompile.`,
  `- [MCP Manifest (.well-known/mcp.json)](${baseUrl}/.well-known/mcp.json): Machine-readable discovery manifest for Kompile's MCP server.`,
  `- [Krucible Docs (llms.txt)](https://krucible.getkompile.com/llms.txt): Dedicated messy-data & catalog decision workbench spin.`,
  ''
]

const fullParts = [
  '# Kompile — Full Documentation Export',
  '',
  `Source: ${baseUrl}/`,
  `Generated: ${new Date().toISOString().slice(0, 10)}`,
  ''
]

for (const section of curatedSections) {
  llmsLines.push(`## ${section.heading}`, '')
  for (const page of section.pages) {
    const absPath = path.join(docsRoot, page.file)
    if (!fs.existsSync(absPath)) continue
    llmsLines.push(`- [${page.title}](${baseUrl}${page.url}): ${page.summary}`)
    const raw = fs.readFileSync(absPath, 'utf8')
    const body = stripFrontmatter(raw)
    fullParts.push('---', '', `<!-- Source: ${baseUrl}${page.url} (${page.file}) -->`, '', body, '')
  }
  llmsLines.push('')
}

fs.writeFileSync(path.join(publicDir, 'llms.txt'), llmsLines.join('\n'), 'utf8')
fs.writeFileSync(path.join(publicDir, 'llms-full.txt'), fullParts.join('\n'), 'utf8')
console.log(`Generated Kompile llms.txt and llms-full.txt (${fullParts.join('\n').length} chars)`)

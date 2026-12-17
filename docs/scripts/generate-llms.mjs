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
const baseUrl = (process.env.DOCS_SITE_URL || 'https://getkompile.github.io/kompile').replace(/\/+$/, '')

const curatedSections = [
  {
    heading: 'Start Here & Ecosystem',
    pages: [
      { file: 'index.md', url: '/', title: 'Kompile Home', summary: 'Peer-synced, local-first workbench for coding agents (Claude Code, Codex, OpenCode, Hermes, local models).' },
      { file: 'getting-started/README.md', url: '/getting-started/', title: 'Quick Start', summary: 'Two-folder mental model (~/.kompile and <project>/.kompile), install, onboard, and first session in under 5 minutes.' },
      { file: 'getting-started/quickstarts.md', url: '/getting-started/quickstarts', title: 'Quickstarts by Audience', summary: 'Setup guides for Codex, Claude Code, Antigravity, Copilot, OpenCode, OpenRouter, Fireworks, Together, and Local Models.' },
      { file: 'getting-started/companion-modules.md', url: '/getting-started/companion-modules', title: 'Modular Companion Apps', summary: 'Install local-runtime, Coding Tools (:8084), Contextual Intelligence (:8083), Crawl Manager (:8082), and Model Staging (:8090).' },
      { file: 'concepts/why-kompile.md', url: '/concepts/why-kompile', title: 'Why Kompile (vs. Alternatives)', summary: 'Comparison against standalone CLIs, hosted memory SaaS, cloud factories, and IT MCP gateways.' },
      { file: 'changelog.md', url: '/changelog', title: 'Changelog', summary: 'Dated release notes and major platform/benchmark milestones.' }
    ]
  },
  {
    heading: 'Coding Workbench, Guardrails & Peers',
    pages: [
      { file: 'concepts/harness.md', url: '/concepts/harness', title: 'Harness Overview', summary: 'CLI, Web Harness (:8081), Enforcer, Judge, subagent budgets, and peer sync.' },
      { file: 'coding/README.md', url: '/coding/', title: 'Coding Tools (:8084)', summary: 'Dedicated PR/diff, staged-draft, Code Index, and Test Milestone review UI.' },
      { file: 'concepts/memory-layer-for-other-harnesses.md', url: '/concepts/memory-layer-for-other-harnesses', title: 'Peer-Synced Recall & Local Search', summary: 'Local hybrid recall synced across machines over pinned mTLS or S3/R2.' },
      { file: 'mcp/README.md', url: '/mcp/', title: 'MCP Tools & Integration', summary: 'Model Context Protocol stdio/HTTP server exposing Kompile tools to external coding agents.' },
      { file: 'cli/README.md', url: '/cli/', title: 'CLI & Slash Commands', summary: 'Kompile CLI reference and interactive slash commands.' },
      { file: 'server/rest-api.md', url: '/server/rest-api', title: 'REST API Reference', summary: 'HTTP endpoints across Chat, RAG, Graph, Crawl, and Model Staging surfaces.' }
    ]
  },
  {
    heading: 'Knowledge Graphs, Benchmarks & Spins (Krucible · Kronicle)',
    pages: [
      { file: 'concepts/graphs-and-reasoning.md', url: '/concepts/graphs-and-reasoning', title: 'Knowledge Graphs & Grounded Reasoning', summary: 'Unified .kgraph containers, OWL-RL & fuzzy types, Datalog/FOL/PSL/MEBN reasoning, and 37-suite benchmark highlights.' },
      { file: 'concepts/graph-benchmarks.md', url: '/concepts/graph-benchmarks', title: 'Graph & Grounded RAG Benchmarks (37 Suites)', summary: 'Full Claude Opus 37-benchmark scoreboard, controlled arms, workload matrix, and 7 live-validated architectural fixes.' },
      { file: 'getting-started/data-wrangling-and-logistics.md', url: '/getting-started/data-wrangling-and-logistics', title: 'Large-Scale Data Wrangling & Catalogs', summary: 'Organizing high-volume SKUs, parts, supplier spreadsheets, PDFs, invoices, and ERP exports.' },
      { file: 'krucible/index.md', url: '/krucible/', title: 'Krucible (Messy Catalogs & Ops Data)', summary: 'Plain-English analyst workbench for product catalogs, parts/SKUs, Excel, PDFs, and 11 read-only ERPs.' },
      { file: 'krucible/developers.md', url: '/krucible/developers', title: 'Krucible for Developers & Integrators', summary: 'Contextual Intelligence (:8083), .kgraph & MCP verification, and standalone GetKompile/Krucible spin architecture.' },
      { file: 'kronicle/index.md', url: '/kronicle/', title: 'Kronicle (Personal Brain & Knowledge Recorder)', summary: 'Local-first voice memos, notes, clippings, and emergent personal graphs.' },
      { file: 'local-models/README.md', url: '/local-models/', title: 'Local Models & local-runtime', summary: 'Zero-server local embeddings, OCR/VLM, and open-weight LLM serving.' }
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
  '> Open-source (Apache-2.0), local-first workbench for coding agents and grounded knowledge-graph reasoning. Connects to Claude Code, Codex, OpenCode, Hermes, Cursor, and local models via CLI, Web Harness (:8081), MCP, and ACP v1.',
  '',
  '## Machine-Readable Exports & Agent Files',
  '',
  `- [Full Documentation Export (llms-full.txt)](${baseUrl}/llms-full.txt): Single-file Markdown export of Kompile's core quickstarts, harness guides, graph benchmarks, and spin docs.`,
  `- [Agent Skill (SKILL.md)](${baseUrl}/SKILL.md): Concise operating contract for AI agents using Kompile.`,
  `- [OpenAPI 3.1 Specification (openapi.json)](${baseUrl}/openapi.json): Machine-readable spec for Kompile's core localhost/server REST endpoints.`,
  `- [Krucible Docs (llms.txt)](https://getkompile.github.io/Krucible/llms.txt): Dedicated messy-data & catalog decision workbench spin.`,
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

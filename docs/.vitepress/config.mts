import { defineConfig } from 'vitepress'

const base = process.env.DOCS_BASE || '/kompile/'

export default defineConfig({
  lang: 'en-US',
  title: 'Kompile',
  description:
    'The Enterprise Context Layer for AI That Reasons — native CLI harness, local knowledge graphs, RAG, and model serving.',
  base,
  cleanUrls: true,
  lastUpdated: true,
  ignoreDeadLinks: true,

  rewrites: {
    ':dir/README.md': ':dir/index.md',
    ':dir/:sub/README.md': ':dir/:sub/index.md'
  },

  srcExclude: [
    'README.md',
    'SUMMARY.md',
    'ARCHITECTURE.md',
    'dev-journal.md',
    '*-handoff*.md',
    '*-audit.md',
    '*-findings.md',
    'erp-*.md',
    'cli-incidents.md',
    'claude-transcripts.md',
    'plans/**',
    'design/**',
    'mcp-token-metrics/**',
    'visualizations/**',
    'architecture/!(README|app-persona-boundary|release-distribution-unification|distributed-crawl-cluster|distributed-crawl-hardening|kompile-local-sdk|kgraph-portability|cli-extensions|curated-spin-distributions).md',
    'node_modules/**'
  ],

  head: [
    ['link', { rel: 'icon', type: 'image/svg+xml', href: `${base}favicon.svg` }],
    ['link', { rel: 'preconnect', href: 'https://fonts.googleapis.com' }],
    ['link', { rel: 'preconnect', href: 'https://fonts.gstatic.com', crossorigin: '' }],
    [
      'link',
      {
        rel: 'stylesheet',
        href: 'https://fonts.googleapis.com/css2?family=Inter:wght@100..900&family=Lexend:wght@400;500;600;700&display=swap'
      }
    ]
  ],

  themeConfig: {
    logo: {
      light: '/images/logo/kompile-logo-blue.svg',
      dark: '/images/logo/kompile-logo-white.svg',
      alt: 'Kompile'
    },
    siteTitle: 'Kompile',

    search: {
      provider: 'local'
    },

    nav: [
      { text: 'Install', link: '/getting-started/installation' },
      { text: 'Quickstarts', link: '/getting-started/quickstarts' },
      { text: 'Deep Dive', link: '/concepts/opinionated-harness' },
      { text: 'Coding Tools', link: '/coding/' },
      { text: 'Slash Commands', link: '/cli/slash-commands' },
      { text: 'Workflows', link: '/cli/workflows' },
      { text: 'MCP Tools', link: '/mcp/tools' },
      { text: 'Extensions', link: '/cli/extensions' },
      { text: 'Configuration', link: '/configuration/' },
      {
        text: 'Releases',
        link: 'https://github.com/GetKompile/kompile/releases'
      }
    ],

    sidebar: [
      {
        text: 'Getting Started',
        collapsed: false,
        items: [
          { text: 'Quick Start', link: '/getting-started/' },
          { text: 'How a Session Works', link: '/getting-started/how-it-works' },
          { text: 'Standard Daily Workflow', link: '/getting-started/daily-workflow' },
          { text: 'CLI vs. Web Harness', link: '/getting-started/cli-vs-web' },
          { text: 'Starting & Remote Sign-In Walkthroughs', link: '/getting-started/agent-walkthroughs' },
          { text: 'Connecting Peers & Remote Storage', link: '/getting-started/peer-walkthroughs' },
          { text: 'Building a Kompile Spin', link: '/getting-started/spin-walkthrough' },
          { text: 'Building & Managing Extensions', link: '/getting-started/extension-walkthrough' },
          { text: 'Customizing the Harness With an Agent', link: '/getting-started/customize-harness-with-agent' },
          { text: 'Installation & Updates', link: '/getting-started/installation' },
          { text: 'Projects', link: '/getting-started/projects' }
        ]
      },
      {
        text: 'Quickstarts by Audience',
        collapsed: false,
        items: [
          { text: 'Choose Your Setup', link: '/getting-started/quickstarts' },
          { text: 'Codex Users', link: '/getting-started/codex' },
          { text: 'Claude Users', link: '/getting-started/claude' },
          { text: 'Antigravity (agy) Users', link: '/getting-started/antigravity' },
          { text: 'GitHub Copilot', link: '/getting-started/github-copilot' },
          { text: 'OpenCode', link: '/getting-started/opencode' },
          { text: 'OpenRouter', link: '/getting-started/openrouter' },
          { text: 'Fireworks AI', link: '/getting-started/fireworks' },
          { text: 'Together AI', link: '/getting-started/together' },
          { text: 'Local Models (local-runtime)', link: '/local-models/' }
        ]
      },
      {
        text: 'Harness Deep Dive',
        collapsed: false,
        items: [
          { text: 'Why Kompile Is Opinionated', link: '/concepts/opinionated-harness' },
          { text: 'CLI Harness (TUI & Config)', link: '/concepts/cli-harness' },
          { text: 'How the Chat REPL Works', link: '/concepts/chat-repl' },
          { text: 'Web Harness', link: '/concepts/web-harness' },
          { text: 'ACP v1 (Server & Client)', link: '/concepts/acp' },
          { text: 'Installable Client Harnesses', link: '/concepts/installable-harnesses' },
          { text: 'Embeddable Mobile Harness (C ABI)', link: '/concepts/mobile-embeddable-harness' },
          { text: 'Import & Resume', link: '/concepts/import-and-resume' },
          { text: 'Peers & Sources', link: '/concepts/peers-and-sources' },
          { text: 'Edit Coordinator & Message Bus', link: '/concepts/edit-coordinator-message-bus' },
          { text: 'Monitors & Reactive Wake-Ups', link: '/concepts/monitors' },
          { text: 'Persistent Memory', link: '/concepts/memory' },
          { text: 'Graphs & Grounded Reasoning', link: '/concepts/graphs-and-reasoning' },
          { text: 'The Enforcer', link: '/concepts/enforcer' },
          { text: 'The Judge', link: '/concepts/judge' },
          { text: 'Reminders', link: '/concepts/reminders' },
          { text: 'Subagents', link: '/concepts/subagents' },
          { text: 'Agent Skill (SKILL.md)', link: '/concepts/agent-skill' },
          { text: 'Skills & Skill Manager', link: '/concepts/skill-manager' },
          { text: 'Auditing & Provenance', link: '/concepts/auditing' },
          { text: 'Security & Permissions', link: '/concepts/security-and-permissions' },
          { text: 'Cost & Quota Estimation', link: '/concepts/cost-estimation' }
        ]
      },
      {
        text: 'Coding Tools',
        collapsed: false,
        items: [
          { text: 'Coding Tools Overview', link: '/coding/' },
          { text: 'Languages & Required Tools', link: '/coding/languages' },
          { text: 'LSP & Edit Verification Gate', link: '/coding/lsp' },
          { text: 'Local Code Index & Code Graph', link: '/coding/code-index' },
          { text: 'File Context, Notes & Activity', link: '/coding/file-context' },
          { text: 'Draft Workflow (draft)', link: '/coding/draft-workflow' },
          { text: 'Test Milestones', link: '/coding/test-milestones' }
        ]
      },
      {
        text: 'CLI, Slash Commands & Workflows',
        collapsed: false,
        items: [
          { text: 'CLI Overview', link: '/cli/' },
          { text: 'Slash Commands (/)', link: '/cli/slash-commands' },
          { text: 'Interactive Workflows', link: '/cli/workflows' },
          { text: 'Extensions & Plugins', link: '/cli/extensions' },
          { text: 'Chat & Harness', link: '/cli/chat' },
          { text: 'Policy Enforcer', link: '/cli/enforcer' },
          { text: 'Policy Audits (/policy-enforce)', link: '/cli/policy-enforce' },
          { text: 'Hooks (/hooks)', link: '/cli/hooks' },
          { text: 'Resource Policies (/resources)', link: '/resource-policies' },
          { text: 'Authentication', link: '/cli/auth' },
          { text: 'Spins', link: '/cli/spins' },
          { text: 'Peer Sync', link: '/cli-peer-sync' },
          { text: 'Document Ingestion', link: '/cli/ingestion' },
          { text: 'Model Management', link: '/cli/models' },
          { text: 'App Commands', link: '/cli/app-commands' },
          { text: 'Build Applications', link: '/cli/build-app' },
          { text: 'Graph Commands', link: '/cli/graph-commands' },
          { text: 'Knowledge Commands', link: '/cli/knowledge' },
          { text: 'Pipelines', link: '/cli/pipelines' },
          { text: 'Sessions', link: '/cli/sessions' },
          { text: 'Component Management', link: '/cli/manage' },
          { text: 'SDK Commands', link: '/cli/sdk' },
          { text: 'Cloud Commands', link: '/cli/cloud' }
        ]
      },
      {
        text: 'MCP Tools & Configuration',
        collapsed: false,
        items: [
          { text: 'MCP Integration', link: '/mcp/' },
          { text: 'How the MCP Server Works', link: '/mcp/server-architecture' },
          { text: 'MCP Tool Reference', link: '/mcp/tools' },
          { text: 'Custom MCP Servers', link: '/mcp/custom-servers' },
          { text: 'Configuration Reference', link: '/configuration/' }
        ]
      },
      {
        text: 'Core Concepts',
        collapsed: true,
        items: [
          { text: 'Overview', link: '/concepts/' },
          { text: 'Crawl Jobs', link: '/concepts/crawl-jobs' },
          { text: 'Ingestion Pipeline', link: '/concepts/ingestion-pipeline' },
          { text: 'Knowledge Graphs', link: '/concepts/knowledge-graphs' },
          { text: 'Fact Sheets', link: '/concepts/fact-sheets' },
          { text: 'Portable Knowledge Bases', link: '/concepts/portable-knowledge-bases' },
          { text: 'Information Retrieval', link: '/concepts/information-retrieval' },
          { text: 'Agents', link: '/concepts/agents' },
          { text: 'Skills & Templates', link: '/concepts/skills-and-templates' },
          { text: 'Code Projects', link: '/concepts/code-projects' },
          { text: 'Guardrails & Evaluation', link: '/concepts/guardrails-and-evaluation' }
        ]
      },
      {
        text: 'Local Models, Server & Staging',
        collapsed: false,
        items: [
          { text: 'Local Models & local-runtime', link: '/local-models/' },
          { text: 'How the Local Runtime Works', link: '/local-models/runtime-architecture' },
          { text: 'Embeddings, Serving & Pipelines', link: '/local-models/workloads' },
          { text: 'Model Staging', link: '/model-staging/' },
          { text: 'Kompile Server', link: '/server/' },
          { text: 'Web UI', link: '/server/web-ui' },
          { text: 'REST API', link: '/server/rest-api' }
        ]
      },
      {
        text: 'Architecture & Development',
        collapsed: true,
        items: [
          { text: 'Architecture Overview', link: '/architecture/' },
          { text: 'App Persona Boundary', link: '/architecture/app-persona-boundary' },
          { text: 'CLI Extension Composition', link: '/architecture/cli-extensions' },
          { text: 'Release Distributions', link: '/architecture/release-distribution-unification' },
          { text: 'Distributed Crawl Cluster', link: '/architecture/distributed-crawl-cluster' },
          { text: 'Distributed Crawl Hardening', link: '/architecture/distributed-crawl-hardening' },
          { text: 'Development Guide', link: '/development/' },
          { text: 'Build Your Own Dist', link: '/development/build-your-own-dist' },
          { text: 'kompile-cli', link: '/development/kompile-cli/' },
          { text: 'kompile-app', link: '/development/kompile-app/' },
          { text: 'kompile-pipelines', link: '/development/kompile-pipelines/' },
          { text: 'Anserini', link: '/development/anserini/' },
          { text: 'tokenizers-rust', link: '/development/tokenizers-rust/' },
          { text: 'Model Importers', link: '/development/model-importers/' }
        ]
      }
    ],

    socialLinks: [
      { icon: 'github', link: 'https://github.com/GetKompile/kompile' }
    ],

    editLink: {
      pattern: 'https://github.com/GetKompile/kompile/edit/main/docs/:path',
      text: 'Edit this page on GitHub'
    },

    footer: {
      message: 'Released under the Apache-2.0 License.',
      copyright: 'Copyright © 2025–2026 Kompile Inc.'
    }
  }
})

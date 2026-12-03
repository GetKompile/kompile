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
      { text: 'Getting Started', link: '/getting-started/' },
      { text: 'Concepts', link: '/concepts/' },
      { text: 'CLI', link: '/cli/' },
      { text: 'Server & MCP', link: '/server/' },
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
          { text: 'Installation & Updates', link: '/getting-started/installation' },
          { text: 'Projects', link: '/getting-started/projects' }
        ]
      },
      {
        text: 'Core Concepts',
        collapsed: false,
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
        text: 'CLI Reference',
        collapsed: false,
        items: [
          { text: 'CLI Overview', link: '/cli/' },
          { text: 'Chat & Harness', link: '/cli/chat' },
          { text: 'Document Ingestion', link: '/cli/ingestion' },
          { text: 'Model Management', link: '/cli/models' },
          { text: 'App Commands', link: '/cli/app-commands' },
          { text: 'Build Applications', link: '/cli/build-app' },
          { text: 'Graph Commands', link: '/cli/graph-commands' },
          { text: 'Knowledge Commands', link: '/cli/knowledge' },
          { text: 'Pipelines', link: '/cli/pipelines' },
          { text: 'Sessions', link: '/cli/sessions' },
          { text: 'Authentication', link: '/cli/auth' },
          { text: 'Policy Enforcer', link: '/cli/enforcer' },
          { text: 'Policy Enforcement Rules', link: '/cli/policy-enforce' },
          { text: 'Hooks', link: '/cli/hooks' },
          { text: 'Spins', link: '/cli/spins' },
          { text: 'Peer Sync', link: '/cli-peer-sync' },
          { text: 'Resource Policies', link: '/resource-policies' },
          { text: 'Component Management', link: '/cli/manage' },
          { text: 'SDK Commands', link: '/cli/sdk' },
          { text: 'Cloud Commands', link: '/cli/cloud' }
        ]
      },
      {
        text: 'Server, Models & MCP',
        collapsed: true,
        items: [
          { text: 'Kompile Server', link: '/server/' },
          { text: 'Web UI', link: '/server/web-ui' },
          { text: 'REST API', link: '/server/rest-api' },
          { text: 'Model Staging', link: '/model-staging/' },
          { text: 'MCP Integration', link: '/mcp/' },
          { text: 'Custom MCP Servers', link: '/mcp/custom-servers' },
          { text: 'Configuration', link: '/configuration/' }
        ]
      },
      {
        text: 'Architecture & Development',
        collapsed: true,
        items: [
          { text: 'Architecture Overview', link: '/architecture/' },
          { text: 'App Persona Boundary', link: '/architecture/app-persona-boundary' },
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

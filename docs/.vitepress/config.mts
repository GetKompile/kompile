import { defineConfig } from 'vitepress'
import { mcpToolLinksPlugin } from './mcpToolLinks'
import { emitRawMarkdownPages, markdownAlternateUrl } from './agentReadiness'

const base = process.env.DOCS_BASE || '/'
const siteOrigin = (process.env.DOCS_SITE_ORIGIN || 'https://docs.getkompile.com').replace(/\/+$/, '')
const siteUrl = `${siteOrigin}${base}`

export default defineConfig({
  lang: 'en-US',
  title: 'Kompile',
  description:
    'Standardize how you operate AI agent fleets at scale. One local-first harness for grounded knowledge work & research (graphs, ontologies, hybrid reasoning), data collection, coding, and local model execution.',
  base,
  cleanUrls: true,
  lastUpdated: true,
  ignoreDeadLinks: [/^\/SKILL$/],

  sitemap: {
    hostname: siteUrl
  },

  transformHead({ pageData }) {
    const rel = pageData.relativePath
      .replace(/(^|\/)index\.md$/, '$1')
      .replace(/\.md$/, '')
    const canonical = `${siteUrl}${rel}`
    const mdAlternate = markdownAlternateUrl(siteUrl, pageData.relativePath)
    const title = pageData.title
      ? pageData.title.includes('Kompile') || pageData.title.includes('Krucible') || pageData.title.includes('Kronicle')
        ? pageData.title
        : `${pageData.title} | Kompile`
      : 'Kompile | Standardize How You Operate AI Agent Fleets at Scale'
    const description =
      pageData.description ||
      'One local-first harness to govern and run frontier and local agents across grounded knowledge work & research, data collection, coding, and local model execution.'
    return [
      ['link', { rel: 'canonical', href: canonical }],
      ['link', { rel: 'alternate', type: 'text/markdown', href: mdAlternate }],
      ['meta', { name: 'kompile:docs-version', content: '0.1.0-rc.3' }],
      ['meta', { property: 'og:site_name', content: 'Kompile' }],
      ['meta', { property: 'og:type', content: rel === '' ? 'website' : 'article' }],
      ['meta', { property: 'og:title', content: title }],
      ['meta', { property: 'og:description', content: description }],
      ['meta', { property: 'og:url', content: canonical }],
      ['meta', { name: 'twitter:card', content: 'summary' }],
      ['meta', { name: 'twitter:title', content: title }],
      ['meta', { name: 'twitter:description', content: description }]
    ]
  },

  buildEnd(siteConfig) {
    emitRawMarkdownPages(siteConfig)
  },

  markdown: {
    config(md) {
      mcpToolLinksPlugin(md)
    }
  },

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
    'architecture/!(README|app-interop-framework|app-persona-boundary|release-distribution-unification|distributed-crawl-cluster|distributed-crawl-hardening|kgraph-portability|cli-extensions|curated-spin-distributions).md',
    // Library Development (separate site in docs-library/)
    'sdk/**',
    'development/**',
    'krucible/developers.md',
    'kronicle/developers.md',
    'concepts/custom-harness-integration.md',
    'getting-started/extension-walkthrough.md',
    'cli/sdk.md',
    'cli/build-app.md',
    'server/rest-api.md',
    'public/**',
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
    ],
    [
      'script',
      { type: 'application/ld+json' },
      JSON.stringify({
        '@context': 'https://schema.org',
        '@graph': [
          {
            '@type': 'Organization',
            name: 'Kompile',
            alternateName: 'GetKompile',
            url: siteUrl,
            sameAs: [
              'https://github.com/GetKompile/kompile',
              'https://discord.gg/wjbxqVZFdF',
              'https://www.linkedin.com/company/getkompile/',
              'https://getkompile.substack.com/',
              'https://medium.com/kompile'
            ]
          },
          {
            '@type': 'SoftwareApplication',
            name: 'Kompile',
            applicationCategory: 'ProductivityApplication',
            operatingSystem: 'Linux, macOS, Windows',
            license: 'https://www.apache.org/licenses/LICENSE-2.0',
            url: siteUrl,
            downloadUrl: 'https://github.com/GetKompile/kompile/releases',
            description:
              'Standardize how you operate AI agent fleets at scale. One local-first harness for grounded knowledge work & research (graphs, ontologies, hybrid reasoning), data collection, coding, and local model execution.',
            offers: {
              '@type': 'Offer',
              price: '0',
              priceCurrency: 'USD'
            }
          }
        ]
      })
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
      { text: 'Home', link: '/' },
      { text: 'Start Here', link: '/getting-started/' },
      { text: 'Quickstarts', link: '/getting-started/quickstarts' },
      { text: 'Harness', link: '/concepts/harness' },
      {
        text: 'Reasoning',
        items: [
          { text: 'Small Model + Graph Decision Support', link: '/getting-started/small-model-local-reasoning' },
          { text: 'Hybrid Reasoning', link: '/concepts/hybrid-reasoning' },
          { text: 'Reasoning Traces & Explainability', link: '/concepts/reasoning-traces' },
          { text: 'Knowledge Graphs & Grounded Reasoning', link: '/concepts/graphs-and-reasoning' },
          { text: 'Ontologies, Type Schemas & Fuzzy Types', link: '/concepts/ontologies-and-type-schemas' },
          { text: 'Running Evaluations (kompile eval)', link: '/concepts/running-evals' },
          { text: 'Graph & RAG Benchmarks (118 Suites)', link: '/concepts/graph-benchmarks' }
        ]
      },
      { text: 'Coding Tools', link: '/coding/' },
      { text: 'Krucible', link: '/krucible/' },
      { text: 'Kronicle', link: '/kronicle/' },
      {
        text: 'Reference',
        items: [
          { text: 'Walkthroughs', link: '/getting-started/walkthroughs' },
          { text: 'CLI & Slash Commands', link: '/cli/' },
          { text: 'Interactive Workflows', link: '/cli/workflows' },
          { text: 'MCP Tools & Integration', link: '/mcp/' },
          { text: 'Configuration Reference', link: '/configuration/' },
          { text: 'Local Models & Companion Apps', link: '/local-models/' },
          { text: 'Platform & Knowledge Concepts', link: '/concepts/' },
          { text: 'Underneath the Hood: How the Engine Works', link: '/under-the-hood/' },
          { text: 'Changelog', link: '/changelog' }
        ]
      },
      {
        text: 'Blog',
        link: 'https://getkompile.substack.com/'
      },
      {
        text: 'Releases',
        link: 'https://github.com/GetKompile/kompile/releases'
      }
    ],

    sidebar: [
      {
        text: 'Start Here',
        collapsed: false,
        items: [
          { text: '← Home', link: '/' },
          { text: 'Quick Start', link: '/getting-started/' },
          { text: 'Gradual Onboarding (Chat → Kourier → Graphs)', link: '/getting-started/gradual-onboarding' },
          { text: 'Multiplayer (Shared Context & Peer Dispatch)', link: '/concepts/multiplayer' },
          { text: 'Peer-Synced Recall & Search', link: '/concepts/memory-layer-for-other-harnesses' },
          { text: 'Small Model + Graph Decision Support', link: '/getting-started/small-model-local-reasoning' },
          { text: 'Hybrid Reasoning', link: '/concepts/hybrid-reasoning' },
          { text: 'Reasoning Traces & Explainability', link: '/concepts/reasoning-traces' },
          { text: '24/7 Software Factories', link: '/getting-started/software-factories' },
          { text: 'Krucible (Messy Catalogs & Ops Data)', link: '/krucible/' },
          { text: 'Kronicle (Personal Brain & Recording)', link: '/kronicle/' },
          { text: 'Data Wrangling & Messy Catalogs', link: '/getting-started/data-wrangling-and-logistics' },
          { text: 'SKUs, Logistics & Type Hierarchies', link: '/getting-started/sku-catalog-type-hierarchies' },
          { text: 'Worked Examples & Test Cases', link: '/getting-started/worked-examples' },
          { text: 'Installation & Updates', link: '/getting-started/installation' },
          { text: 'Desktop Apps (Tauri v2 & Chromium)', link: '/getting-started/desktop-apps' },
          { text: 'Docker, GPU Compose & Mobile Harnesses', link: '/getting-started/docker' },
          { text: 'Manual Install (No Script)', link: '/getting-started/manual-install' },
          { text: 'Modular Companion Apps', link: '/getting-started/companion-modules' },
          { text: 'How a Session Works', link: '/getting-started/how-it-works' },
          { text: 'CLI vs. Web Harness', link: '/getting-started/cli-vs-web' },
          { text: 'Standard Daily Workflow', link: '/getting-started/daily-workflow' },
          { text: 'Projects', link: '/getting-started/projects' },
          { text: 'Anatomy of a .kompile Folder', link: '/concepts/anatomy-of-a-kompile-folder' },
          { text: 'Why Kompile (vs. Alternatives)', link: '/concepts/why-kompile' }
        ]
      },
      {
        text: 'Quickstarts by Audience',
        collapsed: true,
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
        text: 'Hands-On Walkthroughs',
        collapsed: false,
        items: [
          { text: 'Walkthroughs Overview', link: '/getting-started/walkthroughs' },
          { text: 'Small Model + Graph Decision Support', link: '/getting-started/small-model-local-reasoning' },
          { text: 'Starting & Remote Sign-In', link: '/getting-started/agent-walkthroughs' },
          { text: 'Customizing the Harness With an Agent', link: '/getting-started/customize-harness-with-agent' },
          { text: 'Hands-On Guide to Subagents', link: '/getting-started/subagent-walkthrough' },
          { text: 'Connecting Channels (Slack, Telegram, Discord, WhatsApp, Email)', link: '/getting-started/channel-walkthroughs' },
          { text: 'Building Support Bots With Channels', link: '/getting-started/support-bot-tutorials' },
          { text: 'Connecting Integrations (Google, Notion, Obsidian, ERP)', link: '/getting-started/integrations-walkthrough' },
          { text: 'Connecting Peers & Remote Storage', link: '/getting-started/peer-walkthroughs' },
          { text: 'Flat Markdown vs. Harness Memory Stack', link: '/getting-started/markdown-memory-to-harness-walkthrough' },
          { text: 'Hermes Agent Memory Layer', link: '/getting-started/hermes-memory-layer' },
          { text: 'Crawling PDFs & Knowledge Graphs', link: '/getting-started/pdf-crawl-graph-walkthrough' },
          { text: 'Packaging a Kompile Spin', link: '/getting-started/spin-walkthrough' },
          {
            text: 'Companion Modules',
            collapsed: false,
            items: [
              { text: 'Contextual Intelligence (:8083)', link: '/getting-started/contextual-intelligence-walkthrough' },
              { text: 'Crawl Manager (:8082)', link: '/getting-started/crawl-manager-walkthrough' },
              { text: 'Local Runtime (local-runtime)', link: '/getting-started/local-runtime-walkthrough' },
              { text: 'Model Staging (:8090)', link: '/getting-started/model-staging-walkthrough' },
              { text: 'Pipeline Serving', link: '/getting-started/pipeline-serving-walkthrough' }
            ]
          }
        ]
      },
      {
        text: 'Harness Deep Dive',
        collapsed: true,
        items: [
          { text: 'Harness Overview', link: '/concepts/harness' },
          {
            text: 'Surfaces & Clients',
            collapsed: false,
            items: [
              { text: 'Why Kompile Is Opinionated', link: '/concepts/opinionated-harness' },
              { text: 'CLI Harness (TUI & Config)', link: '/concepts/cli-harness' },
              { text: 'How the Chat REPL Works', link: '/concepts/chat-repl' },
              { text: 'Web Harness', link: '/concepts/web-harness' },
              { text: 'Desktop Apps (Tauri v2 & Chromium)', link: '/getting-started/desktop-apps' },
              { text: 'Computer Use (Desktop, Browser & Phone)', link: '/concepts/computer-use' },
              { text: 'Channels (Messaging Surfaces)', link: '/concepts/channels' },
              { text: 'ACP v1 (Agent Client Protocol)', link: '/concepts/acp' },
              { text: 'Installable Client Harnesses', link: '/concepts/installable-harnesses' }
            ]
          },
          {
            text: 'Guardrails & Supervision',
            collapsed: false,
            items: [
              { text: 'Permission Model', link: '/concepts/permission-model' },
              { text: 'The Enforcer', link: '/concepts/enforcer' },
              { text: 'The Judge', link: '/concepts/judge' },
              { text: 'Reminders', link: '/concepts/reminders' },
              { text: 'Security & Isolation', link: '/concepts/security-and-permissions' },
              { text: 'Running Evaluations (kompile eval)', link: '/concepts/running-evals' },
              { text: 'Auditing & Provenance', link: '/concepts/auditing' }
            ]
          },
          {
            text: 'Delegation, Monitors & Sync',
            collapsed: false,
            items: [
              { text: 'Subagents', link: '/concepts/subagents' },
              { text: 'Edit Coordinator & Message Bus', link: '/concepts/edit-coordinator-message-bus' },
              { text: 'Monitors & Reactive Wake-Ups', link: '/concepts/monitors' },
              { text: 'Multiplayer (Shared Context & Peer Dispatch)', link: '/concepts/multiplayer' },
              { text: 'Peers & Sources', link: '/concepts/peers-and-sources' },
              { text: 'Integrations (Workspace, Obsidian & ERP)', link: '/concepts/integrations' },
              { text: 'Import, Resume & Vendor Switching', link: '/concepts/import-and-resume' }
            ]
          },
          {
            text: 'Memory, Context, Reasoning & Cost',
            collapsed: false,
            items: [
              { text: 'Persistent Memory', link: '/concepts/memory' },
              { text: 'Peer-Synced Recall & Local Search', link: '/concepts/memory-layer-for-other-harnesses' },
              { text: 'Memory Benchmarks (LongMemEval, LoCoMo, BEAM)', link: '/concepts/memory-benchmarks' },
              { text: 'Context Compaction (/compact)', link: '/concepts/compaction' },
              { text: 'Disk Space & GC (/gc)', link: '/concepts/gc-and-storage' },
              { text: 'Hybrid Reasoning', link: '/concepts/hybrid-reasoning' },
              { text: 'Reasoning Traces & Explainability', link: '/concepts/reasoning-traces' },
              { text: 'Graphs & Grounded Reasoning', link: '/concepts/graphs-and-reasoning' },
              { text: 'Running Evaluations (kompile eval)', link: '/concepts/running-evals' },
              { text: 'Graph & RAG Benchmarks (118 Suites)', link: '/concepts/graph-benchmarks' },
              { text: 'Ontologies, Type Schemas & Fuzzy Types', link: '/concepts/ontologies-and-type-schemas' },
              { text: 'Ontology Governance & Interchange', link: '/concepts/ontology-governance-and-interchange' },
              { text: 'Agent Skill (SKILL.md)', link: '/concepts/agent-skill' },
              { text: 'Skills & Skill Manager', link: '/concepts/skill-manager' },
              { text: 'Cost & Quota Estimation', link: '/concepts/cost-estimation' }
            ]
          }
        ]
      },
      {
        text: 'Coding Tools',
        collapsed: true,
        items: [
          { text: 'Coding Tools Overview', link: '/coding/' },
          {
            text: 'Code Understanding & Navigation',
            collapsed: false,
            items: [
              { text: 'Languages & Required Tools', link: '/coding/languages' },
              { text: 'Local Code Index & Code Graph', link: '/coding/code-index' },
              { text: 'File Context, Notes & Activity', link: '/coding/file-context' },
              { text: 'LSP & Edit Verification Gate', link: '/coding/lsp' }
            ]
          },
          {
            text: 'Change Tracking & Verification',
            collapsed: false,
            items: [
              { text: 'Draft Workflow (draft)', link: '/coding/draft-workflow' },
              { text: 'Diff Index (diff_index)', link: '/coding/diff-index' },
              { text: 'Test Milestones', link: '/coding/test-milestones' }
            ]
          }
        ]
      },
      {
        text: 'CLI, Slash Commands & Workflows',
        collapsed: true,
        items: [
          { text: 'CLI Overview', link: '/cli/' },
          {
            text: 'Chat, Wizards & Auth',
            collapsed: false,
            items: [
              { text: 'Slash Commands (/)', link: '/cli/slash-commands' },
              { text: 'Interactive Workflows', link: '/cli/workflows' },
              { text: 'Chat & Harness', link: '/cli/chat' },
              { text: 'Headless & Streaming (exec)', link: '/cli/streaming-and-headless' },
              { text: 'Authentication', link: '/cli/auth' }
            ]
          },
          {
            text: 'Guardrails, Hooks & Resources',
            collapsed: false,
            items: [
              { text: 'Policy Enforcer', link: '/cli/enforcer' },
              { text: 'Policy Audits (/policy-enforce)', link: '/cli/policy-enforce' },
              { text: 'Hooks (/hooks)', link: '/cli/hooks' },
              { text: 'Resource Policies (/resources)', link: '/resource-policies' }
            ]
          },
          {
            text: 'Extensions, Spins & Peer Sync',
            collapsed: false,
            items: [
              { text: 'Managing Extensions', link: '/cli/extensions' },
              { text: 'Spins', link: '/cli/spins' },
              { text: 'Peer Sync', link: '/cli-peer-sync' }
            ]
          },
          {
            text: 'Data, Models & Workspace Commands',
            collapsed: true,
            items: [
              { text: 'Document Ingestion', link: '/cli/ingestion' },
              { text: 'Model Management', link: '/cli/models' },
              { text: 'Graph Commands', link: '/cli/graph-commands' },
              { text: 'Knowledge Commands', link: '/cli/knowledge' },
              { text: 'Pipelines', link: '/cli/pipelines' },
              { text: 'App Commands', link: '/cli/app-commands' },
              { text: 'Sessions', link: '/cli/sessions' },
              { text: 'Component Management', link: '/cli/manage' },
              { text: 'Cloud Commands', link: '/cli/cloud' }
            ]
          }
        ]
      },
      {
        text: 'MCP Tools & Configuration',
        collapsed: true,
        items: [
          { text: 'MCP Integration', link: '/mcp/' },
          { text: 'MCP Tool Reference', link: '/mcp/tools' },
          { text: 'Custom MCP Servers', link: '/mcp/custom-servers' },
          { text: 'Configuration Reference', link: '/configuration/' }
        ]
      },
      {
        text: 'Local Models, Apps & Staging',
        collapsed: true,
        items: [
          { text: 'Local Models & local-runtime', link: '/local-models/' },
          { text: 'Embeddings, Serving & Pipelines', link: '/local-models/workloads' },
          { text: 'Browser WebGPU Runner', link: '/local-models/webgpu-browser-runner' },
          { text: 'Import, Optimization, Fine-Tuning & Abliteration', link: '/local-models/model-engineering' },
          { text: 'Model Staging', link: '/model-staging/' },
          { text: 'Kompile Companion Apps', link: '/server/' },
          { text: 'Web UI', link: '/server/web-ui' }
        ]
      },
      {
        text: 'Platform & Knowledge Concepts',
        collapsed: true,
        items: [
          { text: 'Platform Concepts Overview', link: '/concepts/' },
          { text: 'Hybrid Reasoning', link: '/concepts/hybrid-reasoning' },
          { text: 'Reasoning Traces & Explainability', link: '/concepts/reasoning-traces' },
          { text: 'Knowledge Graphs & Grounded Reasoning', link: '/concepts/graphs-and-reasoning' },
          { text: 'Knowledge Graphs: Extraction & Named Graphs', link: '/concepts/knowledge-graphs' },
          { text: 'Ontologies, Type Schemas & Fuzzy Types', link: '/concepts/ontologies-and-type-schemas' },
          { text: 'Ontology Governance & Interchange', link: '/concepts/ontology-governance-and-interchange' },
          { text: 'Crawl Jobs', link: '/concepts/crawl-jobs' },
          { text: 'Ingestion Pipeline', link: '/concepts/ingestion-pipeline' },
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
        text: 'Underneath the Hood: How the Engine Works',
        collapsed: true,
        items: [
          { text: 'Engine Overview', link: '/under-the-hood/' },
          {
            text: 'Runtime, Compiler & MCP Engine',
            collapsed: false,
            items: [
              { text: 'How the Local Runtime Works', link: '/local-models/runtime-architecture' },
              { text: 'Compilation & Backends by OS (DSP)', link: '/local-models/dsp-compilation' },
              { text: 'How the MCP Server Works', link: '/mcp/server-architecture' },
              { text: 'Embeddable AOT Mobile Harness (Android & iOS)', link: '/concepts/mobile-embeddable-harness' }
            ]
          },
          {
            text: 'System & Distributed Infrastructure',
            collapsed: false,
            items: [
              { text: 'System Architecture Overview', link: '/architecture/' },
              { text: 'App Interop Framework', link: '/architecture/app-interop-framework' },
              { text: 'App Persona Boundary', link: '/architecture/app-persona-boundary' },
              { text: 'CLI Extension Composition', link: '/architecture/cli-extensions' },
              { text: 'Distributed Crawl Cluster', link: '/architecture/distributed-crawl-cluster' },
              { text: 'Distributed Crawl Hardening', link: '/architecture/distributed-crawl-hardening' },
              { text: 'KGraph Portability Contract', link: '/architecture/kgraph-portability' },
              { text: 'Release Distributions', link: '/architecture/release-distribution-unification' },
              { text: 'Curated Spin Distributions', link: '/architecture/curated-spin-distributions' }
            ]
          }
        ]
      }
    ],

    socialLinks: [
      { icon: 'github', link: 'https://github.com/GetKompile/kompile' },
      { icon: 'discord', link: 'https://discord.gg/wjbxqVZFdF' },
      { icon: 'linkedin', link: 'https://www.linkedin.com/company/getkompile/' }
    ],

    editLink: {
      pattern: 'https://github.com/GetKompile/kompile/edit/main/docs/:path',
      text: 'Edit this page on GitHub'
    },

    footer: {
      message: `Released under the Apache-2.0 License. <a href="${base}changelog">Changelog</a> · <a href="${base}llms.txt">llms.txt</a> · <a href="${base}.well-known/mcp.json">MCP</a> · <a href="${base}SKILL.md">SKILL.md</a> · <a href="https://discord.gg/wjbxqVZFdF">Discord</a>`,
      copyright: 'Copyright © 2025–2026 Kompile Inc.'
    }
  }
})

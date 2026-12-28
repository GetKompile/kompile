import { defineConfig } from 'vitepress'

const base = process.env.LIBRARY_DOCS_BASE || '/'
const siteOrigin = (process.env.LIBRARY_DOCS_ORIGIN || 'https://library.getkompile.com').replace(/\/+$/, '')

export default defineConfig({
  lang: 'en-US',
  title: 'Kompile Library Development',
  description:
    'Separate Library Development documentation for embedding Kompile as an SDK, REST/C ABI library, extension host, or source contributor.',
  base,
  cleanUrls: true,
  lastUpdated: true,
  ignoreDeadLinks: true,
  sitemap: {
    hostname: `${siteOrigin}${base}`
  },

  rewrites: {
    ':dir/README.md': ':dir/index.md',
    ':dir/:sub/README.md': ':dir/:sub/index.md'
  },

  themeConfig: {
    siteTitle: 'Kompile · Library Development',
    search: {
      provider: 'local'
    },
    nav: [
      { text: 'Library Development', link: '/' },
      { text: 'SDKs', link: '/sdk/' },
      { text: 'Embedding & API', link: '/api/rest-api' },
      { text: 'Extensions', link: '/extensions/extension-walkthrough' },
      { text: 'Runtime Internals', link: '/runtime/runtime-architecture' },
      { text: 'Architecture', link: '/architecture/' },
      { text: 'Contributing', link: '/development/' }
    ],
    sidebar: [
      {
        text: 'Library Development',
        collapsed: false,
        items: [
          { text: 'Overview', link: '/' },
          { text: 'Multi-Language Harness SDK', link: '/sdk/' },
          { text: 'CLI SDK Commands', link: '/sdk/cli-sdk' },
          { text: 'REST API Reference', link: '/api/rest-api' }
        ]
      },
      {
        text: 'Embedding & Custom Integrations',
        collapsed: false,
        items: [
          { text: 'Custom Harness & Vendor Integration', link: '/embedding/custom-harness-integration' },
          { text: 'Embeddable Mobile Harness (C ABI)', link: '/embedding/mobile-embeddable-harness' },
          { text: 'Krucible for Developers', link: '/spins/krucible-developers' },
          { text: 'Kronicle for Developers', link: '/spins/kronicle-developers' }
        ]
      },
      {
        text: 'Writing Extensions & Custom Apps',
        collapsed: false,
        items: [
          { text: 'Extension Authoring Walkthrough', link: '/extensions/extension-walkthrough' },
          { text: 'CLI Extension Architecture', link: '/architecture/cli-extensions' },
          { text: 'Build Custom Maven Apps', link: '/apps/build-app' }
        ]
      },
      {
        text: 'Runtime, Compiler & MCP Internals',
        collapsed: false,
        items: [
          { text: 'Local Runtime Architecture', link: '/runtime/runtime-architecture' },
          { text: 'DSP Compilation & Backends', link: '/runtime/dsp-compilation' },
          { text: 'MCP Server Architecture', link: '/mcp/server-architecture' }
        ]
      },
      {
        text: 'System Architecture',
        collapsed: false,
        items: [
          { text: 'Architecture Overview', link: '/architecture/' },
          { text: 'App Interop Framework', link: '/architecture/app-interop-framework' },
          { text: 'App Persona Boundary', link: '/architecture/app-persona-boundary' },
          { text: 'CLI Extension Composition', link: '/architecture/cli-extensions' },
          { text: 'Release Distributions', link: '/architecture/release-distribution-unification' },
          { text: 'Distributed Crawl Cluster', link: '/architecture/distributed-crawl-cluster' },
          { text: 'Distributed Crawl Hardening', link: '/architecture/distributed-crawl-hardening' },
          { text: 'KGraph Portability Contract', link: '/architecture/kgraph-portability' },
          { text: 'Kompile Local SDK Architecture', link: '/architecture/kompile-local-sdk' },
          { text: 'Curated Spin Distributions', link: '/architecture/curated-spin-distributions' }
        ]
      },
      {
        text: 'Building & Contributing',
        collapsed: false,
        items: [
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
      { icon: 'github', link: 'https://github.com/GetKompile/kompile' },
      { icon: 'discord', link: 'https://discord.gg/wjbxqVZFdF' },
      { icon: 'linkedin', link: 'https://www.linkedin.com/company/getkompile/' }
    ]
  }
})

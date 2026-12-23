import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const __dirname = path.dirname(fileURLToPath(import.meta.url))
const libraryRoot = path.resolve(__dirname, '..')
const mainDocsRoot = path.resolve(libraryRoot, '..', 'docs')

const LIBRARY_BANNER =
  '> [!NOTE]\n' +
  '> **Library Development** — This page is part of Kompile\'s separate **Library Development** site (SDKs, embedding, extensions, and codebase internals). End users running the Kompile harness do not need anything on this page.\n'

const FILE_MAP = [
  ['cli/sdk.md', 'sdk/cli-sdk.md'],
  ['server/rest-api.md', 'api/rest-api.md'],
  ['concepts/custom-harness-integration.md', 'embedding/custom-harness-integration.md'],
  ['concepts/mobile-embeddable-harness.md', 'embedding/mobile-embeddable-harness.md'],
  ['krucible/developers.md', 'spins/krucible-developers.md'],
  ['kronicle/developers.md', 'spins/kronicle-developers.md'],
  ['getting-started/extension-walkthrough.md', 'extensions/extension-walkthrough.md'],
  ['cli/build-app.md', 'apps/build-app.md'],
  ['local-models/runtime-architecture.md', 'runtime/runtime-architecture.md'],
  ['local-models/dsp-compilation.md', 'runtime/dsp-compilation.md'],
  ['mcp/server-architecture.md', 'mcp/server-architecture.md'],
  ['architecture/README.md', 'architecture/README.md'],
  ['architecture/app-interop-framework.md', 'architecture/app-interop-framework.md'],
  ['architecture/app-persona-boundary.md', 'architecture/app-persona-boundary.md'],
  ['architecture/cli-extensions.md', 'architecture/cli-extensions.md'],
  ['architecture/release-distribution-unification.md', 'architecture/release-distribution-unification.md'],
  ['architecture/distributed-crawl-cluster.md', 'architecture/distributed-crawl-cluster.md'],
  ['architecture/distributed-crawl-hardening.md', 'architecture/distributed-crawl-hardening.md'],
  ['architecture/kgraph-portability.md', 'architecture/kgraph-portability.md'],
  ['architecture/kompile-local-sdk.md', 'architecture/kompile-local-sdk.md'],
  ['architecture/curated-spin-distributions.md', 'architecture/curated-spin-distributions.md'],
  ['development/README.md', 'development/README.md'],
  ['development/build-your-own-dist.md', 'development/build-your-own-dist.md'],
  ['development/kompile-cli/README.md', 'development/kompile-cli/README.md'],
  ['development/kompile-app/README.md', 'development/kompile-app/README.md'],
  ['development/kompile-pipelines/README.md', 'development/kompile-pipelines/README.md'],
  ['development/anserini/README.md', 'development/anserini/README.md'],
  ['development/tokenizers-rust/README.md', 'development/tokenizers-rust/README.md'],
  ['development/model-importers/README.md', 'development/model-importers/README.md']
]

function injectBanner(content) {
  if (content.includes('**Library Development** — This page is part of Kompile')) {
    return content
  }
  const lines = content.split('\n')
  let idx = 0
  if (lines[0]?.trim() === '---') {
    idx = 1
    while (idx < lines.length && lines[idx].trim() !== '---') idx++
    if (idx < lines.length) idx++
  }
  while (idx < lines.length && lines[idx].trim() === '') idx++
  if (idx < lines.length && lines[idx].startsWith('# ')) {
    lines.splice(idx + 1, 0, '', LIBRARY_BANNER)
    return lines.join('\n')
  }
  lines.splice(idx, 0, LIBRARY_BANNER, '')
  return lines.join('\n')
}

let copied = 0
for (const [srcRel, dstRel] of FILE_MAP) {
  const srcPath = path.join(mainDocsRoot, srcRel)
  const dstPath = path.join(libraryRoot, dstRel)
  if (!fs.existsSync(srcPath)) {
    throw new Error(`Missing Library Development source file: ${srcPath}`)
  }
  const raw = fs.readFileSync(srcPath, 'utf8')
  const stamped = injectBanner(raw)
  fs.mkdirSync(path.dirname(dstPath), { recursive: true })
  fs.writeFileSync(dstPath, stamped, 'utf8')
  copied++
}

console.log(`Staged ${copied} Library Development pages into ${libraryRoot}`)

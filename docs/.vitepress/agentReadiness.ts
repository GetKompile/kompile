import fs from 'node:fs'
import path from 'node:path'
import type { SiteConfig } from 'vitepress'

/**
 * Mirrors every built public Markdown page into VitePress's outDir as raw `.md`
 * so AI agents and curl clients can fetch `<page>.md` (or `<dir>/index.md`)
 * directly alongside the rendered HTML.
 */
export function emitRawMarkdownPages(siteConfig: SiteConfig): number {
  const srcDir = siteConfig.srcDir
  const outDir = siteConfig.outDir
  const rewritesMap = siteConfig.rewrites?.map ?? {}
  let count = 0

  for (const page of siteConfig.pages) {
    // page is the rewritten relative path (e.g. "getting-started/index.md")
    const origRel = Object.entries(rewritesMap).find(([, dest]) => dest === page)?.[0] ?? page
    const srcPath = path.join(srcDir, origRel)
    if (!fs.existsSync(srcPath)) continue

    const raw = fs.readFileSync(srcPath, 'utf8')
    const outPath = path.join(outDir, page)
    fs.mkdirSync(path.dirname(outPath), { recursive: true })
    fs.writeFileSync(outPath, raw, 'utf8')
    count++
  }

  return count
}

/**
 * Computes the canonical raw-Markdown URL for a VitePress page relative path.
 */
export function markdownAlternateUrl(siteUrl: string, relativePath: string): string {
  const normalizedBase = siteUrl.endsWith('/') ? siteUrl : `${siteUrl}/`
  const cleaned = relativePath.replace(/^\/+/, '')
  return `${normalizedBase}${cleaned}`
}

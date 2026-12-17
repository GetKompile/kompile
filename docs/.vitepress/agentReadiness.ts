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
    // siteConfig.pages holds source paths (e.g. "getting-started/README.md");
    // siteConfig.rewrites.map maps them to output paths ("getting-started/index.md").
    const srcPath = path.join(srcDir, page)
    if (!fs.existsSync(srcPath)) continue

    const destRel = rewritesMap[page] ?? page
    const raw = fs.readFileSync(srcPath, 'utf8')
    const outPath = path.join(outDir, destRel)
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

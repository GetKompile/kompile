<script setup lang="ts">
import { computed } from 'vue'
import { useData } from 'vitepress'

const { page, site } = useData()

const docsVersion = 'v0.1.0-rc.3'

const updatedIso = computed(() => {
  const ts = page.value.lastUpdated
  if (typeof ts === 'number' && ts > 0) {
    return new Date(ts).toISOString().slice(0, 10)
  }
  return '2026-12-17'
})

const markdownHref = computed(() => {
  const base = site.value.base || '/'
  const rel = (page.value.relativePath || 'index.md').replace(/^\/+/, '')
  return `${base}${rel}`
})

const llmsHref = computed(() => `${site.value.base || '/'}llms.txt`)
</script>

<template>
  <div class="kompile-doc-meta" aria-label="Document metadata">
    <span>Applies to Kompile <strong>{{ docsVersion }}</strong></span>
    <span aria-hidden="true">·</span>
    <span>Last updated <time :datetime="updatedIso">{{ updatedIso }}</time></span>
    <span aria-hidden="true">·</span>
    <a :href="markdownHref" type="text/markdown">View as Markdown (.md)</a>
    <span aria-hidden="true">·</span>
    <a :href="llmsHref">llms.txt</a>
  </div>
</template>

<style scoped>
.kompile-doc-meta {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 0.45rem;
  margin-top: 2rem;
  padding-top: 0.9rem;
  border-top: 1px solid var(--vp-c-divider);
  font-size: 0.82rem;
  color: var(--vp-c-text-2);
}

.kompile-doc-meta a {
  color: var(--vp-c-brand-1);
  text-decoration: none;
}

.kompile-doc-meta a:hover {
  text-decoration: underline;
}
</style>

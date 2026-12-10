<script setup lang="ts">
import { withBase } from 'vitepress'

const REPO_URL = 'https://github.com/GetKompile/kompile'
const RELEASES_URL = 'https://github.com/GetKompile/kompile/releases'
</script>

<template>
  <aside class="kompile-doc-cta" aria-label="Star and download Kompile">
    <div class="kompile-doc-cta-copy">
      <strong>Try Kompile on your own repos</strong>
      <span>Install the CLI &amp; browser workspace in one command, or star the repository to follow releases.</span>
    </div>
    <div class="kompile-doc-cta-actions">
      <a
        class="kompile-cta-pill kompile-cta-star"
        :href="REPO_URL"
        target="_blank"
        rel="noopener noreferrer"
      >
        <span class="kompile-cta-star-glyph" aria-hidden="true">★</span>
        <span>Star on GitHub</span>
      </a>
      <a
        class="kompile-cta-pill kompile-cta-download"
        :href="RELEASES_URL"
        target="_blank"
        rel="noopener noreferrer"
      >
        Download Release
      </a>
      <a class="kompile-doc-cta-link" :href="withBase('/getting-started/installation')">
        Install guide →
      </a>
    </div>
  </aside>
</template>

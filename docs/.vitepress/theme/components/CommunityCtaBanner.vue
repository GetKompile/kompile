<script setup lang="ts">
import { withBase } from 'vitepress'
import { trackDocsEvent } from '../posthog'

const REPO_URL = 'https://github.com/GetKompile/kompile'
const RELEASES_URL = 'https://github.com/GetKompile/kompile/releases'
const SUBSTACK_URL = 'https://getkompile.substack.com/?utm_source=docs&utm_medium=doc_footer&utm_campaign=subscribe'
const CLOUD_URL = 'https://www.getkompile.com/#contacts?utm_source=docs&utm_medium=doc_footer'
const DISCORD_URL = 'https://discord.gg/wjbxqVZFdF'

function onSubscribeClick() {
  trackDocsEvent(
    'kompile_docs',
    'subscribe_cta_clicked',
    {
      surface: 'doc_footer',
      source_path: typeof window !== 'undefined' ? window.location.pathname : ''
    },
    { transport: 'sendBeacon', send_instantly: true }
  )
}
</script>

<template>
  <aside class="kompile-doc-cta" aria-label="Try Kompile, subscribe, or request Managed Cloud">
    <div class="kompile-doc-cta-copy">
      <strong>Try Kompile on your own repos</strong>
      <span>Install the Apache-2.0 CLI in one command, subscribe to engineering updates, or ask about Managed Cloud &amp; On-Premise.</span>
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
      <a
        class="kompile-cta-pill kompile-cta-star"
        :href="SUBSTACK_URL"
        target="_blank"
        rel="noopener noreferrer"
        @click="onSubscribeClick"
      >
        Subscribe
      </a>
      <a
        class="kompile-doc-cta-link"
        :href="CLOUD_URL"
        target="_blank"
        rel="noopener noreferrer"
      >
        Managed Cloud &amp; On-Prem →
      </a>
      <a
        class="kompile-doc-cta-link"
        :href="DISCORD_URL"
        target="_blank"
        rel="noopener noreferrer"
      >
        Discord
      </a>
      <a class="kompile-doc-cta-link" :href="withBase('/getting-started/installation')">
        Install guide →
      </a>
    </div>
  </aside>
</template>

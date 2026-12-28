<script setup lang="ts">
import { withBase } from 'vitepress'
import { computed, onMounted, onUnmounted, ref } from 'vue'

const REPO_URL = 'https://github.com/GetKompile/kompile'
const RELEASES_URL = 'https://github.com/GetKompile/kompile/releases'
const STAR_CACHE_KEY = 'kompile.docs.github.stars.v1'
const STAR_CACHE_TTL_MS = 60 * 60 * 1000

const starCount = ref<number | null>(null)
const modalOpen = ref(false)
const osTab = ref<'unix' | 'windows'>('unix')
const copiedKey = ref<string | null>(null)

const installCommand = computed(() =>
  osTab.value === 'windows'
    ? 'irm https://raw.githubusercontent.com/GetKompile/kompile/main/install.ps1 | iex'
    : 'curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash'
)

const codingToolsCommand = 'kompile install coding-tools && kompile web --app coding-tools'

function formatStars(count: number): string {
  return count >= 1000 ? `${(count / 1000).toFixed(1)}k` : String(count)
}

async function copyText(text: string, key: string) {
  try {
    await navigator.clipboard.writeText(text)
    if (typeof window !== 'undefined' && (window as any).posthog?.capture) {
      ;(window as any).posthog.capture('install_cmd_copied', {
        site: 'kompile_docs',
        product: 'kompile',
        platform: osTab.value,
        command_key: key,
        surface: 'navbar_modal'
      })
    }
    copiedKey.value = key
    window.setTimeout(() => {
      if (copiedKey.value === key) copiedKey.value = null
    }, 1800)
  } catch {
    copiedKey.value = null
  }
}

function onKeydown(e: KeyboardEvent) {
  if (e.key === 'Escape' && modalOpen.value) {
    modalOpen.value = false
  }
}

onMounted(async () => {
  if (typeof navigator !== 'undefined' && /Win/i.test(navigator.userAgent)) {
    osTab.value = 'windows'
  }
  window.addEventListener('keydown', onKeydown)

  try {
    const raw = sessionStorage.getItem(STAR_CACHE_KEY)
    if (raw) {
      const parsed = JSON.parse(raw) as { count: number; ts: number }
      if (typeof parsed.count === 'number' && Date.now() - parsed.ts < STAR_CACHE_TTL_MS) {
        starCount.value = parsed.count
        return
      }
    }
  } catch {
    // Ignore storage errors
  }

  try {
    const res = await fetch('https://api.github.com/repos/GetKompile/kompile', {
      headers: { Accept: 'application/vnd.github+json' }
    })
    if (!res.ok) return
    const data = (await res.json()) as { stargazers_count?: number }
    if (typeof data?.stargazers_count === 'number') {
      starCount.value = data.stargazers_count
      try {
        sessionStorage.setItem(
          STAR_CACHE_KEY,
          JSON.stringify({ count: data.stargazers_count, ts: Date.now() })
        )
      } catch {
        // Ignore storage errors
      }
    }
  } catch {
    // Offline or rate-limited — omit count gracefully
  }
})

onUnmounted(() => {
  if (typeof window !== 'undefined') {
    window.removeEventListener('keydown', onKeydown)
  }
})
</script>

<template>
  <div class="kompile-nav-cta">
    <a
      class="kompile-cta-pill kompile-cta-star"
      :href="REPO_URL"
      target="_blank"
      rel="noopener noreferrer"
      aria-label="Star Kompile on GitHub"
    >
      <svg class="kompile-cta-gh" viewBox="0 0 16 16" aria-hidden="true">
        <path
          fill="currentColor"
          d="M8 0C3.58 0 0 3.58 0 8c0 3.54 2.29 6.53 5.47 7.59.4.07.55-.17.55-.38 0-.19-.01-.82-.01-1.49-2.01.37-2.53-.49-2.69-.94-.09-.23-.48-.94-.82-1.13-.28-.15-.68-.52-.01-.53.63-.01 1.08.58 1.23.82.72 1.21 1.87.87 2.33.66.07-.52.28-.87.51-1.07-1.78-.2-3.64-.89-3.64-3.95 0-.87.31-1.59.82-2.15-.08-.2-.36-1.02.08-2.12 0 0 .67-.21 2.2.82.64-.18 1.32-.27 2-.27.68 0 1.36.09 2 .27 1.53-1.04 2.2-.82 2.2-.82.44 1.1.16 1.92.08 2.12.51.56.82 1.27.82 2.15 0 3.07-1.87 3.75-3.65 3.95.29.25.54.73.54 1.48 0 1.07-.01 1.93-.01 2.2 0 .21.15.46.55.38A8.013 8.013 0 0016 8c0-4.42-3.58-8-8-8z"
        />
      </svg>
      <span class="kompile-cta-star-glyph" aria-hidden="true">★</span>
      <span class="kompile-cta-text">Star</span>
      <span v-if="starCount !== null" class="kompile-cta-count">{{ formatStars(starCount) }}</span>
    </a>

    <button
      type="button"
      class="kompile-cta-pill kompile-cta-download"
      @click="modalOpen = true"
    >
      <svg class="kompile-cta-dl-icon" viewBox="0 0 16 16" aria-hidden="true">
        <path
          fill="currentColor"
          d="M7.47 10.78a.75.75 0 001.06 0l3.75-3.75a.75.75 0 00-1.06-1.06L8.75 8.44V1.75a.75.75 0 00-1.5 0v6.69L4.78 5.97a.75.75 0 00-1.06 1.06l3.75 3.75zM3.75 13a.75.75 0 000 1.5h8.5a.75.75 0 000-1.5h-8.5z"
        />
      </svg>
      <span>Download</span>
    </button>
  </div>

  <Teleport to="body">
    <div v-if="modalOpen" class="kompile-dl-backdrop" @click="modalOpen = false">
      <div
        class="kompile-dl-modal"
        role="dialog"
        aria-modal="true"
        aria-label="Download Kompile"
        @click.stop
      >
        <div class="kompile-dl-header">
          <div>
            <h3>Download &amp; Install Kompile</h3>
            <p>Install the CLI and browser workspace in one command.</p>
          </div>
          <button
            type="button"
            class="kompile-dl-close"
            aria-label="Close download dialog"
            @click="modalOpen = false"
          >
            ✕
          </button>
        </div>

        <div class="kompile-dl-tabs" role="tablist">
          <button
            type="button"
            role="tab"
            :aria-selected="osTab === 'unix'"
            :class="{ active: osTab === 'unix' }"
            @click="osTab = 'unix'"
          >
            macOS &amp; Linux
          </button>
          <button
            type="button"
            role="tab"
            :aria-selected="osTab === 'windows'"
            :class="{ active: osTab === 'windows' }"
            @click="osTab = 'windows'"
          >
            Windows (PowerShell)
          </button>
        </div>

        <div class="kompile-cmd-row">
          <code>{{ installCommand }}</code>
          <button type="button" class="kompile-copy-btn" @click="copyText(installCommand, 'install')">
            {{ copiedKey === 'install' ? 'Copied' : 'Copy' }}
          </button>
        </div>

        <div class="kompile-dl-sublabel">Optional: add the Coding Tools diff &amp; review app</div>
        <div class="kompile-cmd-row">
          <code>{{ codingToolsCommand }}</code>
          <button type="button" class="kompile-copy-btn" @click="copyText(codingToolsCommand, 'ct')">
            {{ copiedKey === 'ct' ? 'Copied' : 'Copy' }}
          </button>
        </div>

        <div class="kompile-dl-actions">
          <a
            class="kompile-cta-pill kompile-cta-download"
            :href="RELEASES_URL"
            target="_blank"
            rel="noopener noreferrer"
          >
            GitHub Releases
          </a>
          <a
            class="kompile-cta-pill kompile-cta-star"
            :href="REPO_URL"
            target="_blank"
            rel="noopener noreferrer"
          >
            <span class="kompile-cta-star-glyph" aria-hidden="true">★</span> Star on GitHub
          </a>
          <a
            class="kompile-dl-text-link"
            :href="withBase('/getting-started/installation')"
            @click="modalOpen = false"
          >
            Full install guide →
          </a>
        </div>
      </div>
    </div>
  </Teleport>
</template>

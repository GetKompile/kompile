<script setup lang="ts">
import { withBase } from 'vitepress'
import { computed, onMounted, ref } from 'vue'

type Platform = 'unix' | 'windows'
type Channel = 'prerelease' | 'stable'

const platform = ref<Platform>('unix')
const channel = ref<Channel>('prerelease')
const copied = ref(false)
const latestPrerelease = ref<string | null>(null)
const latestStable = ref<string | null>(null)

const command = computed(() => {
  if (platform.value === 'unix') {
    const base = 'curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash'
    return channel.value === 'stable' ? `${base} -s -- --channel stable` : base
  }
  if (channel.value === 'stable') {
    return '& ([scriptblock]::Create((irm https://raw.githubusercontent.com/GetKompile/kompile/main/install.ps1))) -Channel stable'
  }
  return 'irm https://raw.githubusercontent.com/GetKompile/kompile/main/install.ps1 | iex'
})

const activeVersion = computed(() =>
  channel.value === 'stable' ? latestStable.value : latestPrerelease.value
)

const releaseUrl = computed(() =>
  activeVersion.value
    ? `https://github.com/GetKompile/kompile/releases/tag/${activeVersion.value}`
    : 'https://github.com/GetKompile/kompile/releases'
)

async function copyCommand() {
  try {
    await navigator.clipboard.writeText(command.value)
    if (typeof window !== 'undefined' && (window as any).posthog?.capture) {
      ;(window as any).posthog.capture('install_cmd_copied', {
        site: 'kompile_docs',
        product: 'kompile',
        platform: platform.value,
        channel: channel.value,
        surface: 'install_widget'
      })
    }
    copied.value = true
    window.setTimeout(() => {
      copied.value = false
    }, 1800)
  } catch {
    copied.value = false
  }
}

onMounted(async () => {
  if (typeof navigator !== 'undefined' && /Win/i.test(navigator.userAgent)) {
    platform.value = 'windows'
  }
  try {
    const res = await fetch('https://api.github.com/repos/GetKompile/kompile/releases?per_page=20', {
      headers: { Accept: 'application/vnd.github+json' }
    })
    if (!res.ok) return
    const releases = await res.json()
    if (!Array.isArray(releases)) return
    const versionPattern = /^v?[0-9]+(?:\.[0-9]+)*(?:-[A-Za-z0-9][A-Za-z0-9._-]*)?$/
    for (const rel of releases) {
      if (!rel || rel.draft) continue
      const tag = String(rel.tag_name || '').trim()
      if (!versionPattern.test(tag)) continue
      const isPre = Boolean(rel.prerelease) || tag.includes('-')
      if (!latestPrerelease.value) {
        latestPrerelease.value = tag
      }
      if (!isPre && !latestStable.value) {
        latestStable.value = tag
      }
    }
  } catch {
    // Offline or GitHub API rate limit — omit dynamic version pill gracefully.
  }
})
</script>

<template>
  <div class="kompile-install-card">
    <div class="kompile-install-header">
      <div class="kompile-install-tabs" role="tablist" aria-label="Operating system">
        <button
          type="button"
          class="kompile-tab-btn"
          :class="{ active: platform === 'unix' }"
          role="tab"
          :aria-selected="platform === 'unix'"
          @click="platform = 'unix'"
        >
          macOS &amp; Linux
        </button>
        <button
          type="button"
          class="kompile-tab-btn"
          :class="{ active: platform === 'windows' }"
          role="tab"
          :aria-selected="platform === 'windows'"
          @click="platform = 'windows'"
        >
          Windows (PowerShell)
        </button>
      </div>

      <div class="kompile-channel-controls" aria-label="Release channel">
        <span>Channel:</span>
        <button
          type="button"
          class="kompile-channel-pill"
          :class="{ active: channel === 'prerelease' }"
          @click="channel = 'prerelease'"
        >
          prerelease
        </button>
        <button
          type="button"
          class="kompile-channel-pill"
          :class="{ active: channel === 'stable' }"
          @click="channel = 'stable'"
        >
          stable
        </button>
      </div>
    </div>

    <div class="kompile-install-body">
      <div class="kompile-cmd-row">
        <code>{{ command }}</code>
        <button type="button" class="kompile-copy-btn" @click="copyCommand">
          {{ copied ? 'Copied' : 'Copy' }}
        </button>
      </div>

      <div class="kompile-install-meta">
        <div>
          <a
            v-if="activeVersion"
            class="kompile-release-badge"
            :href="releaseUrl"
            target="_blank"
            rel="noopener noreferrer"
          >
            Latest {{ channel }}: {{ activeVersion }}
          </a>
          <span v-else-if="channel === 'stable'">
            No stable release published yet — switch to <strong>prerelease</strong> for the latest RC.
          </span>
          <span v-else>
            Installs the Kompile open-source agent execution &amp; reasoning workbench (CLI &amp; Web Harness) with SHA-256 verification and automatic PATH setup.
          </span>
        </div>

        <div class="kompile-install-sublinks">
          <a :href="withBase('/getting-started/manual-install')">Step-by-step manual install (no script)</a>
          <a :href="withBase('/getting-started/installation')">Install options &amp; channels</a>
          <a href="https://github.com/GetKompile/kompile/releases" target="_blank" rel="noopener noreferrer">
            All releases
          </a>
        </div>
      </div>
    </div>
  </div>
</template>

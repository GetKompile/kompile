import type { Router } from 'vitepress'

const CROSS_APEX_HOSTS = new Set([
  'konduit.ai',
  'www.konduit.ai',
  'community.konduit.ai',
  'deeplearning4j.konduit.ai'
])

const TRACKED_OUTBOUND_HOSTS = new Set([
  'github.com',
  'getkompile.com',
  'www.getkompile.com',
  'docs.getkompile.com',
  'krucible.getkompile.com',
  'elthoria.getkompile.com',
  'library.getkompile.com',
  'getkompile.substack.com',
  'medium.com',
  'discord.gg',
  'www.linkedin.com',
  'konduit.ai',
  'www.konduit.ai',
  'community.konduit.ai',
  'deeplearning4j.konduit.ai'
])

declare global {
  interface Window {
    posthog?: any
  }
}

const DEFAULT_POSTHOG_KEY = 'phc_kYQfMGiQZfTCdEWA3LCcdjmxho9Z7JfErsSmYZ4KUAYc'
let initialized = false

function isLocalhost(): boolean {
  if (typeof window === 'undefined') return true
  const h = window.location.hostname
  return h === 'localhost' || h === '127.0.0.1' || h === '::1'
}

function readHashBootstrap(): { distinctID: string; sessionID?: string } | null {
  if (typeof window === 'undefined') return null
  const rawHash = window.location.hash || ''
  if (!rawHash.includes('ph_id=')) return null

  const parts = rawHash.replace(/^#/, '').split('&')
  const kept: string[] = []
  let distinctID = ''
  let sessionID = ''

  for (const part of parts) {
    if (part.startsWith('ph_id=')) {
      distinctID = decodeURIComponent(part.slice('ph_id='.length))
    } else if (part.startsWith('ph_sid=')) {
      sessionID = decodeURIComponent(part.slice('ph_sid='.length))
    } else if (part) {
      kept.push(part)
    }
  }

  const nextHash = kept.length ? `#${kept.join('&')}` : ''
  try {
    window.history.replaceState(
      window.history.state,
      '',
      `${window.location.pathname}${window.location.search}${nextHash}`
    )
  } catch {
    // Ignore history restrictions
  }

  if (!distinctID) return null
  return sessionID ? { distinctID, sessionID } : { distinctID }
}

function installPostHogStub(apiHost: string): void {
  if (typeof window === 'undefined' || window.posthog?.__SV) return
  const host = apiHost.replace(/\/+$/, '')
  const posthog: any = (window.posthog = window.posthog || [])
  posthog._i = []
  posthog.init = function init(token: string, config: Record<string, unknown>, name?: string) {
    function stub(target: any, method: string) {
      const parts = method.split('.')
      if (parts.length === 2) {
        target = target[parts[0]]
        method = parts[1]
      }
      target[method] = function queued(...args: unknown[]) {
        target.push([method, ...args])
      }
    }
    const script = document.createElement('script')
    script.type = 'text/javascript'
    script.crossOrigin = 'anonymous'
    script.async = true
    script.src = `${host}/static/array.js`
    const first = document.getElementsByTagName('script')[0]
    first?.parentNode?.insertBefore(script, first)

    let instance = posthog
    const instanceName = name ?? 'posthog'
    if (name !== undefined) {
      instance = posthog[name] = []
    }
    instance.people = instance.people || []
    const methods =
      'init capture register register_once unregister opt_in_capturing opt_out_capturing has_opted_in_capturing has_opted_out_capturing reset isFeatureEnabled getFeatureFlag getFeatureFlagPayload reloadFeatureFlags group identify setPersonProperties alias get_distinct_id get_session_id startSessionRecording stopSessionRecording'.split(
        ' '
      )
    for (const method of methods) {
      stub(instance, method)
    }
    posthog._i.push([token, config, instanceName])
  }
  posthog.__SV = 1
}

function decorateCrossApexHref(anchor: HTMLAnchorElement): void {
  const ph = window.posthog
  if (!ph || typeof ph.get_distinct_id !== 'function') return
  const distinctId = ph.get_distinct_id()
  if (!distinctId || typeof distinctId !== 'string') return

  let url: URL
  try {
    url = new URL(anchor.href, window.location.href)
  } catch {
    return
  }
  if (!CROSS_APEX_HOSTS.has(url.hostname) || url.hash.includes('ph_id=')) return

  const sessionId = typeof ph.get_session_id === 'function' ? ph.get_session_id() : ''
  const params = [`ph_id=${encodeURIComponent(distinctId)}`]
  if (sessionId && typeof sessionId === 'string') {
    params.push(`ph_sid=${encodeURIComponent(sessionId)}`)
  }
  const existing = url.hash.replace(/^#/, '')
  url.hash = existing ? `${existing}&${params.join('&')}` : params.join('&')
  anchor.href = url.toString()
}

const ASSET_EXT_RE = /\.(zip|dmg|exe|msi|appimage|deb|rpm|tar\.gz|tgz|apk|sha256)$/i
const INSTALL_CMD_RE =
  /(install\.sh|install\.ps1|docker\s+pull|docker\s+compose|kompile\s+install|krucible\s+install|elthoria\s+install|sudo\s+(?:dnf|apt)\s+install|brew\s+install|curl\s+-fsSL|irm\s+https?:)/i

function detectInstallPlatform(text: string): string {
  if (/install\.ps1|irm\s+https?:/i.test(text)) return 'windows'
  if (/docker\s+(pull|compose|run)/i.test(text)) return 'docker'
  if (/sudo\s+dnf\s+install|\.rpm/i.test(text)) return 'linux_rpm'
  if (/sudo\s+apt\s+install|\.deb/i.test(text)) return 'linux_deb'
  if (/brew\s+install/i.test(text)) return 'macos_brew'
  return 'unix'
}

export function trackDocsEvent(
  site: string,
  eventName: string,
  properties: Record<string, unknown> = {},
  options?: Record<string, unknown>
): void {
  if (typeof window === 'undefined') return
  if (!window.posthog || typeof window.posthog.capture !== 'function') return
  window.posthog.capture(eventName, { site, ...properties }, options)
}

export function initDocsPostHog(router: Router, site = 'kompile_docs'): void {
  if (initialized || typeof window === 'undefined') return
  initialized = true

  if (isLocalhost() && import.meta.env.VITE_POSTHOG_DEBUG !== 'true') return
  const apiKey = (import.meta.env.VITE_POSTHOG_KEY || DEFAULT_POSTHOG_KEY).trim()
  if (!apiKey) return

  const region = import.meta.env.VITE_POSTHOG_REGION === 'eu' ? 'eu' : 'us'
  const apiHost = (import.meta.env.VITE_POSTHOG_HOST || 'https://www.getkompile.com/ph-k').trim()
  const uiHost = region === 'eu' ? 'https://eu.posthog.com' : 'https://us.posthog.com'
  const bootstrap = readHashBootstrap()

  installPostHogStub(apiHost)
  window.posthog.init(apiKey, {
    api_host: apiHost,
    ui_host: uiHost,
    cross_subdomain_cookie: true,
    person_profiles: 'identified_only',
    capture_pageview: false,
    capture_pageleave: true,
    ...(bootstrap ? { bootstrap } : {})
  })
  window.posthog.register({
    site,
    portfolio: 'kompile'
  })

  const capturePageview = () => {
    window.posthog?.capture('$pageview', {
      $current_url: window.location.href,
      site
    })
  }
  capturePageview()

  const prevAfter = router.onAfterRouteChange
  router.onAfterRouteChange = (to: string) => {
    prevAfter?.(to)
    capturePageview()
  }

  document.addEventListener(
    'click',
    (event) => {
      const target = event.target as HTMLElement | null
      const copyBtn = target?.closest?.('button.copy') as HTMLButtonElement | null
      if (copyBtn) {
        const container = copyBtn.closest('div[class*="language-"]')
        const codeText = (container?.querySelector('pre code')?.textContent || '').trim()
        if (codeText && INSTALL_CMD_RE.test(codeText)) {
          trackDocsEvent(
            site,
            'install_cmd_copied',
            {
              product: 'kompile',
              platform: detectInstallPlatform(codeText),
              surface: 'docs_code_block',
              source_path: window.location.pathname
            },
            { transport: 'sendBeacon', send_instantly: true }
          )
        }
        return
      }
      const anchor = target?.closest?.('a[href]') as HTMLAnchorElement | null
      if (!anchor) return
      let url: URL
      try {
        url = new URL(anchor.href, window.location.href)
      } catch {
        return
      }
      if (CROSS_APEX_HOSTS.has(url.hostname)) {
        decorateCrossApexHref(anchor)
      }
      const assetMatch = url.pathname.match(ASSET_EXT_RE)
      if (assetMatch) {
        const assetName = url.pathname.split('/').pop() || url.pathname
        trackDocsEvent(
          site,
          'asset_downloaded',
          {
            asset_url: url.origin + url.pathname,
            asset_name: assetName,
            asset_ext: assetMatch[1].toLowerCase(),
            target_host: url.hostname,
            source_path: window.location.pathname
          },
          { transport: 'sendBeacon', send_instantly: true }
        )
      }
      if (url.hostname !== window.location.hostname && TRACKED_OUTBOUND_HOSTS.has(url.hostname)) {
        trackDocsEvent(
          site,
          'cta_clicked',
          {
            target_url: url.origin + url.pathname,
            target_host: url.hostname,
            link_text: (anchor.textContent || '').trim().slice(0, 120),
            source_path: window.location.pathname
          },
          { transport: 'sendBeacon', send_instantly: true }
        )
      }
    },
    true
  )
}

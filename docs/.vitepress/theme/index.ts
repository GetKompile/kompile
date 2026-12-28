import { h } from 'vue'
import type { Theme } from 'vitepress'
import DefaultTheme from 'vitepress/theme'
import InstallWidget from './components/InstallWidget.vue'
import CommunityCtaNav from './components/CommunityCtaNav.vue'
import CommunityCtaBanner from './components/CommunityCtaBanner.vue'
import DocsVersionMeta from './components/DocsVersionMeta.vue'
import { initDocsPostHog } from './posthog'
import './custom.css'
import './cta.css'

export default {
  extends: DefaultTheme,
  Layout() {
    return h(DefaultTheme.Layout, null, {
      'nav-bar-content-after': () => h(CommunityCtaNav),
      'doc-footer-before': () => h(DocsVersionMeta),
      'doc-after': () => h(CommunityCtaBanner)
    })
  },
  enhanceApp({ app, router }) {
    app.component('InstallWidget', InstallWidget)
    initDocsPostHog(router, 'kompile_docs')
  }
} satisfies Theme

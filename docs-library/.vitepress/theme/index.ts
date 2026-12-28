import type { Theme } from 'vitepress'
import DefaultTheme from 'vitepress/theme'
import { initDocsPostHog } from './posthog'

export default {
  extends: DefaultTheme,
  enhanceApp({ router }) {
    initDocsPostHog(router, 'kompile_library_docs')
  }
} satisfies Theme

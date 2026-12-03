import type { Theme } from 'vitepress'
import DefaultTheme from 'vitepress/theme'
import InstallWidget from './components/InstallWidget.vue'
import './custom.css'

export default {
  extends: DefaultTheme,
  enhanceApp({ app }) {
    app.component('InstallWidget', InstallWidget)
  }
} satisfies Theme

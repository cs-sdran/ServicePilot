import { createPinia } from 'pinia'
import { router } from './router'
import 'element-plus/theme-chalk/dark/css-vars.css'
import { createApp } from 'vue'
import {
  ElDialog,
  ElPagination,
  ElSkeleton,
  ElAlert,
  ElButton,
  ElInput,
  ElOption,
  ElSelect,
  ElTag,
} from 'element-plus'
import 'element-plus/dist/index.css'
import App from './App.vue'
import './style.css'

const app = createApp(App)
for (const component of [
  ElDialog,
  ElPagination,
  ElSkeleton,
  ElAlert,
  ElButton,
  ElInput,
  ElOption,
  ElSelect,
  ElTag,
])
  app.use(component)
app.use(createPinia()).use(router)
app.mount('#app')

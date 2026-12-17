<script setup lang="ts">
import { computed, onUnmounted, ref, watchEffect } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  DataAnalysis,
  ChatDotRound,
  Tools,
  Stamp,
  Connection,
  Box,
  Tickets,
  User,
  Medal,
  DocumentChecked,
  Reading,
  Sunny,
  Moon,
  SwitchButton,
  ArrowRight,
} from '@element-plus/icons-vue'
import { explainError, lock } from './api.js'
import { useSession } from './state'
import { navigation } from './router'
const icons: Record<string, object> = {
  DataAnalysis,
  ChatDotRound,
  Tools,
  Stamp,
  Connection,
  Box,
  Tickets,
  User,
  Medal,
  DocumentChecked,
  Reading,
}
const session = useSession(),
  route = useRoute(),
  router = useRouter()
const code = ref(''),
  error = ref(''),
  signingIn = ref(false)
const section = computed(() => route.path.split('/')[1])
const title = computed(() => navigation.find((x) => x[0] === section.value)?.[1] || '登录')
watchEffect(() => {
  document.documentElement.classList.toggle('dark', session.dark)
  localStorage.setItem('sp-theme', session.dark ? 'dark' : 'light')
  document.title = title.value + ' · ServicePilot'
})
async function login() {
  if (signingIn.value) return
  signingIn.value = true
  error.value = ''
  try {
    await session.login(code.value)
    code.value = ''
    const next = String(route.query.next || '')
    await router.replace(/^\/[a-z]+(\/[\da-f-]{36})?$/.test(next) ? next : '/consult')
  } catch (e) {
    error.value = explainError(e)
  } finally {
    signingIn.value = false
  }
}
function openTask(id: string) {
  session.currentTask = id
  router.push('/consult')
}
function timeline(id: string) {
  router.push('/events/' + id)
}
function exit() {
  session.logout()
  router.replace('/login')
}
onUnmounted(lock)
</script>
<template>
  <div class="shell" :class="{ guest: !session.signedIn }">
    <aside class="sidebar">
      <div class="brand">
        <span class="mark"
          ><svg viewBox="0 0 32 32" aria-hidden="true">
            <path fill="white" d="M3 13 29 4 20 29l-5-10 9-10-12 8z" /></svg></span
        >ServicePilot
      </div>
      <nav v-if="session.signedIn" aria-label="工作台导航">
        <template v-for="([key, name, icon], i) in navigation" :key="key">
          <small v-if="[0, 5, 8].includes(i)">{{
            i === 0 ? '工作空间' : i === 5 ? '业务管理' : '规则与知识'
          }}</small>
          <button
            :aria-current="section === key ? 'page' : undefined"
            :class="{ active: section === key }"
            @click="router.push('/' + key)"
          >
            <component :is="icons[icon]" class="ico" aria-hidden="true" />{{ name }}
          </button>
        </template>
      </nav>
      <div v-else class="intro">
        <small>SERVICEPILOT &nbsp; / &nbsp; OPERATIONS</small>
        <h1>智能售后工作台</h1>
        <p>从客户咨询到工单处理，跟踪每一次服务。</p>
        <svg viewBox="0 0 460 252" aria-hidden="true">
          <g fill="none" stroke="#61dfcc" stroke-width="1.5">
            <ellipse cx="228" cy="145" rx="200" ry="73" opacity=".3" />
            <ellipse cx="228" cy="145" rx="155" ry="53" stroke-dasharray="4 7" />
            <path d="M33 159Q167 199 340 39" />
          </g>
          <path fill="#85f4dc" d="m151 73 226-53-108 171-15-79Z" />
          <path fill="white" d="m151 73 226-53-159 82Z" />
          <path fill="#22bead" d="m218 102 159-82-123 92-41 46Z" />
          <g fill="#a2ffe7">
            <circle cx="32" cy="159" r="6" />
            <circle cx="383" cy="191" r="5" />
            <circle cx="101" cy="115" r="4" />
          </g>
        </svg>
      </div>
    </aside>
    <main class="workspace">
      <header class="topbar">
        <span>售后工作台 <ArrowRight class="ico tiny" /> {{ title }}</span>
        <div class="top-actions">
          <el-tag type="info" effect="plain">本地演示</el-tag>
          <el-button
            text
            circle
            :aria-label="session.dark ? '切换亮色' : '切换暗色'"
            @click="session.dark = !session.dark"
            ><component :is="session.dark ? Sunny : Moon" class="ico"
          /></el-button>
          <el-button v-if="session.signedIn" text @click="exit"
            ><SwitchButton class="ico tiny" />退出</el-button
          >
        </div>
      </header>
      <div v-if="!session.signedIn" class="content">
        <section class="login">
          <h1>进入售后工作台</h1>
          <p class="muted">请使用本地部署时生成的演示访问码。</p>
          <form class="stack" @submit.prevent="login">
            <label for="access-code">演示访问码</label>
            <el-input
              id="access-code"
              v-model="code"
              type="password"
              size="large"
              placeholder="输入访问码"
              autocomplete="off"
            />
            <el-alert v-if="error" :title="error" type="error" :closable="false" />
            <el-button
              native-type="submit"
              type="primary"
              size="large"
              :loading="signingIn"
              :disabled="!code.trim()"
              >进入工作台</el-button
            >
          </form>
        </section>
      </div>
      <div v-else class="content">
        <router-view v-slot="{ Component }">
          <component
            :is="Component"
            v-if="section === 'consult'"
            v-model:task-id="session.currentTask"
            @timeline="timeline"
          />
          <component
            :is="Component"
            v-else-if="section === 'events'"
            :key="route.path"
            @open-task="openTask"
          />
          <component :is="Component" v-else :key="route.path" />
        </router-view>
      </div>
    </main>
  </div>
</template>

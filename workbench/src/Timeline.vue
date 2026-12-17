<script setup>
import TraceView from './TraceView.vue'
import { onMounted, ref } from 'vue'
import { explainError, request, tasksPath } from './api.js'
import { label, time } from './labels.js'

const props = defineProps({ selectedTask: { type: String, default: '' } })
const emit = defineEmits(['open-task'])
const summaries = ref([])
const events = ref([])
const id = ref(props.selectedTask)
const trace = ref('')
const nextAfter = ref(null)
const error = ref('')
const loading = ref(false)

async function run(action) {
  loading.value = true
  error.value = ''
  try {
    await action()
  } catch (failure) {
    error.value = explainError(failure)
  } finally {
    loading.value = false
  }
}

async function loadEvents(taskId, next = false) {
  const after = next ? nextAfter.value : 0
  if (!next && id.value !== taskId) {
    events.value = []
    nextAfter.value = null
    trace.value = ''
  }
  id.value = taskId
  trace.value =
    summaries.value.find((task) => task.taskId === taskId)?.traceId ??
    (await request('customer', tasksPath + '/' + taskId)).traceId
  const response = await request('customer', tasksPath + '/' + taskId + '/events?limit=20&after=' + after)
  events.value = next ? [...events.value, ...response.items] : response.items
  nextAfter.value = response.nextAfter
}

async function refresh() {
  summaries.value = await request('customer', tasksPath)
  if (id.value) await loadEvents(id.value)
}

onMounted(() => run(refresh))
</script>

<template>
  <div class="page-heading">
    <div>
      <h1>执行记录</h1>
      <p>查看最近 20 个客户任务，以及 Java 已保存的 Agent 执行事件。</p>
    </div>
    <el-button :loading="loading" @click="run(refresh)">刷新记录</el-button>
  </div>
  <el-alert v-if="error" :title="error" type="error" :closable="false" class="notice" />
  <div class="columns operations">
    <section class="panel">
      <h2>最近任务</h2>
      <p v-if="!summaries.length" class="empty">{{ loading ? '正在读取…' : '暂无任务' }}</p>
      <ul v-else class="entries">
        <li v-for="task in summaries" :key="task.taskId">
          <button
            type="button"
            :disabled="loading"
            :aria-pressed="id === task.taskId"
            @click="run(() => loadEvents(task.taskId))"
          >
            <span
              ><strong>{{ label(task.intent) }}</strong
              ><small>{{ time(task.createdAt) }}</small></span
            >
            <el-tag effect="light">{{ label(task.status) }}</el-tag>
          </button>
        </li>
      </ul>
    </section>
    <section class="panel">
      <div class="panel-heading">
        <h2>事件时间线</h2>
        <el-button v-if="id && trace" text @click="emit('open-task', id)">打开这条咨询</el-button>
      </div>
      <p v-if="trace" class="trace">
        Trace ID <code>{{ trace }}</code>
      </p>
      <p v-if="!events.length" class="empty">{{ id ? '当前任务暂无事件。' : '从列表选择一个任务。' }}</p>
      <TraceView v-if="events.length" :events="events" />
      <ol v-if="events.length" class="timeline">
        <li v-for="event in events" :key="event.sequence">
          <strong>{{ event.type }}</strong> <span class="muted">#{{ event.sequence }}</span>
          <p class="event-meta">
            <code>{{ event.node }}</code> · {{ event.durationMs }} ms · {{ time(event.occurredAt) }}
          </p>
          <p v-if="event.model || event.errorCode" class="event-meta">
            {{ [event.model, event.errorCode].filter(Boolean).join(' · ') }}
          </p>
          <p class="event-meta">
            Span <code>{{ event.spanId }}</code>
          </p>
        </li>
      </ol>
      <el-button v-if="nextAfter !== null" :loading="loading" @click="run(() => loadEvents(id, true))"
        >加载更多事件</el-button
      >
    </section>
  </div>
</template>

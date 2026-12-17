<script setup lang="ts">
import { ref, computed, onMounted } from 'vue'
import { Refresh } from '@element-plus/icons-vue'
import Chart from './Chart.vue'
import { request, explainError, tasksPath, repairsPath } from './api.js'
import { useSession } from './state'
import { eventsFor, average, billing, day, type AgentEvent } from './metrics'
import { label } from './labels.js'
interface Task {
  taskId: string
  status: string
  intent: string
  createdAt: string
  events: AgentEvent[]
}
const session = useSession()
const tasks = ref<Task[]>([]),
  tickets = ref<string[]>([]),
  loading = ref(true),
  error = ref(''),
  demo = ref(false)
async function load() {
  loading.value = true
  error.value = ''
  try {
    const [recent, repairs] = await Promise.all([
      request('customer', tasksPath, undefined),
      request('support', repairsPath + '?limit=20', undefined),
    ])
    const result: Task[] = []
    const dates: string[] = []
    // Keep requests bounded; list APIs expose neither aggregate metrics nor ticket creation times.
    for (let i = 0; i < Math.max(recent.length, repairs.items.length); i += 4) {
      await Promise.all([
        ...recent
          .slice(i, i + 4)
          .map(async (t: Task) => result.push({ ...t, events: await eventsFor(t.taskId) })),
        ...repairs.items
          .slice(i, i + 4)
          .map(async (t: { ticketNo: string }) =>
            dates.push((await request('support', repairsPath + '/' + t.ticketNo, undefined)).createdAt),
          ),
      ])
    }
    tasks.value = result
    tickets.value = dates
  } catch (e) {
    error.value = explainError(e)
  } finally {
    loading.value = false
  }
}
onMounted(load)
const charts = computed(() => {
  const dates = Array.from({ length: 7 }, (_, i) => day(Date.now() - (6 - i) * 86400000))
  const names = dates.map((d) => d.slice(5))
  const groups = dates.map((d) => tasks.value.filter((t) => day(Date.parse(t.createdAt)) === d))
  const series = (sample: number[], fn: (ts: Task[], date: string) => number | null) =>
    demo.value ? sample : groups.map((ts, i) => fn(ts, dates[i]))
  const count = series(
    [5, 9, 6, 8, 12, 10, 14],
    (_, date) => tickets.value.filter((t) => day(Date.parse(t)) === date).length,
  )
  const speed = series([34, 40, 27, 31, 22, 25, 19], (ts) =>
    average(
      ts.flatMap((t) => {
        const wait = t.events.find((e) => e.type === 'WAITING_APPROVAL')
        const resume = wait && t.events.find((e) => e.sequence > wait.sequence && e.type === 'RESUMED')
        return resume
          ? [Math.max(0, Date.parse(resume.occurredAt) - Date.parse(wait!.occurredAt)) / 60000]
          : []
      }),
    ),
  )
  const intents = ['WARRANTY', 'REPAIR', 'REFUND', 'UNKNOWN']
  const dist = demo.value
    ? [38, 31, 18, 4]
    : intents.map((key) => groups.flat().filter((t) => (t.intent || 'UNKNOWN') === key).length)
  const success = series([85, 88, 96, 91, 94, 90, 98], (ts) => {
    const done = ts.filter((t) => ['SUCCEEDED', 'NEEDS_REVIEW', 'FAILED'].includes(t.status))
    return done.length ? (done.filter((t) => t.status === 'SUCCEEDED').length * 100) / done.length : null
  })
  const cost = series(
    [0.13, 0.09, 0.16, 0.23, 0.18, 0.11, 0.19],
    (ts) =>
      billing(
        ts.flatMap((t) => t.events),
        session.inputRate,
        session.outputRate,
      ).cost,
  )
  const duration = series([870, 790, 920, 680, 710, 800, 615], (ts) =>
    average(ts.filter((t) => t.events.length).map((t) => t.events.reduce((sum, e) => sum + e.durationMs, 0))),
  )
  return [
    { title: '工单量趋势', values: count, unit: '单', kind: 'line', names },
    { title: '审批时效', values: speed, unit: '分钟', kind: 'bar', names },
    { title: '意图分布', values: dist, unit: '次', kind: 'pie', names: intents.map(label) },
    { title: 'Agent 成功率', values: success, unit: '%', kind: 'line', names },
    { title: 'Token 成本估算', values: cost, unit: '元', kind: 'bar', names },
    { title: '平均节点累计耗时', values: duration, unit: 'ms', kind: 'line', names },
  ] as const
})
</script>
<template>
  <div class="page-heading">
    <div>
      <h1>数据看板</h1>
      <p>
        最近 7 日 · 上海时间 ·
        {{
          demo
            ? '模拟趋势，仅作图表示例'
            : '客户 7001 最近 ' + tasks.length + ' 个任务与 ' + tickets.length + ' 张工单的样本'
        }}
      </p>
    </div>
    <div class="quick-actions">
      <el-button @click="demo = !demo">{{ demo ? '返回真实样本' : '查看模拟图表' }}</el-button
      ><el-button v-if="!demo" :icon="Refresh" :loading="loading" @click="load">刷新</el-button>
    </div>
  </div>
  <el-alert
    v-if="demo"
    title="模拟数据 · 下方全部图表为演示样例"
    type="warning"
    :closable="false"
    class="notice"
  />
  <el-skeleton v-if="loading && !demo" class="panel" animated :rows="9" />
  <el-alert v-else-if="error && !demo" :title="error" type="error" :closable="false" />
  <template v-else>
    <div class="dashboard">
      <section v-for="c in charts" :key="c.title" class="panel">
        <div class="panel-heading">
          <h2>{{ c.title }}</h2>
          <small class="muted">{{ c.unit }}</small>
        </div>
        <Chart
          v-if="c.values.some((v) => v !== null) && (c.kind !== 'pie' || c.values.some(Boolean))"
          v-bind="c"
          :values="c.values.map((v) => (v === null ? null : +v.toFixed(6)))"
        />
        <div v-else class="chart empty">
          {{ c.title.includes('Token') ? '用量未上报或未配置单价' : '暂无符合条件的样本' }}
        </div>
      </section>
    </div>
    <p class="muted note">
      任务按创建日分组。成功率按终态任务中 SUCCEEDED
      占比计算，含无操作结案。审批时效取等待审批至恢复的时间差，包含消息延迟。节点累计耗时不含人工等待。Token
      单价可在执行记录中设置。
    </p>
  </template>
</template>

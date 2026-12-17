<script setup>
import { useSession } from './state'
import { consumeDeltas } from './stream'
import { streamTask } from './api.js'
const session = useSession()
const streaming = ref('')
let streamController
function openStream(id) {
  streamController?.abort()
  streaming.value = ''
  if (!id || import.meta.env.VITE_TASK_SSE !== '1') return
  const controller = new AbortController()
  streamController = controller
  streamTask(id, controller.signal)
    .then((response) =>
      consumeDeltas(response, (delta) => {
        if (!controller.signal.aborted) streaming.value += delta
      }),
    )
    .catch(() => {
      if (!controller.signal.aborted) streaming.value = ''
    })
}
import { computed, onUnmounted, ref, watch } from 'vue'
import { explainError, request, tasksPath } from './api.js'
import { label, time } from './labels.js'

const taskId = defineModel('taskId', { type: String, required: true })
const emit = defineEmits(['timeline'])
const samples = [
  ['查保修', '查询 SP2025120901 订单项4201的保修'],
  ['申请维修', '维修 SP2025120901 订单项4201 设备6101，故障：无法开机'],
  ['申请退款', '退款 SP2026121601 订单项47011'],
]
const terminal = new Set(['SUCCEEDED', 'FAILED', 'NEEDS_REVIEW'])
const inputFields = {
  REPAIR_DEVICE: ['deviceInstanceId', '设备'],
  FAULT_DETAILS: ['faultDescription', '故障描述'],
  REFUND_REASON: ['reason', '退款理由'],
}
const message = ref('')
const answer = ref('')
const task = ref(null)
const error = ref('')
const busy = ref(false)
const submittedWait = ref('')
const waiting = computed(() => task.value?.wait)
const refs = computed(() => task.value?.result?.refs || {})
const field = computed(() =>
  waiting.value?.kind === 'ORDER_INFO'
    ? waiting.value.data?.requiredFields?.[0] === 'orderItemId'
      ? ['orderItemId', '订单项']
      : ['orderNo', '订单号']
    : inputFields[waiting.value?.kind],
)
let pollingVersion = 0
let timer

watch(
  () => waiting.value?.waitId,
  () => {
    answer.value = ''
  },
)
watch(
  taskId,
  (id) => {
    openStream(id)
    startPolling()
  },
  { immediate: true },
)
onUnmounted(() => {
  streamController?.abort()
  pollingVersion++
  clearTimeout(timer)
})

function startPolling() {
  clearTimeout(timer)
  const version = ++pollingVersion
  const id = taskId.value
  async function poll() {
    try {
      const result = await request('customer', tasksPath + '/' + id)
      if (version !== pollingVersion) return
      task.value = result
      if (terminal.has(result.status)) {
        streamController?.abort()
        streaming.value = ''
      }
      if (!terminal.has(result.status)) timer = setTimeout(poll, 850)
    } catch (failure) {
      if (version === pollingVersion) error.value = explainError(failure)
    }
  }
  if (id) poll()
}

function refresh() {
  error.value = ''
  startPolling()
}

async function perform(action) {
  busy.value = true
  error.value = ''
  try {
    await action()
    startPolling()
  } catch (failure) {
    error.value = explainError(failure)
  } finally {
    busy.value = false
  }
}

function start() {
  return perform(async () => {
    const text = message.value.trim()
    const accepted = await request('customer', tasksPath, { message: text })
    session.messages[accepted.taskId] = [text]
    task.value = accepted
    taskId.value = accepted.taskId
    message.value = ''
    submittedWait.value = ''
  })
}

function supply() {
  return perform(async () => {
    const id = waiting.value.waitId
    const text = answer.value.trim()
    const prompt = waiting.value.prompt
    await request('customer', tasksPath + '/' + taskId.value + '/inputs', {
      waitId: id,
      input: { [field.value[0]]: answer.value.trim() },
    })
    ;(session.messages[taskId.value] ??= []).push(prompt, text)
    submittedWait.value = id
  })
}

function confirm(decision) {
  return perform(async () => {
    const { waitId, data } = waiting.value
    await request('customer', '/api/v1/repair-confirmations/' + data.confirmationId + '/decision', {
      draftVersion: data.draftVersion,
      decision,
    })
    submittedWait.value = waitId
  })
}
</script>

<template>
  <div class="page-heading">
    <div>
      <h1>客户咨询</h1>
      <p>查询保修、为指定设备申请维修或提交退款申请。</p>
    </div>
    <el-tag effect="plain">客户 7001</el-tag>
  </div>
  <el-alert v-if="error" :title="error" type="error" :closable="false" class="notice" />
  <div class="chat panel">
    <section aria-live="polite" aria-label="当前咨询">
      <div class="panel-heading">
        <h2>当前咨询</h2>
        <el-tag v-if="task" effect="light">{{ label(task.status) }}</el-tag>
      </div>
      <div
        v-for="(text, i) in session.messages[taskId]"
        :key="i"
        class="message"
        :class="{ mine: i % 2 === 0 }"
      >
        {{ text }}
      </div>
      <div v-if="streaming" class="message">{{ streaming }}</div>
      <div v-if="!taskId" class="welcome">
        <div class="assistant-mark">SP</div>
        <h2>今天需要什么帮助？</h2>
        <p class="muted">输入订单号和问题，或选择下方示例开始咨询。</p>
      </div>
      <template v-else>
        <div class="quick-actions">
          <el-button text @click="refresh">刷新状态</el-button>
          <el-button text @click="emit('timeline', taskId)">查看执行记录</el-button>
        </div>
        <p v-if="!task" class="muted">正在读取任务…</p>
        <p v-if="task?.traceId" class="trace">
          Trace ID <code>{{ task.traceId }}</code>
        </p>
      </template>
      <div v-if="task && ['RUNNING', 'QUEUED'].includes(task.status)" class="message">正在处理你的咨询…</div>
      <div v-if="waiting" class="well">
        <h3>{{ waiting.prompt }}</h3>
        <p v-if="submittedWait === waiting.waitId" class="muted">已提交，等待 Agent 继续处理。</p>
        <template v-else-if="waiting.kind === 'REPAIR_CONFIRMATION'">
          <dl class="facts">
            <dt>商品</dt>
            <dd>{{ waiting.data.product.productName }}（{{ waiting.data.product.model }}）</dd>
            <dt>设备 SN</dt>
            <dd>{{ waiting.data.device.serialNumber }}</dd>
            <dt>故障摘要</dt>
            <dd>{{ waiting.data.faultSummary }}</dd>
            <dt>{{ waiting.data.recommendation?.includes('处理建议') ? '故障分析' : '处理建议' }}</dt>
            <dd class="multiline">{{ waiting.data.recommendation }}</dd>
            <dt>草稿有效至</dt>
            <dd>{{ time(waiting.data.expiresAt) }}</dd>
          </dl>
          <div class="quick-actions">
            <el-button type="primary" :loading="busy" @click="confirm('CONFIRMED')">确认创建工单</el-button>
            <el-button :disabled="busy" @click="confirm('DECLINED')">拒绝草稿</el-button>
          </div>
        </template>
        <template v-else-if="waiting.kind === 'REFUND_APPROVAL'">
          <dl class="facts">
            <dt>退款申请</dt>
            <dd>{{ waiting.data.applicationNo }}</dd>
            <dt>当前状态</dt>
            <dd>{{ label(waiting.data.status) }}</dd>
          </dl>
        </template>
        <form v-else-if="field" class="stack" @submit.prevent="supply">
          <label for="followup">{{ field[1] }}</label>
          <el-select
            v-if="waiting.data.items || waiting.data.devices"
            id="followup"
            v-model="answer"
            :placeholder="'请选择' + field[1]"
          >
            <el-option
              v-for="item in waiting.data.items || waiting.data.devices"
              :key="item.orderItemId || item.deviceInstanceId"
              :value="item.orderItemId || item.deviceInstanceId"
              :label="item.productName ? item.productName + ' · ' + item.orderItemId : item.serialNumber"
            />
          </el-select>
          <el-input v-else id="followup" v-model="answer" :maxlength="field[0] === 'orderNo' ? 32 : 1000" />
          <div>
            <el-button type="primary" native-type="submit" :loading="busy" :disabled="!answer.trim()"
              >提交补充信息</el-button
            >
          </div>
        </form>
      </div>
      <div v-if="task?.result" class="well">
        <h3>{{ task.result.message }}</h3>
        <dl class="facts">
          <template v-if="refs.warrantyStatus">
            <dt>保修结论</dt>
            <dd>{{ label(refs.warrantyStatus) }}</dd>
            <dt>判断日期</dt>
            <dd>{{ refs.evaluatedOn }}</dd>
            <dt>保修到期</dt>
            <dd>{{ refs.expiresOn || '—' }}</dd>
          </template>
          <template v-if="refs.ticketNo"
            ><dt>工单编号</dt>
            <dd>{{ refs.ticketNo }}</dd></template
          >
          <template v-if="refs.applicationNo"
            ><dt>退款申请</dt>
            <dd>{{ refs.applicationNo }}</dd></template
          >
          <template v-if="refs.refundStatus"
            ><dt>审批结果</dt>
            <dd>{{ label(refs.refundStatus) }}</dd></template
          >
          <template v-if="refs.policyRefs?.length">
            <dt>政策依据</dt>
            <dd v-for="policy in refs.policyRefs" :key="policy.sourceRef">
              {{ policy.sourceRef }} v{{ policy.version }}
            </dd>
          </template>
        </dl>
        <p v-for="flag in task.result.flags" :key="flag" class="warning">{{ label(flag) }}</p>
      </div>
      <p v-if="task?.reasonCode" class="trace">
        原因码 <code>{{ task.reasonCode }}</code>
      </p>
    </section>
    <section class="composer" aria-label="新建咨询">
      <div class="quick-actions">
        <el-button v-for="[name, text] in samples" :key="name" @click="message = text">{{ name }}</el-button>
      </div>
      <form class="stack" @submit.prevent="start">
        <label for="message">咨询内容</label>
        <el-input
          id="message"
          v-model="message"
          type="textarea"
          :rows="2"
          @keydown.ctrl.enter.prevent="!busy && message.trim() && start()"
          maxlength="2000"
          show-word-limit
          placeholder="例如：帮我查一下订单 SP2025120901 的保修"
        />
        <div>
          <el-button type="primary" native-type="submit" :loading="busy" :disabled="!message.trim()"
            >提交咨询</el-button
          >
        </div>
      </form>
    </section>
  </div>
</template>

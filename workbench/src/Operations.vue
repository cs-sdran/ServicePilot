<script setup>
import { computed, onMounted, ref } from 'vue'
import { explainError, refundsPath, repairsPath, request } from './api.js'
import { label, time } from './labels.js'

const props = defineProps({ mode: { type: String, required: true } })
const refunds = computed(() => props.mode === 'refunds')
const path = computed(() => (refunds.value ? refundsPath : repairsPath))
const role = computed(() => (refunds.value ? 'supervisor' : 'support'))
const items = ref([])
const cursor = ref('')
const selected = ref(null)
const error = ref('')
const loading = ref(false)
const decision = ref('APPROVED')
const reason = ref('')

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

async function load(next = false) {
  const query = new URLSearchParams({ limit: '20' })
  if (refunds.value) query.set('status', 'PENDING_APPROVAL')
  if (next) query.set('cursor', cursor.value)
  const result = await request(role.value, path.value + '?' + query.toString())
  items.value = next ? [...items.value, ...result.items] : result.items
  cursor.value = result.nextCursor
}

function open(id) {
  return run(async () => {
    selected.value = await request(role.value, path.value + '/' + id)
    reason.value = ''
    decision.value = 'APPROVED'
  })
}

function submit() {
  return run(async () => {
    const reference = path.value + '/' + selected.value.applicationId
    await request(role.value, reference + '/decisions', {
      decision: decision.value,
      reason: reason.value.trim(),
    })
    selected.value = await request(role.value, reference)
    await load()
  })
}

onMounted(() => run(load))
</script>

<template>
  <div class="page-heading">
    <div>
      <h1>{{ refunds ? '退款审批' : '维修工单' }}</h1>
      <p>
        {{
          refunds
            ? '核对整条订单明细的退款申请，填写理由并提交审批结果。'
            : '查看客户 7001 的维修工单及处理历史。'
        }}
      </p>
    </div>
    <el-tag effect="plain">{{ refunds ? '主管 7401' : '售后 7201' }}</el-tag>
  </div>
  <el-alert v-if="error" :title="error" type="error" :closable="false" class="notice" />
  <div class="columns operations">
    <section class="panel">
      <div class="panel-heading">
        <h2>{{ refunds ? '待审批申请' : '工单列表' }}</h2>
        <el-button :loading="loading" @click="run(load)">刷新</el-button>
      </div>
      <p v-if="!items.length" class="empty">
        {{ loading ? '正在读取…' : refunds ? '暂无待审批申请' : '暂无维修工单' }}
      </p>
      <ul v-else class="entries">
        <li v-for="item in items" :key="item.applicationId || item.ticketNo">
          <button type="button" :disabled="loading" @click="open(item.applicationId || item.ticketNo)">
            <span
              ><strong>{{ item.applicationNo || item.ticketNo }}</strong>
              <small
                >订单项 {{ item.orderItemId }} · {{ time(item.createdAt || item.updatedAt) }}</small
              ></span
            >
            <el-tag effect="light">{{ label(item.status) }}</el-tag>
          </button>
        </li>
      </ul>
      <el-button v-if="cursor" :loading="loading" @click="run(() => load(true))">加载更多</el-button>
    </section>
    <section class="panel">
      <div class="panel-heading">
        <h2>{{ refunds ? '申请详情' : '工单详情' }}</h2>
        <el-tag v-if="selected" effect="light">{{ label(selected.status) }}</el-tag>
      </div>
      <p v-if="!selected" class="empty">从列表选择一条记录查看详情。</p>
      <template v-else-if="refunds">
        <dl class="facts">
          <dt>申请编号</dt>
          <dd>{{ selected.applicationNo }}</dd>
          <dt>订单项</dt>
          <dd>{{ selected.orderItemId }}</dd>
          <dt>申请数量</dt>
          <dd>{{ selected.requestedQuantity }}</dd>
          <dt>签收时间</dt>
          <dd>{{ time(selected.deliveredAt) }}</dd>
          <dt>资格截止</dt>
          <dd>{{ time(selected.eligibleUntil) }}</dd>
          <dt>申请理由</dt>
          <dd>{{ selected.reason }}</dd>
        </dl>
        <p class="muted">审批通过仅记录业务审批结果。</p>
        <form v-if="selected.status === 'PENDING_APPROVAL'" class="stack well" @submit.prevent="submit">
          <label for="decision">审批结果</label>
          <el-select id="decision" v-model="decision">
            <el-option label="通过" value="APPROVED" /><el-option label="拒绝" value="REJECTED" />
          </el-select>
          <label for="reason">审批理由</label>
          <el-input id="reason" v-model="reason" type="textarea" maxlength="1000" :rows="3" />
          <div>
            <el-button type="primary" native-type="submit" :loading="loading" :disabled="!reason.trim()"
              >提交审批决定</el-button
            >
          </div>
        </form>
        <dl v-else-if="selected.approval" class="facts">
          <dt>审批人</dt>
          <dd>{{ selected.approval.approverUserId }}</dd>
          <dt>审批时间</dt>
          <dd>{{ time(selected.approval.decidedAt) }}</dd>
          <dt>审批理由</dt>
          <dd>{{ selected.approval.reason }}</dd>
        </dl>
      </template>
      <template v-else>
        <dl class="facts">
          <dt>工单编号</dt>
          <dd>{{ selected.ticketNo }}</dd>
          <dt>订单</dt>
          <dd>{{ selected.orderNo }} · 订单项 {{ selected.orderItemId }}</dd>
          <dt>设备 SN</dt>
          <dd>{{ selected.serialNumber }}</dd>
          <dt>故障摘要</dt>
          <dd>{{ selected.faultSummary }}</dd>
          <dt>处理建议</dt>
          <dd class="multiline">{{ selected.recommendation || '—' }}</dd>
          <dt>创建时间</dt>
          <dd>{{ time(selected.createdAt) }}</dd>
        </dl>
        <h3>操作历史</h3>
        <ul class="history">
          <li v-for="(action, index) in selected.actions" :key="index">
            {{ action.actionCode }} · {{ label(action.toStatus) }} · {{ time(action.actedAt) }}
          </li>
        </ul>
      </template>
    </section>
  </div>
</template>

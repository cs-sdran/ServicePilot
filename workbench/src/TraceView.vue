<script setup lang="ts">
import { computed } from 'vue'
import { useSession } from './state'
import { billing, type AgentEvent } from './metrics'
const props = defineProps<{ events: AgentEvent[] }>()
const store = useSession()
const spans = computed(() => {
  const ends = props.events.map((e) => Date.parse(e.occurredAt))
  const starts = ends.map((v, i) => v - props.events[i].durationMs)
  const origin = Math.min(...starts)
  const width = Math.max(1, Math.max(...ends) - origin)
  return props.events.map((e, i) => ({
    ...e,
    left: (100 * (starts[i] - origin)) / width,
    size: (100 * e.durationMs) / width,
  }))
})
const bill = computed(() => billing(props.events, store.inputRate, store.outputRate))
</script>
<template>
  <section class="trace-view">
    <h3>节点流转</h3>
    <div class="flow" aria-label="按已加载事件顺序展示节点">
      <span v-for="e in events" :key="e.sequence" :class="{ failed: e.errorCode }"
        >#{{ e.sequence }} · {{ e.node }}</span
      >
    </div>
    <h3>Trace 瀑布图</h3>
    <div
      v-for="e in spans"
      :key="e.sequence"
      class="span-row"
      :title="e.node + ' · ' + e.spanId + ' · ' + e.status"
    >
      <small>#{{ e.sequence }} {{ e.node }}</small>
      <div class="bar">
        <i :style="{ left: e.left + '%', width: e.size + '%' }" :class="{ failed: e.errorCode }"></i>
      </div>
      <small>{{ e.durationMs }} ms</small>
    </div>
    <p class="muted note">仅显示已加载的事件节点。按事件时间减去耗时估算起点，短事件最少显示 3 px。</p>
    <details>
      <summary>
        Token {{ bill.tokens ?? '未上报' }} ·
        {{ bill.cost === null ? '成本不可用' : '估算 ¥' + bill.cost.toFixed(6) }}
      </summary>
      <div class="filters">
        <label
          >输入（元 / 百万 Token）<el-input
            v-model.number="store.inputRate"
            type="number"
            min="0"
            step="0.01" /></label
        ><label
          >输出（元 / 百万 Token）<el-input
            v-model.number="store.outputRate"
            type="number"
            min="0"
            step="0.01"
        /></label>
      </div>
      <small>仅计入已上报用量，使用本次会话的统一估算单价，不含缓存优惠。</small>
    </details>
  </section>
</template>

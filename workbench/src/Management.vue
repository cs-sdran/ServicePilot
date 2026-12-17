<script setup lang="ts">
import { computed, ref, watch, onMounted } from 'vue'
import { Plus, Refresh, Search } from '@element-plus/icons-vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { resources, type Resource } from './router'
import { type Row, useSession } from './state'
import {
  fields,
  liveResources,
  seed,
  readLive,
  saveLive,
  toggleLive,
  validate,
  lookupCustomer,
  orderDetails,
} from './catalog'
import { explainError } from './api.js'
import { time } from './labels.js'

const { resource: k } = defineProps<{ resource: Resource }>()
const session = useSession()
const live = ref(liveResources.includes(k)),
  loading = ref(false),
  busy = ref(false),
  error = ref('')
const page = ref(1),
  term = ref(''),
  status = ref(''),
  records = ref<Row[]>([])
const editing = ref<Row>(),
  form = ref<Row>({}),
  visible = ref(false),
  invalid = ref('')
const detail = ref<Row[]>([]),
  order = ref('')
const names: Row = {
  PLACED: '已下单',
  ACTIVE: '启用',
  INACTIVE: '停用',
  SIGNED: '已签收',
  PENDING_SIGNATURE: '待签收',
  CANCELLED: '已取消',
  PARTIALLY_SIGNED: '部分签收',
}
const input = computed(() => fields(k, live.value, !!editing.value))
const columns = computed(() =>
  live.value && k === 'orders'
    ? [
        ['orderNo', '订单号'],
        ['placedAt', '下单时间'],
      ]
    : [
        ...(live.value && k === 'products' ? [['productId', '商品 ID']] : []),
        ...fields(k, false, false).filter((f) => f[0] !== 'body'),
      ],
)
const filtered = computed(() =>
  records.value.filter(
    (r) =>
      (!status.value || r.status === status.value) &&
      Object.values(r).join(' ').toLowerCase().includes(term.value.toLowerCase().trim()),
  ),
)
const current = computed(() => filtered.value.slice((page.value - 1) * 5, page.value * 5))
watch([term, status], () => (page.value = 1))
function reset() {
  term.value = ''
  status.value = ''
  page.value = 1
}
async function load() {
  loading.value = true
  error.value = ''
  records.value = []
  try {
    records.value = live.value ? await readLive(k) : (session.samples[k] ??= seed(k))
    page.value = Math.max(1, Math.min(page.value, Math.ceil(filtered.value.length / 5)))
  } catch (e) {
    error.value = explainError(e)
  } finally {
    loading.value = false
  }
}
const number = ref(''),
  found = ref<Row>(),
  lookupError = ref('')
async function lookup() {
  if (!number.value.trim() || busy.value) return
  found.value = undefined
  lookupError.value = ''
  busy.value = true
  try {
    found.value = await lookupCustomer(number.value.trim())
  } catch (e) {
    lookupError.value = explainError(e)
  } finally {
    busy.value = false
  }
}
function switchMode() {
  found.value = undefined
  lookupError.value = ''
  number.value = ''
  live.value = !live.value
  reset()
  load()
}
function open(r?: Row) {
  editing.value = r
  invalid.value = ''
  visible.value = true
  form.value = Object.fromEntries(input.value.map(([key]) => [key, r?.[key] || '']))
}
async function save() {
  if (busy.value) return
  const body = Object.fromEntries(Object.entries(form.value).map(([key, value]) => [key, value.trim()]))
  invalid.value = validate(input.value, body)
  if (invalid.value) return
  busy.value = true
  try {
    if (live.value) {
      const result = await saveLive(k, body, editing.value)
      if (k === 'customers') {
        found.value = undefined
        lookupError.value = ''
        if (!editing.value) {
          number.value = result.customerNo
          found.value = result
        }
      }
    } else {
      const rows = session.samples[k],
        key = input.value[0][0]
      if (
        rows.some(
          (r) =>
            r.id !== editing.value?.id &&
            r[key].toUpperCase() === body[key].toUpperCase() &&
            r.version === body.version,
        )
      ) {
        invalid.value = '编号或版本已存在'
        return
      }
      if (editing.value) Object.assign(editing.value, body)
      else rows.unshift({ ...body, status: 'ACTIVE', id: crypto.randomUUID() })
    }
    visible.value = false
    reset()
    await load()
    ElMessage.success(live.value ? '已提交至 Java' : '已保存至模拟区')
  } catch (e) {
    invalid.value = explainError(e)
  } finally {
    busy.value = false
  }
}
async function change(row: Row, remove = false) {
  const verb = remove ? '删除' : row.status === 'ACTIVE' ? '停用' : '启用'
  const id = row.sku || row.orderNo || row.customerNo || row.code
  try {
    await ElMessageBox.confirm(
      '确认' + verb + ' ' + id + '？' + (live.value ? '此操作将修改业务数据。' : '仅影响模拟区。'),
      '确认操作',
      { confirmButtonText: '确认' + verb, cancelButtonText: '取消', type: 'warning' },
    )
  } catch {
    return
  }
  busy.value = true
  try {
    if (live.value) await toggleLive(k, row)
    else if (remove) session.samples[k] = session.samples[k].filter((r) => r.id !== row.id)
    else row.status = row.status === 'ACTIVE' ? 'INACTIVE' : 'ACTIVE'
    await load()
  } catch (e) {
    error.value = explainError(e)
  } finally {
    busy.value = false
  }
}
async function inspect(row: Row) {
  busy.value = true
  error.value = ''
  try {
    detail.value = (await orderDetails(row.orderNo)).items
    order.value = row.orderNo
  } catch (e) {
    error.value = explainError(e)
  } finally {
    busy.value = false
  }
}
const descriptions: Record<string, string> = {
  products: '在售商品 · 写入需单独授权，停用后会移出在售列表',
  orders: '客户 7001 的订单 · 由售后代录单件或多件同款商品',
  customers: '售后 7201 当前获授权的客户档案',
}
onMounted(load)
</script>
<template>
  <div class="page-heading">
    <div>
      <h1>{{ resources[k] }}</h1>
      <p>{{ live ? descriptions[k] : '模拟数据仅在本次登录期间保存，不会变更业务、政策或检索结果。' }}</p>
    </div>
    <el-button type="primary" :icon="Plus" :disabled="loading || busy" @click="open()">新增</el-button>
  </div>
  <section class="panel">
    <div class="panel-heading">
      <div class="quick-actions">
        <el-tag :type="live ? 'success' : 'warning'">{{ live ? 'Java 数据' : '模拟数据' }}</el-tag>
        <el-button v-if="liveResources.includes(k)" text :disabled="loading || busy" @click="switchMode">{{
          live ? '进入模拟区' : '返回业务数据'
        }}</el-button>
      </div>
      <el-button :icon="Refresh" :loading="loading" :disabled="busy" @click="load">刷新</el-button>
    </div>
    <div v-if="live && k === 'customers'" class="well">
      <strong>全局客户目录 · 查询和新增需独立授权</strong>
      <form class="quick-actions" @submit.prevent="lookup">
        <el-input
          aria-label="完整客户编号"
          placeholder="输入完整客户编号"
          v-model="number"
          maxlength="32"
          :disabled="busy"
          @input="found = undefined"
        />
        <el-button native-type="submit" :disabled="busy || !number.trim()">查询档案</el-button>
      </form>
      <p v-if="found" role="status">
        {{ found.customerNo }} · {{ found.displayName }} · {{ names[found.status] || found.status }}
      </p>
      <el-alert v-if="lookupError" type="error" :title="lookupError" :closable="false" />
      <p>下表仅显示当前授权客户，查询目录不会切换服务对象。</p>
    </div>
    <div class="filters">
      <el-input
        v-model="term"
        :prefix-icon="Search"
        clearable
        placeholder="搜索编号、名称或型号"
        aria-label="关键词"
      />
      <el-select v-model="status" clearable placeholder="全部状态" aria-label="按状态筛选"
        ><el-option
          v-for="s in new Set(records.map((r) => r.status))"
          :key="s"
          :value="s"
          :label="names[s] || s"
      /></el-select>
      <el-button @click="reset">重置</el-button>
    </div>
    <el-alert v-if="error" type="error" :title="error" :closable="false" />
    <el-skeleton v-else-if="loading" animated :rows="5" />
    <template v-else>
      <div class="tablewrap">
        <table :aria-label="resources[k]">
          <thead>
            <tr>
              <th v-for="c in columns" :key="c[0]">{{ c[1] }}</th>
              <th>状态</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="r in current" :key="r.id || r.productId || r.orderNo || r.customerNo">
              <td v-for="c in columns" :key="c[0]">{{ c[0] === 'placedAt' ? time(r.placedAt) : r[c[0]] }}</td>
              <td>
                <el-tag :type="['INACTIVE', 'CANCELLED'].includes(r.status) ? 'info' : 'success'">{{
                  names[r.status] || r.status
                }}</el-tag>
              </td>
              <td>
                <el-button
                  v-if="live && k === 'orders'"
                  link
                  type="primary"
                  :disabled="busy"
                  @click="inspect(r)"
                  >查看明细</el-button
                >
                <template v-else
                  ><el-button link type="primary" :disabled="busy" @click="open(r)">编辑</el-button>
                  <el-button link :disabled="busy" @click="change(r)">{{
                    r.status === 'ACTIVE' ? '停用' : '启用'
                  }}</el-button>
                  <el-button v-if="!live" link type="danger" :disabled="busy" @click="change(r, true)"
                    >删除</el-button
                  ></template
                >
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <p v-if="!current.length" class="empty" role="status">没有符合条件的记录</p>
      <footer class="pages">
        <small
          >共 {{ filtered.length }} 条{{ live && records.length >= 200 ? ' · 仅筛选前 200 条' : '' }}</small
        ><el-pagination
          v-model:current-page="page"
          :page-size="5"
          :total="filtered.length"
          layout="prev, pager, next"
          :pager-count="5"
        />
      </footer>
    </template>
  </section>
  <el-dialog
    v-model="visible"
    :title="(editing ? '编辑' : '新增') + ' · ' + resources[k]"
    width="min(460px,92vw)"
    :close-on-click-modal="false"
    :close-on-press-escape="!busy"
    :show-close="!busy"
  >
    <form class="stack" @submit.prevent="save">
      <template v-for="[key, name, max, type] in input" :key="key">
        <label :for="'field-' + key">{{ name }}</label>
        <el-select v-if="Array.isArray(type)" :id="'field-' + key" v-model="form[key]"
          ><el-option v-for="o in type" :key="o" :value="o"
        /></el-select>
        <el-input
          v-else
          :id="'field-' + key"
          v-model="form[key]"
          :type="type === 'text' ? 'textarea' : type === 'date' ? 'date' : 'text'"
          :rows="6"
          :maxlength="type === 'integer' ? 8 : max"
        />
      </template>
      <el-alert v-if="invalid" :title="invalid" type="error" :closable="false" />
      <div class="quick-actions">
        <el-button :disabled="busy" @click="visible = false">取消</el-button
        ><el-button native-type="submit" type="primary" :loading="busy">{{
          live ? '提交保存' : '保存模拟数据'
        }}</el-button>
      </div>
    </form></el-dialog
  >
  <el-dialog :model-value="!!order" :title="'订单 ' + order" width="min(560px,92vw)" @close="order = ''">
    <article v-for="line in detail" :key="line.orderItemId" class="well">
      {{ line.productName }} · {{ line.model }} × {{ line.quantity }}
      <p>
        明细 {{ line.orderItemId }} · {{ names[line.status] || line.status }} · 签收
        {{ line.signedOn || '—' }}
      </p>
    </article>
  </el-dialog>
</template>

import { request } from './api.js'
import type { Resource } from './router'
import type { Row } from './state'

export type Field = [string, string, number, ('integer' | 'text' | 'date' | string[])?]
const base: Record<Resource, Field[]> = {
  products: [
    ['sku', 'SKU', 64],
    ['name', '商品名称', 150],
    ['model', '型号', 64],
  ],
  orders: [
    ['orderNo', '订单号', 32],
    ['productId', '商品 ID', 20],
    ['quantity', '数量', 65535, 'integer'],
  ],
  customers: [
    ['customerNo', '客户编号', 32],
    ['displayName', '客户姓名', 64],
  ],
  warranty: [
    ['code', '规则编号', 48],
    ['model', '适用型号', 64],
    ['months', '保修月数', 1200, 'integer'],
    ['version', '版本', 99999, 'integer'],
    ['from', '生效日期', 10, 'date'],
  ],
  policies: [
    ['code', '政策编号', 48],
    ['model', '适用型号', 64],
    ['days', '退款天数', 365, 'integer'],
    ['version', '版本', 99999, 'integer'],
    ['from', '生效日期', 10, 'date'],
  ],
  knowledge: [
    ['code', '文档编号', 48],
    ['title', '文档标题', 100],
    ['kind', '分类', 10, ['故障案例', '操作手册', '政策说明']],
    ['model', '适用型号', 64],
    ['body', '文档正文', 5000, 'text'],
  ],
}
export const liveResources = ['products', 'orders', 'customers']
export function fields(kind: Resource, live: boolean, editing: boolean): Field[] {
  if (live && editing && kind === 'customers') return [base.customers[1]]
  if (live && kind === 'orders') return base.orders.slice(1)
  if (live && editing && kind === 'products') return base.products.slice(1)
  return base[kind]
}
export function validate(list: Field[], row: Row) {
  for (const [k, name, max, type] of list) {
    const val = row[k]?.trim()
    if (!val) return '请填写' + name
    if (type === 'integer') {
      if (!/^[1-9]\d*$/.test(val) || Number(val) > max) return name + '应为 1 至 ' + max + ' 的整数'
    } else if (val.length > max) return name + '长度不能超过 ' + max
    if (k === 'productId' && (!/^[1-9]\d{0,19}$/.test(val) || BigInt(val) > 18446744073709551615n))
      return '商品 ID 必须为有效正整数'
    if (
      type === 'date' &&
      (!/^\d{4}-\d\d-\d\d$/.test(val) ||
        isNaN(Date.parse(val)) ||
        new Date(val).toISOString().slice(0, 10) !== val)
    )
      return '请填写有效日期'
  }
  return ''
}

// TODO Java 缺全局客户列表、政策、语料和部分修改/删除接口。沙盒仅使用当前登录会话。
export function seed(kind: Resource): Row[] {
  const names = ['轻薄笔记本', '无线鼠标', '机械键盘', '办公显示器', '固态硬盘', '蓝牙耳机']
  const models = ['DEMO-14', 'DEMO-MOUSE', 'DEMO-KEYBOARD', 'DEMO-MONITOR', 'DEMO-SSD', 'DEMO-AUDIO']
  return names.map((name, i) => {
    const model = models[i],
      code = 'SIM-00' + (i + 1)
    const sample: Record<Resource, Row> = {
      products: { sku: code, name, model },
      orders: { orderNo: 'SP-SIM-00' + (i + 1), productId: String(81 + i), quantity: String((i % 3) + 1) },
      customers: {
        customerNo: code,
        displayName: ['陈先生', '李女士', '王先生', '周女士', '吴女士', '张先生'][i],
      },
      warranty: { code: 'W-' + code, model, months: '12', version: '1', from: '2025-01-01' },
      policies: { code: 'R-' + code, model, days: '7', version: '1', from: '2025-01-01' },
      knowledge: {
        code,
        title: name + ['无法启动', '指针卡顿', '重复输入', '无信号', '写入变慢', '麦克风无声'][i],
        kind: '故障案例',
        model,
        body: [
          '核实电源指示灯状态与适配器连接。',
          '检查接收器和使用表面。',
          '对比其他按键的回弹。',
          '核对输入源和视频线。',
          '记录空闲容量和拷贝速度。',
          '检查输入电平与麦克风权限。',
        ][i],
      },
    }
    return { ...sample[kind], id: code, status: i === 5 ? 'INACTIVE' : 'ACTIVE' }
  })
}
const catalog = '/api/v1/support/catalog/products',
  customer = '/api/v1/support/customers/current'
export async function readLive(kind: Resource): Promise<Row[]> {
  if (kind === 'customers') return [await request('support', customer, undefined)]
  const orders = kind === 'orders'
  const endpoint = orders ? '/api/v1/orders' : '/api/v1/support/products/available'
  const result: Row[] = []
  let cursor = ''
  // Cursor API has no total or arbitrary offsets. Bound the local filter window.
  do {
    const page = await request(
      orders ? 'customer' : 'support',
      endpoint + '?limit=20' + (cursor ? '&cursor=' + encodeURIComponent(cursor) : ''),
      undefined,
    )
    result.push(...page.items)
    cursor = page.nextCursor
  } while (cursor && result.length < 200)
  return result.map((r) => ({ ...r, status: r.status || 'ACTIVE' }))
}
export function saveLive(kind: Resource, body: Row, previous?: Row) {
  switch (kind) {
    case 'orders':
      return request('support', '/api/v1/support/orders', {
        items: [{ productId: body.productId, quantity: Number(body.quantity) }],
      })
    case 'customers':
      return previous ? request('support', customer, body, 'PATCH') : request('support', directory, body)
    case 'products':
      return previous
        ? request('support', catalog + '/' + previous.productId, body, 'PATCH')
        : request('support', catalog, body)
    default:
      throw new Error('当前资源未接入 Java')
  }
}
export function toggleLive(kind: Resource, row: Row) {
  if (kind !== 'products' && kind !== 'customers') throw new Error('不支持变更此状态')
  const path = kind === 'products' ? catalog + '/' + row.productId : customer
  return request(
    'support',
    path + '/status',
    { status: row.status === 'ACTIVE' ? 'INACTIVE' : 'ACTIVE' },
    'PATCH',
  )
}
export function orderDetails(orderNo: string) {
  return request('customer', '/api/v1/orders/' + encodeURIComponent(orderNo), undefined)
}

const directory = '/api/v1/support/admin/customers'
export async function lookupCustomer(number: string): Promise<Row> {
  return request('support', directory + '?customerNo=' + encodeURIComponent(number), undefined)
}

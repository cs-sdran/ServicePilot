const sessions = new Map()
const attempts = new Map()
let accessCode = ''
export const tasksPath = '/api/v1/agent/tasks'
export const repairsPath = '/api/v1/repair-tickets'
export const refundsPath = '/api/v1/refund-applications'

export async function unlock(code) {
  accessCode = code
  try {
    await tokenFor('customer')
  } catch (error) {
    lock()
    throw error
  }
}

export function lock() {
  accessCode = ''
  sessions.clear()
  attempts.clear()
}

async function tokenFor(role) {
  const current = sessions.get(role)
  if (current?.expiry > Date.now() + 5000) return current.token
  if (!accessCode) throw new Error('请先登录演示工作台')
  const response = await fetch('/demo/session', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ role, code: accessCode }),
    signal: AbortSignal.timeout(10000),
  })
  const result = await response.json()
  if (!response.ok) throw new Error(response.status === 401 ? '演示访问码无效' : '演示登录服务暂不可用')
  sessions.set(role, { token: result.token, expiry: Date.now() + result.expiresIn * 1000 })
  return result.token
}

export async function request(role, path, data, method = data === undefined ? 'GET' : 'POST') {
  const headers = { Accept: 'application/json' }
  const body = data === undefined ? undefined : JSON.stringify(data)
  const attempt = body && method + ' ' + role + ' ' + path + ' ' + body
  if (body) {
    headers['Content-Type'] = 'application/json'
    if (!attempts.has(attempt)) attempts.set(attempt, crypto.randomUUID())
    headers['Idempotency-Key'] = attempts.get(attempt)
  }
  for (let authRetry = 0; authRetry < 2; authRetry++) {
    headers.Authorization = 'Bearer ' + await tokenFor(role)
    const response = await fetch(path, {
      method, body, headers, signal: AbortSignal.timeout(10000),
    })
    const result = await response.json()
    if (response.status === 401 && authRetry === 0) {
      sessions.delete(role)
      continue
    }
    if (attempt && (response.ok || (response.status >= 400 && response.status < 500))) attempts.delete(attempt)
    if (!response.ok) {
      const trace = response.headers.get('x-trace-id')
      throw new Error([result.message || '请求失败', result.code, trace && 'Trace ' + trace].filter(Boolean).join(' · '))
    }
    return result
  }
}

export async function streamTask(id, signal) {
  return fetch(tasksPath + '/' + encodeURIComponent(id) + '/stream', {
    headers: { Accept: 'text/event-stream', Authorization: 'Bearer ' + await tokenFor('customer') },
    signal, redirect:'error'
  })
}

export function explainError(error) {
  if (error.name === 'TimeoutError') return '请求超时。若刚提交了操作，可用相同内容重试。'
  return error.message
}

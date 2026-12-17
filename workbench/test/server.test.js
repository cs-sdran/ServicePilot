import assert from 'node:assert/strict'
import { createServer } from 'node:http'
import { test } from 'node:test'
import { workbench } from '../server.mjs'

async function listening(server, t) {
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve))
  t.after(() => new Promise(resolve => server.close(resolve)))
  return 'http://127.0.0.1:' + server.address().port
}

test('网关转发公开 API 的凭证、幂等键和 Trace 回执，并阻止内部路径', async (t) => {
  const calls = []
  const mock = createServer(async (request, response) => {
    const chunks = []
    for await (const chunk of request) chunks.push(chunk)
    calls.push({ path: request.url, headers: request.headers, body: Buffer.concat(chunks).toString() })
    response.writeHead(202, { 'Content-Type': 'application/json', 'X-Trace-Id': 'example-trace', 'Idempotency-Replayed': 'true' })
    response.end('{"status":"QUEUED"}')
  })
  const javaUrl = await listening(mock, t)
  const base = await listening(workbench({ javaUrl, code: 'a'.repeat(24), privateDirectory: '.' }), t)
  const accepted = await fetch(base + '/api/v1/agent/tasks', {
    method: 'POST', headers: { Authorization: 'Bearer sample', 'Idempotency-Key': 'retry-key', 'Content-Type': 'application/json' },
    body: '{"message":"demo"}',
  })
  assert.equal(accepted.status, 202)
  assert.equal(accepted.headers.get('x-trace-id'), 'example-trace')
  assert.equal(accepted.headers.get('idempotency-replayed'), 'true')
  assert.deepEqual(await accepted.json(), { status: 'QUEUED' })
  assert.equal(calls[0].headers.authorization, 'Bearer sample')
  assert.equal(calls[0].headers['idempotency-key'], 'retry-key')
  assert.equal(calls[0].body, '{"message":"demo"}')
  assert.equal((await fetch(base + '/internal/v1/orders/demo')).status, 404)
  assert.equal((await fetch(base + '/api/v1/agent/tasks', { headers: { Origin: 'https://other.example' } })).status, 403)
  assert.equal(calls.length, 1)
})

test('演示用户无法签发服务凭证，访问码错误时拒绝登录', async (t) => {
  const code = 'b'.repeat(24)
  const base = await listening(workbench({ javaUrl: 'http://127.0.0.1:1', code, privateDirectory: '.' }), t)
  for (const input of [{ role: 'worker', code }, { role: 'customer', code: 'bad' }]) {
    const response = await fetch(base + '/demo/session', { method: 'POST', body: JSON.stringify(input) })
    assert.equal(response.status, 401)
    assert.deepEqual(await response.json(), { code: 'INVALID_DEMO_CREDENTIALS' })
  }
  assert.equal((await fetch(base + '/api/v1/agent/tasks')).status, 502)
})

test('网关拒绝非 JSON 内容及无效 JSON，并保留追踪编号', async (t) => {
  const mock = createServer((request, response) => {
    const html = request.url.endsWith('?limit=1')
    response.writeHead(200, { 'Content-Type': html ? 'text/html' : 'application/json', 'X-Trace-Id': 'sample-trace' })
    response.end(html ? '<p>意外的网页内容</p>' : '无效 JSON')
  })
  const javaUrl = await listening(mock, t)
  const base = await listening(workbench({ javaUrl, code: 'c'.repeat(24), privateDirectory: '.' }), t)
  for (const path of ['/api/v1/agent/tasks?limit=1', '/api/v1/agent/tasks?limit=2']) {
    const response = await fetch(base + path)
    assert.equal(response.status, 502)
    assert.equal(response.headers.get('x-trace-id'), 'sample-trace')
    assert.deepEqual(await response.json(), { code: 'WORKBENCH_INVALID_UPSTREAM_RESPONSE' })
  }
})

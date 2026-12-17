import test from 'node:test'
import assert from 'node:assert/strict'
import { request, unlock, lock } from '../src/api.js'
import { consumeDeltas } from '../src/stream.ts'
import { billing } from '../src/metrics.ts'

test('PATCH refreshes credentials and reuses the key until a definite response', async (t) => {
  const keys = []
  let sessions = 0
  t.after(lock)
  t.mock.method(globalThis, 'fetch', async (url, options) => {
    if (url === '/demo/session') return Response.json({ token: String(++sessions), expiresIn: 300 })
    assert.equal(options.method, 'PATCH')
    assert.equal(options.headers.Authorization, 'Bearer ' + sessions)
    keys.push(options.headers['Idempotency-Key'])
    return Response.json({}, { status: [401, 503, 200, 200][keys.length - 1] })
  })
  await unlock('test')
  const edit = () => request('support', '/api/v1/support/customers/current', { displayName: '小李' }, 'PATCH')
  await assert.rejects(edit())
  await edit()
  await edit()
  assert.ok(keys[0])
  assert.deepEqual(keys.slice(1, 3), [keys[0], keys[0]])
  assert.notEqual(keys[3], keys[0])
})

test('SSE preserves split UTF-8 and ignores non-text state', async () => {
  const bytes = new TextEncoder().encode(
    'data: {"delta":"维修"}\r\n\r\ndata: {"status":"SUCCEEDED"}\n\ndata: [DONE]\n\n',
  )
  const stream = new ReadableStream({
    start(c) {
      for (const b of bytes) c.enqueue(Uint8Array.of(b))
      c.close()
    },
  })
  const parts = []
  await consumeDeltas(new Response(stream, { headers: { 'Content-Type': 'text/event-stream' } }), (d) =>
    parts.push(d),
  )
  assert.deepEqual(parts, ['维修'])
  await assert.rejects(consumeDeltas(Response.json({}), () => {}))
})

test('unknown costs stay absent and rates are per million', () => {
  assert.deepEqual(billing([{}], 2, 4), { tokens: null, cost: null })
  const rows = [{ tokenUsage: { inputTokens: 100, outputTokens: 50 } }]
  assert.deepEqual(billing(rows, 0, 0), { tokens: 150, cost: null })
  assert.deepEqual(billing(rows, 2, 4), { tokens: 150, cost: 0.0004 })
})

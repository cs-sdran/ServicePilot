import { createHash, timingSafeEqual } from 'node:crypto'
import { createServer } from 'node:http'
import { readFile } from 'node:fs/promises'
import { resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { issue } from '../infra/demo/identity.mjs'

const roles = new Set(['customer', 'support', 'supervisor'])
const types = { '.js': 'text/javascript; charset=utf-8', '.css': 'text/css; charset=utf-8' }
const dist = fileURLToPath(new URL('./dist/', import.meta.url))
const allowed = [
  [/^\/api\/v1\/orders(?:\/[A-Za-z0-9_-]{1,32})?$/, ['GET']],
  [/^\/api\/v1\/support\/orders$/, ['POST']],
  [/^\/api\/v1\/support\/products(?:\/available)?$/, ['GET']],
  [/^\/api\/v1\/support\/catalog\/products$/, ['POST']],
  [/^\/api\/v1\/support\/catalog\/products\/[1-9][0-9]{0,19}$/, ['GET','PATCH']],
  [/^\/api\/v1\/support\/catalog\/products\/[1-9][0-9]{0,19}\/status$/, ['PATCH']],
  [/^\/api\/v1\/support\/admin\/customers$/, ['GET','POST']],
  [/^\/api\/v1\/support\/customers\/current$/, ['GET','PATCH']],
  [/^\/api\/v1\/support\/customers\/current\/status$/, ['PATCH']],
  [/^\/api\/v1\/agent\/tasks$/, ['GET', 'POST']],
  [/^\/api\/v1\/agent\/tasks\/[0-9a-f-]{36}(?:\/events)?$/, ['GET']],
  [/^\/api\/v1\/agent\/tasks\/[0-9a-f-]{36}\/inputs$/, ['POST']],
  [/^\/api\/v1\/repair-confirmations\/[0-9a-f-]{36}\/decision$/, ['POST']],
  [/^\/api\/v1\/repair-tickets(?:\/[A-Z0-9-]+)?$/, ['GET']],
  [/^\/api\/v1\/refund-applications(?:\/[0-9]+)?$/, ['GET']],
  [/^\/api\/v1\/refund-applications\/[0-9]+\/decisions$/, ['POST']],
]

function send(response, status, body, type = 'application/json; charset=utf-8') {
  response.writeHead(status, { 'Content-Type': type })
  response.end(body)
}

function fail(response, status, code) {
  send(response, status, JSON.stringify({ code }))
}

async function bodyOf(request) {
  const maximum = 16 * 1024
  const chunks = []
  let length = 0
  for await (const chunk of request) {
    length += chunk.length
    if (length <= maximum) chunks.push(chunk)
  }
  return length <= maximum ? Buffer.concat(chunks) : null
}

function hash(value) {
  return createHash('sha256').update(value).digest()
}

export function workbench({ javaUrl, code, privateDirectory, timeoutMs = 8000 }) {
  const upstream = new URL(javaUrl)
  if (!['http:', 'https:'].includes(upstream.protocol) || upstream.href !== upstream.origin + '/') {
    throw new Error('Provide a Java HTTP origin')
  }
  if (!code || code.length < 24 || !privateDirectory) throw new Error('Demo access code and key directory required')
  const expectedCode = hash(code)
  return createServer(async (request, response) => {
    response.setHeader('Cache-Control', 'no-store')
    response.setHeader('X-Content-Type-Options', 'nosniff')
    response.setHeader('Referrer-Policy', 'no-referrer')
    response.setHeader('Content-Security-Policy', "default-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; object-src 'none'; frame-ancestors 'none'")
    try {
      const origin = 'http://' + request.headers.host
      if (request.headers.origin && request.headers.origin !== origin) {
        return fail(response, 403, 'ORIGIN_NOT_ALLOWED')
      }
      if (!request.url.startsWith('/') || request.url.startsWith('//')) return fail(response, 400, 'BAD_PATH')
      const url = new URL(request.url, origin)
      if (url.origin !== origin || url.pathname !== request.url.split('?')[0]) return fail(response, 400, 'BAD_PATH')
      if (request.method === 'POST' && url.pathname === '/demo/session') {
        const raw = await bodyOf(request)
        if (!raw) return fail(response, 413, 'BODY_TOO_LARGE')
        let credentials
        try {
          credentials = JSON.parse(raw)
        } catch {
          return fail(response, 400, 'INVALID_SESSION_REQUEST')
        }
        if (!roles.has(credentials?.role) || typeof credentials.code !== 'string'
            || !timingSafeEqual(hash(credentials.code), expectedCode)) {
          return fail(response, 401, 'INVALID_DEMO_CREDENTIALS')
        }
        return send(response, 200, JSON.stringify({ token: issue(credentials.role, privateDirectory), expiresIn: 1800 }))
      }
      if (allowed.some(([pattern, methods]) => pattern.test(url.pathname) && methods.includes(request.method))) {
        const body = ['POST','PATCH'].includes(request.method) ? await bodyOf(request) : undefined
        if (body === null) return fail(response, 413, 'BODY_TOO_LARGE')
        const headers = {}
        for (const name of ['accept', 'authorization', 'content-type', 'idempotency-key', 'traceparent']) {
          if (typeof request.headers[name] === 'string') headers[name] = request.headers[name]
        }
        const result = await fetch(upstream.origin + url.pathname + url.search, {
          method: request.method, headers, body, redirect: 'error', signal: AbortSignal.timeout(timeoutMs),
        })
        for (const name of ['x-trace-id', 'idempotency-replayed']) {
          if (result.headers.has(name)) response.setHeader(name, result.headers.get(name))
        }
        const mediaType = result.headers.get('content-type')?.split(';')[0].trim().toLowerCase()
        if (mediaType !== 'application/json' && mediaType !== 'application/problem+json') {
          await result.body?.cancel()
          return fail(response, 502, 'WORKBENCH_INVALID_UPSTREAM_RESPONSE')
        }
        const json = await result.text()
        try {
          JSON.parse(json)
        } catch {
          return fail(response, 502, 'WORKBENCH_INVALID_UPSTREAM_RESPONSE')
        }
        return send(response, result.status, json, mediaType + '; charset=utf-8')
      }
      if (request.method === 'GET' && url.pathname === '/health') return send(response, 200, '{"status":"UP"}')
      if (request.method === 'GET' && (url.pathname === '/' || /^\/assets\/[\w.-]+\.(js|css)$/.test(url.pathname))) {
        const path = url.pathname === '/' ? 'index.html' : url.pathname.slice(1)
        const content = await readFile(resolve(dist, path))
        return send(response, 200, content, types[path.slice(path.lastIndexOf('.'))] || 'text/html; charset=utf-8')
      }
      return fail(response, 404, 'NOT_FOUND')
    } catch (error) {
      if (error.code === 'ENOENT') return fail(response, 404, 'NOT_FOUND')
      return fail(response, error.name === 'TimeoutError' ? 504 : 502, 'WORKBENCH_UPSTREAM_UNAVAILABLE')
    }
  })
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const server = workbench({
    javaUrl: process.env.SERVICEPILOT_JAVA_BASE_URL || 'http://127.0.0.1:8080',
    code: process.env.SERVICEPILOT_DEMO_ACCESS_CODE,
    privateDirectory: process.env.SERVICEPILOT_DEMO_WEB_KEYS,
  })
  server.listen(Number(process.env.PORT || 8088), process.env.HOST || '127.0.0.1', () => {
    console.log('ServicePilot workbench listening on port ' + server.address().port)
  })
}

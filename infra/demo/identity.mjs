import { generateKeyPairSync, randomBytes, sign } from 'node:crypto'
import { chmodSync, existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs'
import { join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const identities = Object.freeze({
  customer: { aud: 'servicepilot-customer', sub: '7001', user_id: '7301' },
  support: { aud: 'servicepilot-support', sub: '7201', customer_id: '7001' },
  supervisor: { aud: 'servicepilot-supervisor', sub: '7401', scope: 'refund:approve' },
  worker: { aud: 'servicepilot-agent-worker', sub: 'm11-worker', scope: 'agent:orders:read agent:workflow:execute' },
})

export function issue(role, privateDirectory, lifetimeSeconds = 1800) {
  if (!Object.hasOwn(identities, role)) throw new Error('Unknown demo role')
  const encode = (value) => Buffer.from(JSON.stringify(value)).toString('base64url')
  const now = Math.floor(Date.now() / 1000)
  const header = encode({ alg: 'RS256', typ: 'JWT' })
  const claims = encode({
    ...identities[role], iss: 'https://servicepilot.demo.invalid/' + role,
    iat: now, nbf: now - 5, exp: now + lifetimeSeconds,
  })
  const unsigned = [header, claims].join('.')
  const privateKey = readFileSync(join(privateDirectory, role + '.pem'))
  return unsigned + '.' + sign('RSA-SHA256', Buffer.from(unsigned), privateKey).toString('base64url')
}

function provision(directory) {
  const paths = Object.fromEntries(['public', 'web-private', 'worker-private', 'worker-auth']
    .map((name) => [name, join(directory, name)]))
  for (const path of Object.values(paths)) mkdirSync(path, { recursive: true })
  for (const role of Object.keys(identities)) {
    const privateDirectory = paths[role === 'worker' ? 'worker-private' : 'web-private']
    const privatePath = join(privateDirectory, role + '.pem')
    const publicPath = join(paths.public, role + '.pem')
    if (!existsSync(privatePath) || !existsSync(publicPath)) {
      const { privateKey, publicKey } = generateKeyPairSync('rsa', {
        modulusLength: 2048,
        privateKeyEncoding: { type: 'pkcs8', format: 'pem' },
        publicKeyEncoding: { type: 'spki', format: 'pem' },
      })
      writeFileSync(privatePath, privateKey, { mode: 0o600 })
      writeFileSync(publicPath, publicKey, { mode: 0o644 })
    }
  }
  const tokenPath = join(paths['worker-auth'], 'worker.jwt')
  writeFileSync(tokenPath, issue('worker', paths['worker-private'], 86400), { mode: 0o600 })
  chmodSync(tokenPath, 0o600)
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  if (process.argv[2] === 'init-env') {
    const path = process.argv[3] || new URL('../.env', import.meta.url)
    const secret = () => randomBytes(24).toString('hex')
    try {
      writeFileSync(path, [
        'SERVICEPILOT_DEMO_ACCESS_CODE=' + secret(),
        'SERVICEPILOT_DEMO_DB_ROOT_PASSWORD=' + secret(),
        'SERVICEPILOT_DEMO_DB_PASSWORD=' + secret(),
        'SERVICEPILOT_DEMO_MQ_PASSWORD=' + secret(),
        'SERVICEPILOT_DEMO_PORT=8088',
        '',
      ].join('\n'), { flag: 'wx', mode: 0o600 })
      console.log('Demo environment created.')
    } catch (error) {
      if (error.code !== 'EEXIST') throw error
      console.log('Existing demo environment retained.')
    }
  } else {
    if (!process.argv[2]) throw new Error('Specify an identity directory')
    provision(resolve(process.argv[2]))
    console.log('Demo identity files ready.')
  }
}

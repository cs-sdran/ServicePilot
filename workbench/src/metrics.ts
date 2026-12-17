import { request, tasksPath } from './api.js'
export interface AgentEvent {
  sequence: number
  node: string
  type: string
  spanId: string
  parentSpanId?: string
  status: string
  occurredAt: string
  durationMs: number
  model?: string
  errorCode?: string
  tokenUsage?: { inputTokens: number; outputTokens: number; totalTokens: number }
}
export async function eventsFor(id: string) {
  const rows: AgentEvent[] = []
  let after = 0
  do {
    const result = await request(
      'customer',
      tasksPath + '/' + id + '/events?limit=20&after=' + after,
      undefined,
    )
    rows.push(...result.items)
    if (result.nextAfter == null) break
    if (result.nextAfter <= after) throw new Error('事件游标未推进')
    after = result.nextAfter
  } while (true)
  return rows
}
export function billing(events: AgentEvent[], input: number, output: number) {
  const measured = events.filter(
    (e) =>
      e.tokenUsage && Number.isFinite(e.tokenUsage.inputTokens) && Number.isFinite(e.tokenUsage.outputTokens),
  )
  if (!measured.length) return { tokens: null, cost: null }
  const tokens = measured.reduce((sum, e) => sum + e.tokenUsage!.inputTokens + e.tokenUsage!.outputTokens, 0)
  const cost =
    input > 0 && output > 0
      ? measured.reduce(
          (sum, e) => sum + e.tokenUsage!.inputTokens * input + e.tokenUsage!.outputTokens * output,
          0,
        ) / 1e6
      : null
  return { tokens, cost }
}
export const day = (ms: number) => new Date(ms + 8 * 3600000).toISOString().slice(0, 10)
export const average = (a: number[]) => (a.length ? a.reduce((x, y) => x + y, 0) / a.length : null)

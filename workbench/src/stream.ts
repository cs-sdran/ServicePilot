// TODO Connect to a Java same-origin SSE endpoint when available.
// Consume text deltas only. Business state must still come from authenticated task reads.
export async function consumeDeltas(response: Response, onText: (delta: string) => void) {
  if (!response.ok || !response.body || !response.headers.get('content-type')?.includes('text/event-stream'))
    throw new Error('流式响应不可用')
  const reader = response.body.pipeThrough(new TextDecoderStream()).getReader()
  let pending = ''
  try {
    while (true) {
      const { value, done } = await reader.read()
      if (done) return
      pending += value
      const frames = pending.split(/\r?\n\r?\n/)
      pending = frames.pop()!
      for (const frame of frames) {
        const data = frame
          .split(/\r?\n/)
          .filter((l) => l.startsWith('data:'))
          .map((l) => l.slice(5).trimStart())
          .join('\n')
        if (data === '[DONE]') return
        if (!data) continue
        const payload = JSON.parse(data)
        if (typeof payload.delta === 'string') onText(payload.delta)
      }
    }
  } finally {
    await reader.cancel()
  }
}

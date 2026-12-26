export interface SseEvent {
  event: string
  data: string
  id?: string
}

/**
 * Incremental Server-Sent Events parser for fetch ReadableStream responses.
 * Handles CRLF/LF newlines, multi-line `data:` fields, comments, and chunk splits.
 */
export class SseParser {
  private buffer = ''
  private eventName = 'message'
  private dataLines: string[] = []
  private lastId: string | undefined

  push(chunk: string): SseEvent[] {
    this.buffer += chunk.replace(/\r\n/g, '\n').replace(/\r/g, '\n')
    const events: SseEvent[] = []

    let newlineIdx = this.buffer.indexOf('\n')
    while (newlineIdx !== -1) {
      const line = this.buffer.slice(0, newlineIdx)
      this.buffer = this.buffer.slice(newlineIdx + 1)

      if (line === '') {
        const flushed = this.flushEvent()
        if (flushed) events.push(flushed)
      } else if (!line.startsWith(':')) {
        this.processField(line)
      }
      newlineIdx = this.buffer.indexOf('\n')
    }

    return events
  }

  finish(): SseEvent[] {
    const events: SseEvent[] = []
    if (this.buffer.length > 0) {
      const tail = this.buffer
      this.buffer = ''
      if (!tail.startsWith(':')) this.processField(tail)
    }
    const flushed = this.flushEvent()
    if (flushed) events.push(flushed)
    return events
  }

  private processField(line: string): void {
    const colonIdx = line.indexOf(':')
    const field = colonIdx === -1 ? line : line.slice(0, colonIdx)
    let value = colonIdx === -1 ? '' : line.slice(colonIdx + 1)
    if (value.startsWith(' ')) value = value.slice(1)

    if (field === 'event') {
      this.eventName = value || 'message'
    } else if (field === 'data') {
      this.dataLines.push(value)
    } else if (field === 'id' && !value.includes('\0')) {
      this.lastId = value
    }
  }

  private flushEvent(): SseEvent | null {
    if (this.dataLines.length === 0) {
      this.eventName = 'message'
      return null
    }
    const evt: SseEvent = {
      event: this.eventName,
      data: this.dataLines.join('\n'),
      id: this.lastId,
    }
    this.eventName = 'message'
    this.dataLines = []
    return evt
  }
}

export async function consumeSseStream(
  url: string,
  options: {
    headers?: Record<string, string>
    signal?: AbortSignal
    onEvent: (event: SseEvent) => void
  },
): Promise<Response> {
  const res = await fetch(url, {
    method: 'GET',
    headers: {
      Accept: 'text/event-stream',
      ...options.headers,
    },
    signal: options.signal,
    cache: 'no-store',
  })

  if (!res.ok) {
    return res
  }

  if (!res.body) {
    const text = await res.text()
    const parser = new SseParser()
    for (const evt of parser.push(text)) options.onEvent(evt)
    for (const evt of parser.finish()) options.onEvent(evt)
    return res
  }

  const reader = res.body.getReader()
  const decoder = new TextDecoder('utf-8')
  const parser = new SseParser()

  try {
    while (true) {
      const { value, done } = await reader.read()
      if (done) break
      if (value) {
        for (const evt of parser.push(decoder.decode(value, { stream: true }))) {
          options.onEvent(evt)
        }
      }
    }
    const tail = decoder.decode()
    if (tail) {
      for (const evt of parser.push(tail)) options.onEvent(evt)
    }
    for (const evt of parser.finish()) options.onEvent(evt)
  } finally {
    reader.releaseLock()
  }

  return res
}

import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { useChatStore } from './chat'

vi.mock('@/api/chat', () => ({
  agentRun: vi.fn().mockResolvedValue({ state: 'SUCCEEDED', sessionId: 7, messageId: 15 }),
  streamUrl: () => '/api/chat/stream',
  listMessages: vi.fn().mockResolvedValue([{ role: 'ASSISTANT', content: 'saved', mode: 'LOCAL_DEMO', citations: [{ chunkId: 5 }] }]),
}))

beforeEach(() => { setActivePinia(createPinia()); vi.clearAllMocks() })

function response(text: string) {
  return { ok: true, body: new ReadableStream({ start(controller) { controller.enqueue(new TextEncoder().encode(text)); controller.close() } }) }
}

describe('chat isolation and streaming', () => {
  it('sends long questions in the POST body and preserves exact JSON fragment whitespace', async () => {
    const fragments = ['hello', ' world', '\r\n    code\n', ' ', '"quoted"']
    const wire = fragments.map(text => 'event:message\ndata:' + JSON.stringify({ text }) + '\n\n').join('')
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(response(wire + 'event:done\ndata:{"data":9}\n\n')))
    const chat = useChatStore()
    const question = '问'.repeat(4000)
    await chat.send(1, question, 'cloud')
    const [url, options] = vi.mocked(fetch).mock.calls[0]!
    expect(options?.method).toBe('POST')
    expect(String(url)).not.toContain(question)
    expect(JSON.parse(String(options?.body))).toEqual({ knowledgeBaseId: 1, question, provider: 'cloud' })
    expect(chat.messages[1]?.content).toBe(fragments.join(''))
  })
  it('recovers a committed Agent reply when the stream loses its final frame', async () => {
    const { listMessages } = await import('@/api/chat')
    vi.mocked(listMessages).mockResolvedValueOnce([{ id: 15, role: 'ASSISTANT', content: '完整回答', mode: 'PYTHON_AGENT' }])
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(response('event: message\ndata: {"text":"部分"}\n\n')))
    const chat = useChatStore()
    await chat.send(1, '问题', 'python')
    expect(chat.messages[1]).toMatchObject({ id: 15, content: '完整回答' })
    expect(chat.messages[1].error).toBeUndefined()
    expect(chat.sessionId).toBe(7)
  })
  it('sends the selected provider and retains actual model metadata', async () => {
    const chat = useChatStore()
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(response('event: status\ndata: 正在排队\n\nevent: message\ndata: {"text":"答案"}\n\nevent: meta\ndata: {"mode":"CLOUD_API","model":"cloud-model"}\n\nevent: done\ndata: {"data":9}\n\n')))
    await chat.send(1, 'question', 'cloud')
    expect(fetch).toHaveBeenCalledWith('/api/chat/stream', expect.objectContaining({ method: 'POST' }))
    expect(chat.messages[1]).toMatchObject({ model: 'cloud-model', mode: 'CLOUD_API' })
    expect(chat.status).toBe('')
  })
  it('retains saved answer id from metadata for immediate feedback', async () => {
    const chat = useChatStore()
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(response('event: meta\ndata: {"sessionId":9,"messageId":42,"mode":"LOCAL_DEMO"}\n\nevent: done\ndata: {"data":9}\n\n')))
    await chat.send(1, 'question')
    expect(chat.messages[1]?.id).toBe(42)
  })
  it('clears the active session and messages when changing knowledge base', async () => {
    const chat = useChatStore()
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(response('event: session\ndata: {"sessionId":12}\n\nevent: done\ndata: {"data":12}\n\n')))
    await chat.send(1, 'first')
    chat.selectKnowledgeBase(2)
    expect(chat.messages).toEqual([])
    expect(chat.sessionId).toBeUndefined()
    await chat.send(2, 'second')
    expect(JSON.parse(String(vi.mocked(fetch).mock.calls.at(-1)![1]?.body))).toEqual({ knowledgeBaseId: 2, question: 'second' })
  })
  it('records tokens, citations and mode from a streamed answer', async () => {
    const chat = useChatStore()
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(response('event: session\ndata: {"sessionId":9}\n\nevent: meta\ndata: {"mode":"LOCAL_DEMO"}\n\nevent: message\ndata: {"text":"  indented"}\n\nevent: citation\ndata: {"chunkId":4}\n\nevent: done\ndata: {"data":9}\n\n')))
    await chat.send(1, 'question')
    expect(chat.messages[1]).toMatchObject({ content: '  indented', mode: 'LOCAL_DEMO', citations: [{ chunkId: 4 }] })
    expect(chat.sessionId).toBe(9)
    expect(chat.loading).toBe(false)
  })
  it('keeps saved citations when resuming a session', async () => {
    const chat = useChatStore()
    await chat.openSession({ id: 3, knowledgeBaseId: 2, title: 'saved' })
    expect(chat.messages[0]?.citations).toEqual([{ chunkId: 5 }])
    expect(chat.sessionId).toBe(3)
    expect(chat.knowledgeBaseId).toBe(2)
  })
  it('prevents an old response from updating a newly selected knowledge base', async () => {
    let resolve!: (value: unknown) => void
    vi.stubGlobal('fetch', vi.fn().mockReturnValue(new Promise(value => { resolve = value })))
    const chat = useChatStore()
    const pending = chat.send(1, 'old')
    chat.selectKnowledgeBase(2)
    resolve(response('event: session\ndata: {"sessionId":99}\n\nevent: done\ndata: {"data":99}\n\n'))
    await pending
    expect(chat.messages).toEqual([])
    expect(chat.sessionId).toBeUndefined()
  })
  it('marks a stream closed before done as interrupted', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(response('event: message\ndata: {"text":"partial"}\n\n')))
    const chat = useChatStore()
    await chat.send(1, 'question')
    expect(chat.messages[1]?.content).toBe('partial')
    expect(chat.messages[1]?.error).toBeTruthy()
  })
})

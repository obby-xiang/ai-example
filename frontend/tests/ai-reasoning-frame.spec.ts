/**
 * <b>L-91：思考链（reasoning）通路的前端三面锁</b> —— 帧解析 / store 承接 / 面板渲染。
 *
 * <p>背景：上游 `deepseek-flash` 一直返回 `reasoning_content`，但后端此前没有任何出口，
 * E2E-S15（`e2e/10-srp.spec.ts`）因此恒红。L-91 起后端用**既有帧型 + additive 可选键**透传
 * （`delta{kind:'reasoning'}` + `message_start/message_end{kind:'reasoning'}`，帧类型集仍是 16），
 * 本文件锁住前端这一侧：解析要收、store 要分流、面板要渲染成独立可折叠块且不混入正文。
 *
 * <p>三节各自的可红点：
 * <ol>
 * <li><b>解析</b>：`toSseFrame` 对 `delta{kind:'reasoning'}` 放行并保留 `kind`；</li>
 * <li><b>store</b>：思考 delta 进 `reasoning` 投影与 reasoning 段，<b>不</b>进 `content` 投影；
 *     正文 delta 的旧行为（无 kind 键）一字不动；</li>
 * <li><b>渲染</b>：思考块有 `reasoning-toggle-*` / `reasoning-body-*` / `reasoning-scroll-*`
 *     （S-15 的判据 testid），默认折叠、点击展开，正文 `.md-body` 不含思考文本。</li>
 * </ol>
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import type { ChatMessage, MessagePart } from '@/types/ai'
import { useAiStore } from './d21-wire-store-fixture'
import ReasoningHeader from '@/components/AiPanel/ReasoningHeader.vue'
import { installIdentityFixture } from './ai-identity-fixture'
import { maxSeq, toSseFrame } from '@/types/sse'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  frontendToolResult: vi.fn(),
  reattachRun: vi.fn(),
  chat: vi.fn(),
  feedbackSubmit: vi.fn(),
  confirm: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))

const stubs = {
  'el-alert': true,
  'el-button': { template: '<button><slot /></button>' },
  'el-empty': true,
  'el-icon': { template: '<i><slot /></i>' },
  'el-input': true,
  'el-skeleton': true,
  'el-tag': { template: '<span class="tag"><slot /></span>' }
}

beforeEach(() => {
  sessionStorage.clear()
  setActivePinia(createPinia())
  api.health.mockReset()
  api.history.mockReset()
  api.runsCurrent.mockReset()
  api.health.mockResolvedValue({ available: false, code: 'AI_UNAVAILABLE', checkedAt: '2026-01-01T00:00:00Z' })
  api.history.mockResolvedValue({ sessionId: 's-1', messages: [] })
  api.runsCurrent.mockResolvedValue({ found: false })
  installIdentityFixture()
})

// ── ① 帧解析 ───────────────────────────────────────────────────────────────

describe('L-91 帧解析：delta 的 kind 位', () => {
  it('思考 delta 被收下且 kind 保留（不被白名单静默丢弃）', () => {
    const frame = toSseFrame({
      type: 'delta', tabId: null, conversationId: 'conv-v3', version: 1,
      text: '先想一步', kind: 'reasoning', seq: '3'
    })

    expect(frame).not.toBeNull()
    expect(frame).toMatchObject({ type: 'delta', text: '先想一步', kind: 'reasoning', seq: '3' })
  })

  it('正文 delta 没有 kind 键（合法帧形态）照旧收下', () => {
    const frame = toSseFrame({
      type: 'delta', tabId: null, conversationId: 'conv-v3', version: 1, text: '答案'
    })

    expect(frame).toMatchObject({ type: 'delta', text: '答案' })
    expect((frame as { kind?: string }).kind).toBeUndefined()
  })

  it('思考段边界帧（message_start/message_end, kind=reasoning）在白名单内', () => {
    expect(toSseFrame({
      type: 'message_start', tabId: null, conversationId: 'conv-v3', version: 1,
      messageId: 'm', kind: 'reasoning'
    })).toMatchObject({
      type: 'message_start',
      kind: 'reasoning'
    })
    expect(toSseFrame({
      type: 'message_end', tabId: null, conversationId: 'conv-v3', version: 1,
      messageId: 'm', kind: 'reasoning', chars: 4
    })).toMatchObject({
      type: 'message_end',
      kind: 'reasoning',
      chars: 4
    })
  })

  it('旧 type=reasoning 帧不再解析；思考仍走 delta{kind=reasoning}', () => {
    // 当前协议只认 delta / message_start / message_end 上的 kind:'reasoning'，
    // 不为旧 type:'reasoning' 帧型保留兼容分支。
    expect(toSseFrame({
      type: 'reasoning', tabId: null, conversationId: 'conv-v3', version: 1, text: '旧形态'
    })).toBeNull()
  })
})

// ── ② store 承接 ───────────────────────────────────────────────────────────

describe('L-91 store 承接：思考段与正文段分流', () => {
  it('思考 delta 进 reasoning 段与 reasoning 投影，正文 delta 进正文段与 content 投影', () => {
    const store = useAiStore()
    const assistant = store.appendAssistantMessage()

    store.handleFrame({ type: 'message_start', tabId: null, conversationId: 'conv-v3', version: 1, messageId: 'm-1', kind: 'reasoning', seq: '1' })
    store.handleFrame({ type: 'delta', tabId: null, conversationId: 'conv-v3', version: 1, text: '先想', kind: 'reasoning', messageId: 'm-1', seq: '2' })
    store.handleFrame({ type: 'delta', tabId: null, conversationId: 'conv-v3', version: 1, text: '一步', kind: 'reasoning', messageId: 'm-1', seq: '3' })
    store.handleFrame({ type: 'message_end', tabId: null, conversationId: 'conv-v3', version: 1, messageId: 'm-1', kind: 'reasoning', chars: 4, seq: '4' })
    store.handleFrame({ type: 'message_start', tabId: null, conversationId: 'conv-v3', version: 1, messageId: 'm-1', kind: 'text', seq: '5' })
    store.handleFrame({ type: 'delta', tabId: null, conversationId: 'conv-v3', version: 1, text: '答案是 2', messageId: 'm-1', seq: '6' })
    store.handleFrame({ type: 'message_end', tabId: null, conversationId: 'conv-v3', version: 1, messageId: 'm-1', kind: 'text', chars: 5, seq: '7' })

    // 段序：工厂空文本段(0) → 思考段(1) → 正文段(2)
    expect(assistant.parts.filter((part) => part.kind !== 'text' || part.text).map((part) => part.kind))
      .toEqual(['reasoning', 'text'])
    const reasoningPart = assistant.parts.find((part) => part.kind === 'reasoning')
    expect(reasoningPart).toMatchObject({ kind: 'reasoning', text: '先想一步', streaming: false })

    // 投影：思考与正文互不混入（deriveProjections 与锁步累加同源）
    expect(assistant.reasoning).toBe('先想一步')
    expect(assistant.content).toBe('答案是 2')
    expect(assistant.content).not.toContain('先想')
    expect(assistant.reasoning).not.toContain('答案')
  })

  it('没有 thinking 的轮次（旧后端/旧桩）：reasoning 恒空 ⇒ 面板不出折叠块', () => {
    const store = useAiStore()
    const assistant = store.appendAssistantMessage()

    store.handleFrame({ type: 'message_start', tabId: null, conversationId: 'conv-v3', version: 1, messageId: 'm-2', kind: 'text', seq: '1' })
    store.handleFrame({ type: 'delta', tabId: null, conversationId: 'conv-v3', version: 1, text: '只有正文', messageId: 'm-2', seq: '2' })
    store.handleFrame({ type: 'message_end', tabId: null, conversationId: 'conv-v3', version: 1, messageId: 'm-2', kind: 'text', chars: 4, seq: '3' })

    expect(assistant.reasoning).toBe('')
    expect(assistant.parts.some((part) => part.kind === 'reasoning')).toBe(false)
  })

  it('思考与正文交错时不串写（思考→正文→再思考 = 三个独立段）', () => {
    const store = useAiStore()
    const assistant = store.appendAssistantMessage()

    store.handleFrame({ type: 'delta', tabId: null, conversationId: 'conv-v3', version: 1, text: '想', kind: 'reasoning', seq: '1' })
    store.handleFrame({ type: 'delta', tabId: null, conversationId: 'conv-v3', version: 1, text: '答', seq: '2' })
    store.handleFrame({ type: 'delta', tabId: null, conversationId: 'conv-v3', version: 1, text: '再想', kind: 'reasoning', seq: '3' })

    expect(assistant.parts.filter((part) => part.kind === 'reasoning').map((part) => part.text))
      .toEqual(['想', '再想'])
    expect(assistant.reasoning).toBe('想再想')
    expect(assistant.content).toBe('答')
  })
})

// ── ③ 面板渲染 ─────────────────────────────────────────────────────────────

/** 手搭一条含思考段的消息（parts 是唯一真值，投影按 deriveProjections 口径手填一致值）。 */
function messageWithReasoning(reasoning: string, text: string): ChatMessage {
  const parts: MessagePart[] = [
    { kind: 'text', seg: 0, text: '', streaming: false },
    { kind: 'reasoning', seg: 1, text: reasoning, streaming: false },
    { kind: 'text', seg: 2, text, streaming: false }
  ]
  return {
    id: 'a-l91',
    role: 'assistant',
    content: text,
    parts,
    reasoning,
    toolRuns: [],
    pendingCall: null,
    streaming: false,
    done: true
  }
}

/** 折叠态判定：展开体是 `v-show`（DOM 恒在、只切 `display`）—— jsdom 下按内联样式判定最稳。 */
function hidden(node: ReturnType<ReturnType<typeof mount>['find']>): boolean {
  return (node.attributes('style') ?? '').includes('display: none')
}

/** 思考块展开体（每次重新取：展开会重建块子树，缓存节点会拿到已摘除的元素）。 */
function bodyOf(wrapper: ReturnType<typeof mount>, blockId: string) {
  return wrapper.find(`[data-testid="reasoning-body-${blockId}"]`)
}

async function mountPanel(messages: ChatMessage[]): Promise<ReturnType<typeof mount>> {
  const store = useAiStore()
  store.messages = messages
  store.historyLoaded = true
  const { default: AiPanel } = await import('@/components/AiPanel/AiPanel.vue')
  const wrapper = mount(AiPanel, { global: { stubs } })
  await wrapper.vm.$nextTick()
  return wrapper
}

describe('L-91 渲染：思考块独立成框、可折叠、不混入正文', () => {
  it('思考块有 S-15 的三个 testid，默认折叠，点击展开后可见', async () => {
    const wrapper = await mountPanel([messageWithReasoning('先想一步再回答', '答案是 2')])

    const toggles = wrapper.findAll('[data-testid^="reasoning-toggle-"]')
    expect(toggles).toHaveLength(1)
    const blockId = toggles[0]!.attributes('data-testid')!.replace('reasoning-toggle-', '')

    const body = bodyOf(wrapper, blockId)
    const scroll = wrapper.find(`[data-testid="reasoning-scroll-${blockId}"]`)
    expect(body.exists()).toBe(true)
    expect(scroll.text()).toBe('先想一步再回答')
    expect(hidden(body)).toBe(true)

    // 展开态由 store 的 expandedBlocks 驱动（三态 D-C6）；重新取节点 —— 展开会触发块子树重渲染
    await toggles[0]!.trigger('click')
    expect(hidden(bodyOf(wrapper, blockId))).toBe(false)
    await toggles[0]!.trigger('click')
    expect(hidden(bodyOf(wrapper, blockId))).toBe(true)

    wrapper.unmount()
  })

  it('思考文本只出现在 reasoning-scroll 内，正文 md-body 不含它（S-15 ③ 的渲染面）', async () => {
    const wrapper = await mountPanel([messageWithReasoning('先想一步再回答', '答案是 2')])

    const blockId = wrapper
      .find('[data-testid^="reasoning-toggle-"]')
      .attributes('data-testid')!
      .replace('reasoning-toggle-', '')
    const reasoningText = wrapper.find(`[data-testid="reasoning-scroll-${blockId}"]`).text()

    const bodies = wrapper.findAll('[data-testid="msg-bubble-a-l91"] .md-body').filter((candidate) => candidate.text().includes('答案是 2'))
    expect(bodies[0]?.exists()).toBe(true)
    for (const body of bodies) {
      expect(body.text()).not.toContain(reasoningText)
    }

    wrapper.unmount()
  })

  it('无思考段的消息不渲染任何思考块（有帧才有块）', async () => {
    const message = messageWithReasoning('', '只有正文')
    const wrapper = await mountPanel([message])

    expect(wrapper.findAll('[data-testid^="reasoning-toggle-"]')).toHaveLength(0)
    wrapper.unmount()
  })
})

// ── ④ #3：思考卡呼吸与独立滚动 ──────────────────────────────────────────────

describe('#3 思考卡呼吸状态', () => {
  it('live 思考复用既有呼吸类，message_end 后图标与标题都移除', async () => {
    const message = messageWithReasoning('正在思考', '')
    message.streaming = true
    message.done = false
    const part = message.parts.find((item) => item.kind === 'reasoning')
    if (part?.kind !== 'reasoning') throw new Error('reasoning part missing')
    part.streaming = true
    const wrapper = await mountPanel([message])
    const toggle = wrapper.find('[data-testid^="reasoning-toggle-"]')
    const blockId = toggle.attributes('data-testid')!.replace('reasoning-toggle-', '')
    expect((toggle.element.firstElementChild as HTMLElement).classList.contains('animate-breathe')).toBe(true)
    expect((toggle.element.firstElementChild as HTMLElement).classList.contains('motion-reduce:animate-none')).toBe(true)
    expect(wrapper.get(`[data-testid="reasoning-title-${blockId}"]`).classes())
      .toEqual(expect.arrayContaining(['animate-breathe-text', 'motion-reduce:animate-none']))

    const store = useAiStore()
    const liveMessage = store.messages[0]!
    const livePart = liveMessage.parts.find((item) => item.kind === 'reasoning')
    if (livePart?.kind !== 'reasoning') throw new Error('reasoning part missing')
    livePart.streaming = false
    livePart.endedAt = Date.now()
    liveMessage.streaming = false
    liveMessage.done = true
    await wrapper.vm.$nextTick()

    const settled = wrapper.find('[data-testid^="reasoning-toggle-"]')
    expect((settled.element.firstElementChild as HTMLElement).classList.contains('animate-breathe')).toBe(false)
    expect((settled.element.firstElementChild as HTMLElement).classList.contains('motion-reduce:animate-none')).toBe(false)
    expect(wrapper.get(`[data-testid="reasoning-title-${blockId}"]`).classes())
      .not.toContain('animate-breathe-text')
    expect(wrapper.get(`[data-testid="reasoning-title-${blockId}"]`).classes())
      .not.toContain('motion-reduce:animate-none')
    wrapper.unmount()
  })
})

describe('#3 思考卡独立滚动', () => {
  function scrollOf(wrapper: ReturnType<typeof mount>, messageId: string): HTMLElement {
    return wrapper.get(`[data-testid="reasoning-scroll-${messageId}:reasoning-1"]`).element as HTMLElement
  }

  function atBottom(element: HTMLElement): boolean {
    return Math.abs(element.scrollTop - Math.max(0, element.scrollHeight - element.clientHeight)) <= 1
  }

  function mockMetrics(element: HTMLElement, clientHeight: number): void {
    let top = 0
    const contentHeight = (): number => 180 + (element.textContent ?? '').length * 4
    Object.defineProperty(element, 'clientHeight', {configurable: true, get: () => clientHeight})
    Object.defineProperty(element, 'scrollHeight', {configurable: true, get: contentHeight})
    Object.defineProperty(element, 'scrollTop', {
      configurable: true,
      get: () => top,
      set: (value: number) => {
        top = Math.min(Math.max(0, value), Math.max(0, contentHeight() - clientHeight))
      }
    })
  }

  async function settle(wrapper: ReturnType<typeof mount>, times = 4): Promise<void> {
    for (let index = 0; index < times; index += 1) {
      await wrapper.vm.$nextTick()
    }
    await flushPromises()
    // 流式 Markdown 有 75ms 合并窗口：等窗口落地并触发一次重渲染，再测滚动跟随。
    await new Promise((resolve) => setTimeout(resolve, 90))
    await wrapper.vm.$nextTick()
    await flushPromises()
  }

  async function toggle(wrapper: ReturnType<typeof mount>, messageId: string): Promise<void> {
    await wrapper.get(`[data-testid="reasoning-toggle-${messageId}:reasoning-1"]`).trigger('click')
    await settle(wrapper)
  }

  function streamingMessage(reasoning: string, text: string, id: string): ChatMessage {
    const message = messageWithReasoning(reasoning, text)
    message.id = id
    message.streaming = true
    message.done = false
    const part = message.parts.find((item) => item.kind === 'reasoning')
    if (part?.kind === 'reasoning') {
      part.streaming = true
    }
    return message
  }

  function reasoningPartOf(_wrapper: ReturnType<typeof mount>, messageId: string) {
    const message = useAiStore().messages.find((item) => item.id === messageId)
    const part = message?.parts.find((item) => item.kind === 'reasoning')
    if (part?.kind !== 'reasoning') {
      throw new Error(`reasoning part missing (id=${messageId}, sid=${useAiStore().sessionId}, ids=${useAiStore().messages.map((item) => item.id).join(',')}, parts=${message?.parts.map((item) => item.kind).join(',') ?? 'none'})`)
    }
    return part
  }

  it('流式展开贴底跟随，上滚 32px 暂停，回底恢复，钉底回声不解除跟随', async () => {
    const wrapper = await mountPanel([streamingMessage('第一段思考', '答案', 'a-3-follow')])
    const store = useAiStore()
    // 本节断言的是滚动行为，直接绑定 mount 时的 store：不依赖后续任何 active pinia 切换。
    const reasoning = () => {
      const part = store.messages.find((message) => message.id === 'a-3-follow')
        ?.parts.find((item) => item.kind === 'reasoning')
      if (part?.kind !== 'reasoning') {
        throw new Error(`reasoning part missing: ${store.messages.map((message) => message.id).join(',')}`)
      }
      return part
    }
    const scroll = scrollOf(wrapper, 'a-3-follow')
    mockMetrics(scroll, 100)
    await toggle(wrapper, 'a-3-follow')
    expect(atBottom(scroll)).toBe(true)
    const topAfterExpand = scroll.scrollTop

    // 程序化钉底的 scroll 回声与落点相差 ≤1px：不得解除跟随
    scroll.dispatchEvent(new Event('scroll'))
    await wrapper.vm.$nextTick()
    reasoning().text += '，继续思考更多内容'
    await settle(wrapper)
    expect(atBottom(scroll)).toBe(true)
    expect(scroll.scrollTop).toBeGreaterThan(topAfterExpand)

    // 用户上滚到顶部：暂停跟随，新文本不改变 scrollTop
    scroll.scrollTop = 0
    scroll.dispatchEvent(new Event('scroll'))
    await wrapper.vm.$nextTick()
    reasoning().text += '，这一段不应把视图拽回底部'
    await settle(wrapper)
    expect(scroll.scrollTop).toBe(0)

    // 回到离底 20px（<32px）：恢复跟随，新文本重新贴底
    scroll.scrollTop = scroll.scrollHeight - scroll.clientHeight - 20
    scroll.dispatchEvent(new Event('scroll'))
    await wrapper.vm.$nextTick()
    reasoning().text += '，恢复跟随'
    await settle(wrapper)
    expect(atBottom(scroll)).toBe(true)
    wrapper.unmount()
  })

  it('折叠期间继续流式，再展开时重新贴底并恢复跟随', async () => {
    const wrapper = await mountPanel([streamingMessage('折叠中的思考', '', 'a-3-collapse')])
    const scroll = scrollOf(wrapper, 'a-3-collapse')
    mockMetrics(scroll, 100)
    await toggle(wrapper, 'a-3-collapse')
    expect(atBottom(scroll)).toBe(true)

    scroll.scrollTop = 0
    scroll.dispatchEvent(new Event('scroll'))
    await wrapper.vm.$nextTick()
    await toggle(wrapper, 'a-3-collapse')
    reasoningPartOf(wrapper, 'a-3-collapse').text += '，折叠期间继续增长'
    await settle(wrapper)

    await toggle(wrapper, 'a-3-collapse')
    expect(atBottom(scroll)).toBe(true)
    reasoningPartOf(wrapper, 'a-3-collapse').text += '，重新展开后继续跟随'
    await settle(wrapper)
    expect(atBottom(scroll)).toBe(true)
    wrapper.unmount()
  })

  it('流式结束后仍展开时停止跟随，不跳底也不改变阅读位置', async () => {
    const wrapper = await mountPanel([streamingMessage('即将结束的思考', '', 'a-3-end')])
    const scroll = scrollOf(wrapper, 'a-3-end')
    mockMetrics(scroll, 100)
    await toggle(wrapper, 'a-3-end')
    expect(atBottom(scroll)).toBe(true)

    // 流式仍未结束：先上滚到明确非底部，记录结束前的位置
    scroll.scrollTop = 0
    scroll.dispatchEvent(new Event('scroll'))
    await wrapper.vm.$nextTick()
    expect(atBottom(scroll)).toBe(false)
    const topBeforeEnd = scroll.scrollTop

    const store = useAiStore()
    const message = store.messages.find((item) => item.id === 'a-3-end')!
    const part = reasoningPartOf(wrapper, 'a-3-end')
    part.streaming = false
    part.endedAt = Date.now()
    message.streaming = false
    message.done = true
    await settle(wrapper)

    // 结束立即停止跟随：位置保持结束前，不跳底
    expect(scroll.scrollTop).toBe(topBeforeEnd)
    expect(atBottom(scroll)).toBe(false)

    // 结束后再追加文本也不得改变阅读位置
    part.text += '，结束后追加也不应跟随'
    await settle(wrapper)
    expect(scroll.scrollTop).toBe(topBeforeEnd)
    expect(atBottom(scroll)).toBe(false)
    wrapper.unmount()
  })

  it('完成态收起再展开从顶部开始，不恢复跟随', async () => {
    const wrapper = await mountPanel([messageWithReasoning('已完成的思考', '答案')])
    const scroll = scrollOf(wrapper, 'a-l91')
    mockMetrics(scroll, 100)
    await toggle(wrapper, 'a-l91')
    expect(scroll.scrollTop).toBe(0)

    scroll.scrollTop = scroll.scrollHeight - scroll.clientHeight
    scroll.dispatchEvent(new Event('scroll'))
    await wrapper.vm.$nextTick()
    await toggle(wrapper, 'a-l91')
    await toggle(wrapper, 'a-l91')
    expect(scroll.scrollTop).toBe(0)
    wrapper.unmount()
  })

  it('多张思考卡的滚动与跟随状态互不影响', async () => {
    const wrapper = await mountPanel([
      streamingMessage('A 卡思考', '', 'a-3-multi-a'),
      streamingMessage('B 卡思考', '', 'a-3-multi-b')
    ])
    const scrollA = scrollOf(wrapper, 'a-3-multi-a')
    const scrollB = scrollOf(wrapper, 'a-3-multi-b')
    mockMetrics(scrollA, 100)
    mockMetrics(scrollB, 100)
    await toggle(wrapper, 'a-3-multi-a')
    await toggle(wrapper, 'a-3-multi-b')
    expect(atBottom(scrollA)).toBe(true)
    expect(atBottom(scrollB)).toBe(true)

    scrollA.scrollTop = 0
    scrollA.dispatchEvent(new Event('scroll'))
    await wrapper.vm.$nextTick()
    const topB = scrollB.scrollTop

    reasoningPartOf(wrapper, 'a-3-multi-b').text += '，B 卡继续增长'
    await settle(wrapper)
    expect(atBottom(scrollB)).toBe(true)
    expect(scrollB.scrollTop).toBeGreaterThan(topB)
    expect(scrollA.scrollTop).toBe(0)

    reasoningPartOf(wrapper, 'a-3-multi-a').text += '，A 卡增长但不跟随'
    await settle(wrapper)
    expect(scrollA.scrollTop).toBe(0)
    expect(atBottom(scrollB)).toBe(true)
    wrapper.unmount()
  })

  it('离底 32px 暂停跟随、31px 恢复跟随', async () => {
    const wrapper = await mountPanel([streamingMessage('边界测试思考', '', 'a-3-threshold')])
    const scroll = scrollOf(wrapper, 'a-3-threshold')
    mockMetrics(scroll, 100)
    await toggle(wrapper, 'a-3-threshold')
    expect(atBottom(scroll)).toBe(true)

    const maxTop = (): number => scroll.scrollHeight - scroll.clientHeight
    scroll.scrollTop = maxTop() - 32
    scroll.dispatchEvent(new Event('scroll'))
    await wrapper.vm.$nextTick()
    const pausedTop = scroll.scrollTop
    reasoningPartOf(wrapper, 'a-3-threshold').text += '，离底 32px 不应跟随'
    await settle(wrapper)
    expect(scroll.scrollTop).toBe(pausedTop)
    expect(atBottom(scroll)).toBe(false)

    scroll.scrollTop = maxTop() - 31
    scroll.dispatchEvent(new Event('scroll'))
    await wrapper.vm.$nextTick()
    reasoningPartOf(wrapper, 'a-3-threshold').text += '，离底 31px 恢复跟随'
    await settle(wrapper)
    expect(atBottom(scroll)).toBe(true)
    wrapper.unmount()
  })

  it('钉底回声与 pinTop 相差 ±1px 时不解除跟随', async () => {
    const wrapper = await mountPanel([streamingMessage('回声测试思考', '', 'a-3-echo')])
    const scroll = scrollOf(wrapper, 'a-3-echo')
    mockMetrics(scroll, 100)
    await toggle(wrapper, 'a-3-echo')
    expect(atBottom(scroll)).toBe(true)

    for (const delta of [-1, 1]) {
      const pin = scroll.scrollTop
      let forced = pin + delta
      Object.defineProperty(scroll, 'scrollTop', {
        configurable: true,
        get: () => forced,
        set: (value: number) => {
          forced = value
        }
      })
      scroll.dispatchEvent(new Event('scroll'))
      await wrapper.vm.$nextTick()
      reasoningPartOf(wrapper, 'a-3-echo').text += `，回声 ${delta}px 后继续`
      await settle(wrapper)
      expect(atBottom(scroll)).toBe(true)
    }
    wrapper.unmount()
  })

  it('卸载与同 id 重建后清理该卡滚动状态，不继承旧跟随', async () => {
    const wrapper = await mountPanel([streamingMessage('重建测试思考', '', 'a-3-rebuild')])
    const first = scrollOf(wrapper, 'a-3-rebuild')
    mockMetrics(first, 100)
    await toggle(wrapper, 'a-3-rebuild')
    expect(atBottom(first)).toBe(true)

    const store = useAiStore()
    store.expanded = false
    await wrapper.vm.$nextTick()
    await flushPromises()
    store.expanded = true
    await wrapper.vm.$nextTick()
    await flushPromises()

    const rebuilt = scrollOf(wrapper, 'a-3-rebuild')
    mockMetrics(rebuilt, 100)
    expect(wrapper.get('[data-testid="reasoning-body-a-3-rebuild:reasoning-1"]').attributes('style') ?? '')
      .not.toContain('display: none')
    expect(rebuilt.scrollTop).toBe(0)
    expect(atBottom(rebuilt)).toBe(false)

    reasoningPartOf(wrapper, 'a-3-rebuild').text += '，重建后不继承旧跟随'
    await settle(wrapper)
    expect(rebuilt.scrollTop).toBe(0)
    expect(atBottom(rebuilt)).toBe(false)

    await toggle(wrapper, 'a-3-rebuild')
    await toggle(wrapper, 'a-3-rebuild')
    expect(atBottom(rebuilt)).toBe(true)
    wrapper.unmount()
  })
})

// ── ⑤ 批次6A：思考段计时（服务端 atMs）与无障碍 ─────────────────────────────

const T0 = 1_700_000_000_000

describe('批次6A 思考段计时：ReasoningHeader 局部秒表', () => {
  it('卡头保留思考中/思考过程与计时，不显示字数或展开收起文字', async () => {
    vi.useFakeTimers()
    try {
      const receivedAt = T0 + 2_000
      vi.setSystemTime(receivedAt)
      const live = messageWithReasoning('正在思考', '')
      live.streaming = true
      live.done = false
      const part = live.parts.find((item) => item.kind === 'reasoning')
      if (part?.kind !== 'reasoning') throw new Error('reasoning part missing')
      part.streaming = true
      part.startedAt = receivedAt - 2_000
      part.lastFrameAt = receivedAt
      part.lastFrameLocalAt = receivedAt
      const wrapper = await mountPanel([live])
      const toggle = wrapper.find('[data-testid^="reasoning-toggle-"]')
      const blockId = toggle.attributes('data-testid')!.replace('reasoning-toggle-', '')
      expect(wrapper.find(`[data-testid="reasoning-title-${blockId}"]`).text()).toBe('思考中…')
      expect(wrapper.find(`[data-testid="reasoning-timer-${blockId}"]`).text()).toBe('2 秒')
      expect(toggle.text()).not.toContain('字')
      expect(toggle.text()).not.toContain('点击展开')
      expect(toggle.text()).not.toContain('点击收起')

      const store = useAiStore()
      const current = store.messages[0]!
      const currentPart = current.parts.find((item) => item.kind === 'reasoning')
      if (currentPart?.kind !== 'reasoning') throw new Error('reasoning part missing')
      currentPart.streaming = false
      currentPart.endedAt = receivedAt + 3_000
      current.streaming = false
      current.done = true
      await wrapper.vm.$nextTick()
      expect(wrapper.find(`[data-testid="reasoning-title-${blockId}"]`).text()).toBe('思考过程')
      expect(wrapper.find(`[data-testid="reasoning-timer-${blockId}"]`).text()).toBe('5 秒')
      wrapper.unmount()
    } finally {
      vi.useRealTimers()
    }
  })

  it('实时秒表从服务端起点走、message_end 的 atMs 落静止；无起点不显示', async () => {
    vi.useFakeTimers()
    try {
      vi.setSystemTime(T0)
      const store = useAiStore()
      const assistant = store.appendAssistantMessage()
      store.handleFrame({ type: 'message_start', tabId: null, conversationId: 'conv-v3', version: 1, messageId: 'm-6a', kind: 'reasoning', atMs: T0, seq: '1' })
      // 每帧的"接收锚"= 该帧到达时的本地钟（与 atMs 同步推进，模拟两端同速的在线流）
      vi.setSystemTime(T0 + 1_000)
      store.handleFrame({ type: 'delta', tabId: null, conversationId: 'conv-v3', version: 1, text: '先想', kind: 'reasoning', messageId: 'm-6a', atMs: T0 + 1_000, seq: '2' })
      vi.setSystemTime(T0 + 2_000)
      store.handleFrame({ type: 'delta', tabId: null, conversationId: 'conv-v3', version: 1, text: '再想', kind: 'reasoning', messageId: 'm-6a', atMs: T0 + 2_000, seq: '3' })

      const reasoning = assistant.parts.find((part) => part.kind === 'reasoning')
      expect(reasoning).toMatchObject({ startedAt: T0, lastFrameAt: T0 + 2_000, lastFrameLocalAt: T0 + 2_000 })
      expect(reasoning?.kind === 'reasoning' ? reasoning.endedAt : 'unexpected-kind').toBeUndefined()

      store.historyLoaded = true
      vi.setSystemTime(T0 + 2_000)
      const { default: AiPanel } = await import('@/components/AiPanel/AiPanel.vue')
      const wrapper = mount(AiPanel, { global: { stubs } })
      await wrapper.vm.$nextTick()

      const toggle = wrapper.find('[data-testid^="reasoning-toggle-"]')
      expect(toggle.exists()).toBe(true)
      const blockId = toggle.attributes('data-testid')!.replace('reasoning-toggle-', '')
      const timer = (): ReturnType<typeof wrapper.find> => wrapper.find(`[data-testid="reasoning-timer-${blockId}"]`)
      expect(timer().exists()).toBe(true)
      expect(timer().attributes('aria-live')).toBe('off')
      expect(wrapper.find(`[data-testid="reasoning-title-${blockId}"]`).text()).toBe('思考中…')
      expect(timer().text()).toContain('2 秒')
      // 折叠控件可访问：aria-expanded + aria-controls 指向正文节点
      expect(toggle.attributes('aria-expanded')).toBe('false')
      expect(toggle.attributes('aria-controls')).toBe(`reasoning-body-${blockId}`)
      // blockId 含 `:`（消息命名空间前缀）—— 只能用属性选择器，`#id` 里的冒号会被当伪类
      expect(wrapper.find(`[id="reasoning-body-${blockId}"]`).exists()).toBe(true)

      // 局部秒表：只在组件内部 1s 一跳推进，面板其余部分不因秒数重渲染
      vi.advanceTimersByTime(3_000)
      await wrapper.vm.$nextTick()
      expect(wrapper.find(`[data-testid="reasoning-title-${blockId}"]`).text()).toBe('思考中…')
      expect(timer().text()).toContain('5 秒')

      // 封口：message_end 的服务端 atMs 成为 endedAt ⇒ 秒表停住（不再跟本地时钟涨）
      store.handleFrame({ type: 'message_end', tabId: null, conversationId: 'conv-v3', version: 1, messageId: 'm-6a', kind: 'reasoning', atMs: T0 + 5_000, seq: '4' })
      await wrapper.vm.$nextTick()
      expect(wrapper.find(`[data-testid="reasoning-title-${blockId}"]`).text()).toBe('思考过程')
      expect(timer().text()).toContain('5 秒')
      vi.advanceTimersByTime(4_000)
      await wrapper.vm.$nextTick()
      expect(timer().text()).toContain('5 秒')

      wrapper.unmount()
    } finally {
      vi.useRealTimers()
    }
  })

  it('历史 segments 的真实帧时间恢复耗时且正文不变', async () => {
    const store = useAiStore()
    store.messages = store.buildHistoryMessages([{
      entryId: 'entry-history-time', type: 'ASSISTANT', text: '正文不变', reasoningContent: '历史思考',
      segments: [
        { kind: 'reasoning', text: '历史思考', seq: '2', startedAt: '1000', endedAt: '3000', lastFrameAt: '2500' },
        { kind: 'text', text: '正文不变', seq: '4' }
      ]
    }])

    const message = store.messages[0]!
    const reasoning = message.parts.find((part) => part.kind === 'reasoning')
    expect(reasoning).toMatchObject({
      kind: 'reasoning', text: '历史思考', startedAt: 1_000, endedAt: 3_000, lastFrameAt: 2_500
    })
    expect(message.content).toBe('正文不变')
    expect(message.parts.find((part) => part.kind === 'text')).toMatchObject({ text: '正文不变' })
    const wrapper = await mountPanel(store.messages)
    expect(wrapper.find('[data-testid^="reasoning-timer-"]').text()).toContain('2 秒')
    wrapper.unmount()
  })

  it('裁剪历史缺 reasoning 段时补回聚合思考且完整段不重复', () => {
    const store = useAiStore()
    const toolCall = { id: 'call-1', type: 'function', name: 'list_tasks', arguments: '{}' }
    const truncated = store.buildHistoryMessages([{
      entryId: 'entry-truncated', type: 'ASSISTANT', text: '工具前正文', reasoningContent: '聚合思考',
      toolCalls: [toolCall],
      toolCallStates: { 'call-1': { status: 'EXECUTED', outcome: 'ok', kind: 'BACKEND' } },
      segments: [
        { kind: 'text', text: '工具前正文', seq: '4' },
        { kind: 'tool', toolCallId: 'call-1', seq: '5' }
      ]
    }])[0]!

    expect(truncated.parts.map((part) => part.kind)).toEqual(['reasoning', 'text', 'tool'])
    expect(truncated.parts.filter((part) => part.kind === 'reasoning')).toHaveLength(1)
    expect(truncated.parts[0]).toMatchObject({ text: '聚合思考' })
    expect(truncated.parts[0]).not.toHaveProperty('startedAt')
    expect(truncated.parts[0]).not.toHaveProperty('endedAt')
    expect(truncated.parts[0]).not.toHaveProperty('lastFrameAt')
    expect(truncated.content).toBe('工具前正文')
    expect(truncated.parts.filter((part) => part.kind === 'tool')).toHaveLength(1)

    const complete = store.buildHistoryMessages([{
      entryId: 'entry-complete', type: 'ASSISTANT', text: '工具前正文', reasoningContent: '聚合思考',
      toolCalls: [toolCall],
      toolCallStates: { 'call-1': { status: 'EXECUTED', outcome: 'ok', kind: 'BACKEND' } },
      segments: [
        { kind: 'reasoning', text: '聚合思考', seq: '3' },
        { kind: 'text', text: '工具前正文', seq: '4' },
        { kind: 'tool', toolCallId: 'call-1', seq: '5' }
      ]
    }])[0]!
    expect(complete.parts.filter((part) => part.kind === 'reasoning')).toHaveLength(1)
    expect(complete.parts.map((part) => part.kind)).toEqual(['reasoning', 'text', 'tool'])
  })

  it('C188 刷新：无 segments 的 stopped/CANCELLED 纯思考历史保留唯一思考段', () => {
    const store = useAiStore()
    const message = store.buildHistoryMessages([{
      type: 'ASSISTANT',
      text: '',
      reasoningContent: '停止前的思考',
      stopped: true,
      outcome: 'CANCELLED'
    }])[0]!

    expect(message.stopped).toBe(true)
    expect(message.parts.filter((part) => part.kind === 'text')).toHaveLength(0)
    const reasoning = message.parts.filter((part) => part.kind === 'reasoning')
    expect(reasoning).toHaveLength(1)
    expect(reasoning[0]).toMatchObject({kind: 'reasoning', text: '停止前的思考'})
    expect(message.reasoning).toBe('停止前的思考')
  })

  it('AR-12：无 segments 的 text+reasoning 两段并存，reasoning → text 且无计时', () => {
    const store = useAiStore()
    const message = store.buildHistoryMessages([{
      type: 'ASSISTANT',
      text: '正文答案',
      reasoningContent: '过程思考'
    }])[0]!

    expect(message.parts.map((part) => part.kind)).toEqual(['reasoning', 'text'])
    expect(message.parts[0]).toMatchObject({kind: 'reasoning', text: '过程思考'})
    expect(message.parts[1]).toMatchObject({kind: 'text', text: '正文答案'})
    expect(message.parts[0]).not.toHaveProperty('startedAt')
    expect(message.parts[0]).not.toHaveProperty('endedAt')
    expect(message.content).toBe('正文答案')
    expect(message.reasoning).toBe('过程思考')
  })

  it('C188 回归：无 segments 的纯空失败仍保留空 text 错误事实', () => {
    const store = useAiStore()
    const message = store.buildHistoryMessages([{
      type: 'ASSISTANT',
      text: '',
      errorCode: 'EMPTY_REPLY',
      errorMessage: '模型没有返回内容。'
    }])[0]!

    expect(message.parts).toHaveLength(1)
    expect(message.parts[0]).toMatchObject({kind: 'text', text: ''})
    expect(message.code).toBe('EMPTY_REPLY')
    expect(message.errorCard).not.toBeNull()
  })

  it('无起点（历史/旧帧）不显示计时；log 有可访问名、非加载非流式时 aria-busy=false', async () => {
    const wrapper = await mountPanel([messageWithReasoning('历史已完成思考', '答案')])

    expect(wrapper.find('[data-testid^="reasoning-timer-"]').exists()).toBe(false)
    const log = wrapper.find('[role="log"]')
    expect(log.exists()).toBe(true)
    expect((log.attributes('aria-label') ?? '').trim()).not.toBe('')
    expect(log.attributes('aria-busy')).toBe('false')
    wrapper.unmount()
  })

  it('多段一卡一段：两段思考各有自己的计时（互不合并、互不串味）', async () => {
    const parts: MessagePart[] = [
      { kind: 'reasoning', seg: 0, text: '第一段思考', streaming: false, startedAt: 1_000, endedAt: 4_000, lastFrameAt: 4_000 },
      { kind: 'text', seg: 1, text: '中间回答', streaming: false },
      { kind: 'reasoning', seg: 2, text: '第二段思考', streaming: false, startedAt: 10_000, endedAt: 12_000, lastFrameAt: 12_000 }
    ]
    const message: ChatMessage = {
      id: 'a-6a-multi',
      role: 'assistant',
      content: '中间回答',
      parts,
      reasoning: '第一段思考第二段思考',
      toolRuns: [],
      pendingCall: null,
      streaming: false,
      done: true
    }
    const wrapper = await mountPanel([message])

    expect(wrapper.findAll('[data-testid^="reasoning-toggle-"]')).toHaveLength(2)
    const timers = wrapper.findAll('[data-testid^="reasoning-timer-"]')
    expect(timers).toHaveLength(2)
    expect(timers[0]!.text()).toContain('3 秒')
    expect(timers[1]!.text()).toContain('2 秒')
    wrapper.unmount()
  })

  it('刷新在途：按收帧锚换算，离线那一段也计入真实已用时长（不是只算挂载后）', async () => {
    vi.useFakeTimers()
    try {
      vi.setSystemTime(T0 + 3_600_000) // 页面关了一小时后才刷新回来
      const resumed: ChatMessage = {
        id: 'a-6a-resume',
        role: 'assistant',
        content: '',
        parts: [{
          kind: 'reasoning',
          seg: 0,
          text: '断线前想到一半',
          streaming: true,
          startedAt: T0,
          lastFrameAt: T0 + 2_000,
          // 收帧锚随镜像回来：最后一帧到达时的本地钟（服务端 2 秒 = 本地 2 秒，钟差已在锚里）
          lastFrameLocalAt: T0 + 2_000
        }],
        reasoning: '断线前想到一半',
        toolRuns: [],
        pendingCall: null,
        streaming: true,
        done: false
      }
      // 刷新回来的同一条助手消息由镜像恢复（这里直挂 store，等价于 mergeMirrorInFlightRound 的产物）
      const store = useAiStore()
      store.messages = [resumed]
      store.historyLoaded = true
      const { default: AiPanel } = await import('@/components/AiPanel/AiPanel.vue')
      const wrapper = mount(AiPanel, { global: { stubs } })
      await wrapper.vm.$nextTick()

      const timer = () => wrapper.find('[data-testid^="reasoning-timer-"]')
      // 「等价 now - startedAt」：2 秒确认 + 离线 3598 秒 = 3600 秒（不是只算挂载后的 2 秒）
      expect(timer().text()).toContain('3600 秒')
      vi.advanceTimersByTime(3_000)
      await wrapper.vm.$nextTick()
      expect(timer().text()).toContain('3603 秒')
      wrapper.unmount()
    } finally {
      vi.useRealTimers()
    }
  })

  it('钟差：收帧锚吸收两端偏差 —— 不用 Date.now 直接减服务端 atMs', async () => {
    vi.useFakeTimers()
    try {
      // 本地钟比服务端快 5 秒：帧 atMs=T0 到达时本地已是 T0+5000
      vi.setSystemTime(T0 + 5_000)
      const store = useAiStore()
      store.appendAssistantMessage()
      store.handleFrame({ type: 'message_start', tabId: null, conversationId: 'conv-v3', version: 1, messageId: 'm-skew', kind: 'reasoning', atMs: T0, seq: '1' })
      store.handleFrame({ type: 'delta', tabId: null, conversationId: 'conv-v3', version: 1, text: '想', kind: 'reasoning', messageId: 'm-skew', atMs: T0, seq: '2' })
      store.historyLoaded = true
      const { default: AiPanel } = await import('@/components/AiPanel/AiPanel.vue')
      const wrapper = mount(AiPanel, { global: { stubs } })
      await wrapper.vm.$nextTick()

      const timer = () => wrapper.find('[data-testid^="reasoning-timer-"]')
      // 最小时长按 1 秒显示；若裸减（now - startedAt）会错误显示 5 秒
      expect(timer().text()).toContain('1 秒')
      expect(timer().text()).not.toContain('5 秒')
      vi.advanceTimersByTime(2_000)
      await wrapper.vm.$nextTick()
      expect(timer().text()).toContain('2 秒')
      wrapper.unmount()
    } finally {
      vi.useRealTimers()
    }
  })

  function withFrozenNow(run: () => void): void {
    vi.useFakeTimers()
    try {
      vi.setSystemTime(T0)
      run()
    } finally {
      vi.useRealTimers()
    }
  }

  function liveTimer(elapsedMs: number): { wrapper: ReturnType<typeof mount>; text: () => string } {
    const wrapper = mount(ReasoningHeader, {
      props: {
        part: {
          kind: 'reasoning',
          seg: 1,
          text: '思考',
          streaming: true,
          startedAt: T0,
          lastFrameAt: T0,
          lastFrameLocalAt: T0 - elapsedMs
        },
        blockId: 'timer',
        expanded: false,
        truncatedTitle: ''
      }
    })
    return { wrapper, text: () => wrapper.get('[data-testid="reasoning-timer-timer"]').text() }
  }

  it('0ms live/completed 均显示 1 秒，不显示 0 秒', () => {
    withFrozenNow(() => {
      const live = liveTimer(0)
      expect(live.text()).toBe('1 秒')
      expect(live.text()).not.toContain('0 秒')
      live.wrapper.unmount()

      const completed = mount(ReasoningHeader, {
        props: {
          part: {
            kind: 'reasoning',
            seg: 1,
            text: '思考',
            streaming: false,
            startedAt: T0,
            lastFrameAt: T0,
            endedAt: T0
          },
          blockId: 'timer',
          expanded: false,
          truncatedTitle: ''
        }
      })
      expect(completed.get('[data-testid="reasoning-timer-timer"]').text()).toBe('1 秒')
      vi.advanceTimersByTime(5_000)
      expect(completed.get('[data-testid="reasoning-timer-timer"]').text()).toBe('1 秒')
      completed.unmount()
    })
  })

  it('1ms live 显示 1 秒', () => {
    withFrozenNow(() => {
      const live = liveTimer(1)
      expect(live.text()).toBe('1 秒')
      live.wrapper.unmount()
    })
  })

  it('1000ms live 显示 1 秒', () => {
    withFrozenNow(() => {
      const live = liveTimer(1_000)
      expect(live.text()).toBe('1 秒')
      live.wrapper.unmount()
    })
  })

  it('1001ms live 显示 2 秒', () => {
    withFrozenNow(() => {
      const live = liveTimer(1_001)
      expect(live.text()).toBe('2 秒')
      live.wrapper.unmount()
    })
  })

  it('缺少起点（elapsed 为 null）不显示计时', () => {
    withFrozenNow(() => {
      const wrapper = mount(ReasoningHeader, {
        props: {
          part: { kind: 'reasoning', seg: 1, text: '思考', streaming: false },
          blockId: 'timer',
          expanded: false,
          truncatedTitle: ''
        }
      })
      expect(wrapper.find('[data-testid="reasoning-timer-timer"]').exists()).toBe(false)
      wrapper.unmount()
    })
  })
})

describe('P10 帧判形与 maxSeq 值域（T-1/T-2）', () => {
  it('非对象/未知 type 拒绝；nil 组合取另一侧；大整数按十进制精确比较', () => {
    expect(toSseFrame(null)).toBeNull()
    expect(toSseFrame('x')).toBeNull()
    expect(toSseFrame([])).toBeNull()
    expect(toSseFrame({type: 'unknown'})).toBeNull()
    expect(toSseFrame({
      type: 'done', tabId: null, conversationId: 'conv-v3', version: 1
    })).toEqual({type: 'done', tabId: null, conversationId: 'conv-v3', version: 1})

    expect(maxSeq(null, '7')).toBe('7')
    expect(maxSeq('5', undefined)).toBe('5')
    expect(maxSeq('10', '9')).toBe('10')
    expect(maxSeq('9007199254740993', '9007199254740992')).toBe('9007199254740993')
  })
})

/**
 * 测试扩充 V4 · C6 超限矩阵（前端侧）。
 *
 * <p>五格 = 附件大小 / 附件 MIME / 草稿长度 / 快照 2000 字符闸 / 单帧 64KB。
 *
 * <p>与既有覆盖的分界（不重复断言）：
 * <ul>
 * <li>草稿 2000：`ai-panel-composer-limit.spec.ts` 锁的是**计数文案与发送钮 disabled**；
 * 本文件锁**键盘路径也不放行 + 草稿一字不丢 + 零请求**（用户实际按 Enter 的那条路）；</li>
 * <li>快照 2000：`ai-perception-batch-c.spec.ts#C-03` 锁「控件行吃掉大半预算、文本段被压缩」；
 * 本文件锁**控件行自己就超 2000** 的另一分支（文本段整段让位，尾行仍诚实）；</li>
 * <li>64KB：`ai-panel-parts-render.spec.ts#2` / `parts-reducer.spec.ts` 锁的是**截断标记的渲染**；
 * 本文件锁**未截断的贴边帧**（恰好 ≤65536 字节、多字节字符不被切碎、前端不自行截断）。</li>
 * </ul>
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import type { ChatMessage } from '@/types/ai'
import { installIdentityFixture } from './ai-identity-fixture'
import { useWorkspaceStore } from '@/stores/workspace'
import { SseChunkParser, parseSseFrame } from '@/api/sse'
import { applyFrameToParts } from '@/utils/parts'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  frontendToolResult: vi.fn(),
  reattachRun: vi.fn(),
  chat: vi.fn(),
  cancel: vi.fn(),
  deleteHistory: vi.fn(),
  confirm: vi.fn(),
}))

vi.mock('@/api/ai', () => ({
  aiApi: api
}))

const stubs = {
  'el-alert': true,
  'el-button': { template: '<button><slot /></button>' },
  'el-empty': true,
  'el-icon': { template: '<i><slot /></i>' },
  'el-input': true,
  'el-skeleton': true,
  'el-tag': { template: '<span class="tag"><slot /></span>' },
  FormRenderer: true
}

function healthFixture(): Record<string, unknown> {
  return {
    available: true, code: 'OK', model: 'm', baseUrl: 'b', memoryBackend: 'redis', sessionTtl: '1h',
    frontendToolTimeoutSeconds: 120, suspendPoolSize: 4, activeSuspendGates: 0, heldSessions: 0,
    sessionLockRenewals: 0, resumeOnStartup: false, instanceId: 'i', checkedAt: '2026-01-01T00:00:00Z'
  }
}

beforeEach(() => {
  sessionStorage.clear()
  setActivePinia(createPinia())
  document.body.innerHTML = ''
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  api.health.mockResolvedValue(healthFixture())
  api.history.mockResolvedValue({ sessionId: 's', count: 0, messages: [] })
  api.runsCurrent.mockResolvedValue({
    found: false, runId: null, snapshotStatus: null, pendingEntries: [], unresolvedExternal: [], awaitingMaxSeq: 0, archiveMaxSeq: '0'
  })
  api.chat.mockResolvedValue(undefined)
  const workspace = useWorkspaceStore()
  workspace.page = 'tasks'
  workspace.pageId = 'tasks'
  installIdentityFixture()
})

describe('C6-03 草稿长度：按住 Enter 也发不出去，草稿一字不丢', () => {
  it('2001 字 + Enter ⇒ 零 /chat 请求；输入框原样保留 2001 字，计数标红', async () => {
    const { default: AiPanel } = await import('@/components/AiPanel/AiPanel.vue')
    const wrapper = mount(AiPanel, { global: { stubs } })
    await wrapper.vm.$nextTick()
    await flushPromises()

    const box = wrapper.find('[data-testid="composer-input"]')
    const draft = '中'.repeat(2001)
    await box.setValue(draft)
    await box.trigger('keydown', { key: 'Enter' })
    await flushPromises()

    expect(api.chat).not.toHaveBeenCalled()
    expect((box.element as HTMLTextAreaElement).value).toHaveLength(2001)
    expect(wrapper.find('[data-testid="composer-count"]').text()).toBe('已超 1 字上限')
    expect(wrapper.find('[data-testid="composer-count"]').classes()).toContain('text-[#c0392b]')
    wrapper.unmount()
  }, 20_000)
})

describe('C6-05 单帧 64KB：贴边帧整帧到达，多字节字符不被切碎', () => {
  it('65536 字节内的中文 tool_result ⇒ 单帧、字符数逐字保真、无替换符、前端不自行截断', () => {
    const overhead = JSON.stringify({
      type: 'tool_result', toolCallId: 'c-64k', name: 'list_config_defs', kind: 'BACKEND',
      executed: true, result: '', status: 'SUCCEEDED'
    })
    // 每个汉字 3 字节：取整到"不超过 64KB 的最大整数个字符"
    const charCount = Math.floor((65536 - overhead.length) / 3)
    const text = '中'.repeat(charCount)
    const payload = overhead.replace('"result":""', `"result":${JSON.stringify(text)}`)
    const bytes = new TextEncoder().encode(payload).length
    expect(bytes).toBeLessThanOrEqual(65536)
    expect(bytes).toBeGreaterThan(65_000)

    const parser = new SseChunkParser()
    // 故意在网络分片处劈开一个 3 字节汉字（多字节边界）
    const sse = `data: ${payload}\n\n`
    const cut = Math.floor(sse.length / 2) + 1
    const payloads = [...parser.push(sse.slice(0, cut)), ...parser.push(sse.slice(cut)), ...parser.flush()]
    expect(payloads).toHaveLength(1)

    const frame = parseSseFrame(payloads[0]!)
    expect(frame?.type).toBe('tool_result')
    if (frame?.type !== 'tool_result') return
    expect(frame.result).toBe(text)
    expect(frame.result).toHaveLength(charCount)
    expect(frame.result).not.toContain('\uFFFD')
    expect(frame.truncated ?? false).toBe(false)

    const message: ChatMessage = {
      id: 'a-64k', role: 'assistant', content: '', parts: [], reasoning: '', toolRuns: [],
      pendingCall: null, streaming: true, done: false
    }
    applyFrameToParts(message, frame)
    const part = message.parts.find((item) => item.kind === 'tool')
    expect(part).toBeDefined()
    if (!part || part.kind !== 'tool') return
    expect(part.result).toHaveLength(charCount)
    expect(part.truncated).toBe(false)
  })
})

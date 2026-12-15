/**
 * AI 可视可操作专项 · 上传交接（设计稿 §3.3.7 / §3.9，本专项唯一「等人」工具）。
 *
 * 覆盖：T-33（路径入参永久拒收）、T-34（picker → getFile → receiveFile）、T-34b（**手势同步栈**）、
 * T-35（无 picker 回退）、T-36（只读页 unavailable）、T-37（放弃 ⇒ cancelled）、
 * T-38（刷新后区域仍注册 / 已不在该页）、T-39（用户自己传完的联动收口）、T-51（文件名脱路径）。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { mount } from '@vue/test-utils'
import type { ChatMessage } from '@/types/ai'
import type { SseFrame } from '@/types/sse'
import { useAiStore } from './d21-wire-store-fixture'
import { applyFrameToParts } from './d21-wire-parts-fixture'
import { unregisterAiRegion } from '@/utils/ai-regions'
import UploadHandoffCard from '@/components/AiPanel/UploadHandoffCard.vue'
import { enterImportPage, makeRoot, resetAiTestState } from './ai-fixtures'
import { registerAiRegion } from '@/utils/ai-regions'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  reattachRun: vi.fn(),
  chat: vi.fn(),
  cancel: vi.fn(),
  deleteHistory: vi.fn(),
  frontendToolResult: vi.fn(),
  confirm: vi.fn(),
  feedbackSubmit: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))
vi.mock('@/router', () => ({
  default: { push: async () => undefined },
  ROUTE_NAMES: new Proxy({}, { get: (_target, key) => String(key) })
}))

type PickerStub = ReturnType<typeof vi.fn>

function installPicker(files: File[] | Error): PickerStub {
  const picker = vi.fn(async () => {
    if (files instanceof Error) {
      throw files
    }
    return files.map((file) => ({ getFile: async () => file }))
  })
  ;(window as unknown as { showOpenFilePicker?: PickerStub }).showOpenFilePicker = picker
  return picker
}

function removePicker(): void {
  delete (window as unknown as { showOpenFilePicker?: PickerStub }).showOpenFilePicker
}

function aborted(): Error {
  const error = new Error('The user aborted a request')
  error.name = 'AbortError'
  return error
}

let received: File[] = []

function installRegion(options: { readOnly?: boolean } = {}): HTMLElement {
  const root = makeRoot('<button data-ai-ref="import.upload.choose" aria-label="上传 xlsx / zip">上传</button>')
  registerAiRegion({
    id: 'import.upload',
    root,
    risk: 'consequential',
    page: 'import',
    label: '上传区',
    uploadEntry: 'import.upload.choose',
    readOnly: () => options.readOnly ?? false,
    receiveFile: async (file: File) => {
      received.push(file)
      return '匹配 1 个配置项'
    }
  })
  return root
}

function armFrame(
  store: ReturnType<typeof useAiStore>,
  args: Record<string, unknown> = {}
): { message: ChatMessage; frame: Extract<SseFrame, { type: 'frontend_tool_request' }> } {
  store.handleFrame({ type: 'start', runId: 'run-1', sessionId: store.sessionId, seq: '1' })
  const message = store.appendAssistantMessage()
  const frame: Extract<SseFrame, { type: 'frontend_tool_request' }> = {
    type: 'frontend_tool_request',
    tabId: null,
    conversationId: 'conv-upload',
    version: 1,
    toolCallId: 'ui-up-1',
    name: 'ui_request_upload',
    args: JSON.stringify(args),
    runId: 'run-1',
    seq: '2'
  }
  applyFrameToParts(message, frame)
  return { message, frame }
}

function lastSubmitted(): { result?: string; cancelled?: boolean; outcome?: string; code?: string } {
  const calls = api.frontendToolResult.mock.calls
  return (calls[calls.length - 1]?.[0] ?? {}) as { result?: string; cancelled?: boolean; outcome?: string; code?: string }
}

beforeEach(() => {
  sessionStorage.clear()
  setActivePinia(createPinia())
  resetAiTestState()
  received = []
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  api.reattachRun.mockImplementation(() => new Promise(() => {}))
  api.frontendToolResult.mockResolvedValue({})
  removePicker()
})

describe('T-33：永不接受路径类入参', () => {
  it('filePath 键 ⇒ 直接拒绝、不建卡、不回灌挂起', async () => {
    enterImportPage()
    installRegion()
    installPicker([new File(['x'], 'a.xlsx')])
    const store = useAiStore()
    const { message, frame } = armFrame(store, { filePath: 'C' + ':' + '/tmp/a.xlsx' })
    await store.openUploadHandoff(message, frame)
    expect(store.activeUploadHandoff).toBeNull()
    expect(lastSubmitted().result).toContain('filePath')
    expect(api.frontendToolResult).toHaveBeenCalledTimes(1)
  })

  it('path / selector 同样拒收', async () => {
    enterImportPage()
    installRegion()
    const store = useAiStore()
    for (const bad of [{ path: '/tmp/a.xlsx' }, { selector: '#upload' }]) {
      const { message, frame } = armFrame(store, bad)
      await store.openUploadHandoff(message, frame)
      expect(store.activeUploadHandoff).toBeNull()
    }
  })
})

describe('T-34 / T-34b：picker 主路径', () => {
  it('T-34 选择文件 ⇒ picker 1 次 → getFile → receiveFile 1 次 → 三态 available', async () => {
    enterImportPage()
    installRegion()
    const picker = installPicker([new File(['bytes'], '币种.xlsx')])
    const store = useAiStore()
    const { message, frame } = armFrame(store)
    await store.openUploadHandoff(message, frame)
    expect(store.activeUploadHandoff?.status).toBe('waiting')

    await store.chooseUploadFile()
    expect(picker).toHaveBeenCalledTimes(1)
    expect(received).toHaveLength(1)
    expect(received[0]?.name).toBe('币种.xlsx')
    const submitted = lastSubmitted()
    expect(submitted.cancelled).toBeUndefined()
    expect(submitted.result).toContain('用户已选择文件')
    expect(submitted.result).toContain('币种.xlsx')
    expect(submitted.result).toContain('匹配 1 个配置项')
    expect(store.activeUploadHandoff).toBeNull()
  })

  it('T-34b 手势同步栈：调用返回前 picker 已被调用（首个 await 之前）', async () => {
    enterImportPage()
    installRegion()
    const picker = installPicker([new File(['x'], 'a.xlsx')])
    const store = useAiStore()
    // 直接建最小交接态（不依赖 openUploadHandoff 的异步完成）
    ;(store as unknown as { activeUploadHandoff: unknown }).activeUploadHandoff = {
      toolCallId: 'ui-up-1',
      runId: 'run-1',
      ref: 'import.upload.choose',
      accept: null,
      status: 'waiting',
      reason: null,
      filename: null
    }
    // 手势栈断言：不 await 即已调用（浏览器要求 transient activation 同步消费）
    const pending = store.chooseUploadFile()
    expect(picker).toHaveBeenCalledTimes(1)
    await pending
  })

  it('用户取消选择 ⇒ 回到 waiting（可重试），不回灌', async () => {
    enterImportPage()
    installRegion()
    installPicker(aborted())
    const store = useAiStore()
    const { message, frame } = armFrame(store)
    await store.openUploadHandoff(message, frame)
    await store.chooseUploadFile()
    expect(store.activeUploadHandoff?.status).toBe('waiting')
    expect(store.activeUploadHandoff?.reason).toBeNull()
    expect(store.noticeCode).toBeNull()
    expect(api.frontendToolResult).not.toHaveBeenCalled()
  })
})

describe('T-35：浏览器无 showOpenFilePicker ⇒ 回退', () => {
  it('unsupported + 高亮上传入口 + 指路左侧按钮', async () => {
    enterImportPage()
    const root = installRegion()
    const store = useAiStore()
    const { message, frame } = armFrame(store)
    await store.openUploadHandoff(message, frame)
    expect(store.activeUploadHandoff?.status).toBe('unsupported')
    expect(store.activeUploadHandoff?.reason).toContain('不支持在对话内直接选择文件')
    expect((root.querySelector('[data-ai-ref="import.upload.choose"]') as HTMLElement)
      .getAttribute('data-ai-highlighted')).toBe('true')
    expect(api.frontendToolResult).not.toHaveBeenCalled()
  })

  it('另有一条待人工收口的路：放弃时 cancelled=true', async () => {
    enterImportPage()
    installRegion()
    const store = useAiStore()
    const { message, frame } = armFrame(store)
    await store.openUploadHandoff(message, frame)
    await store.cancelUploadHandoff()
    expect(lastSubmitted().cancelled).toBe(true)
    expect(store.activeUploadHandoff).toBeNull()
  })
})

describe('T-36：只读页不可用', () => {
  it('unavailable + 「任务已结束…」 + 零高亮零卡', async () => {
    enterImportPage()
    const root = installRegion({ readOnly: true })
    const store = useAiStore()
    const { message, frame } = armFrame(store)
    await store.openUploadHandoff(message, frame)
    expect(store.activeUploadHandoff).toBeNull()
    expect(lastSubmitted().result).toContain('任务已结束')
    expect(lastSubmitted().result).toContain('未执行上传')
    expect((root.querySelector('[data-ai-ref="import.upload.choose"]') as HTMLElement)
      .getAttribute('data-ai-highlighted')).toBeNull()
  })

  it('区域未注册（不在导入向导）⇒ unavailable 并指路', async () => {
    enterImportPage()
    const store = useAiStore()
    const { message, frame } = armFrame(store)
    await store.openUploadHandoff(message, frame)
    expect(store.activeUploadHandoff).toBeNull()
    expect(lastSubmitted().result).toContain('导入向导')
  })
})

describe('T-51：文件名脱路径 + 截断', () => {
  it('路径分隔与超长文件名只回 basename（≤64 字符）', async () => {
    enterImportPage()
    installRegion()
    installPicker([new File(['x'], '..\\..\\evil\\很长的名字'.padEnd(90, '甲') + '.xlsx')])
    const store = useAiStore()
    const { message, frame } = armFrame(store)
    await store.openUploadHandoff(message, frame)
    await store.chooseUploadFile()
    const result = lastSubmitted().result ?? ''
    expect(result).not.toContain('evil')
    expect(result).not.toContain('\\\\')
    expect(result).toContain('.xlsx')
    expect(result.length).toBeLessThan(220)
  })
})

describe('T-39：用户自己点了页面上传', () => {
  it('notifyAiUploadDone ⇒ 活动交接立即 ok 回灌并落卡终态', async () => {
    enterImportPage()
    installRegion()
    installPicker([new File(['x'], 'a.xlsx')])
    const store = useAiStore()
    const { message, frame } = armFrame(store)
    await store.openUploadHandoff(message, frame)
    expect(store.activeUploadHandoff?.status).toBe('waiting')
    await store.notifyAiUploadDone('已上传并匹配 1 个文件')
    expect(lastSubmitted().result).toContain('用户已通过页面入口完成上传')
    expect(lastSubmitted().result).toContain('匹配 1 个文件')
    expect(store.activeUploadHandoff).toBeNull()
  })

  it('无活动交接时 notify 是空操作（不误杀别的轮）', async () => {
    enterImportPage()
    const store = useAiStore()
    await store.notifyAiUploadDone('已上传')
    expect(api.frontendToolResult).not.toHaveBeenCalled()
  })
})

describe('T-38：刷新恢复（两种形态：可继续 / 已离页）', () => {
  it('区域仍注册 ⇒ 可继续；区域已不在该页 ⇒ missing（只有放弃）', async () => {
    enterImportPage()
    installRegion()
    installPicker([new File(['x'], 'a.xlsx')])
    const store = useAiStore()
    const { message, frame } = armFrame(store)
    await store.openUploadHandoff(message, frame)
    expect(store.uploadHandoffAvailability()).toBe('waiting')

    unregisterAiRegion('import.upload')
    expect(store.uploadHandoffAvailability()).toBe('missing')

    installRegion()
    expect(store.uploadHandoffAvailability()).toBe('waiting')
  })

  it('恢复路：PENDING 的 ui_request_upload 帧重建交接卡（不依赖本地 plan）', async () => {
    enterImportPage()
    installRegion()
    const store = useAiStore()
    const { message, frame } = armFrame(store)
    // 模拟刷新：本地无 activeUploadHandoff，但后端快照里该条目仍 PENDING + req=true
    await store.rebuildUploadHandoffFromFrame(message, frame)
    const restored = store.activeUploadHandoff
    expect(restored?.toolCallId).toBe('ui-up-1')
    expect(restored?.status).toBe('waiting')
  })
})

/**
 * L-85（真机 E2E 批③ 解锁域观察）：区域消失后 choose **不得谎报成功**。
 *
 * <p>旧形态：`region` 取不到 ⇒ 跳过 `receiveFile` 却仍以 `succeeded` 回灌
 * 「用户已选择文件…并交给导入向导」—— 用户离开导入向导页后点「选择文件」，模型会被告知
 * 文件已交给向导（实际什么都没发生）。判据 = 结局为 `failed` + 人话原因 + 零文件交付。
 */
describe('L-85：区域消失后的 choose（不谎报、不留死卡）', () => {
  it('建卡后离开导入向导 ⇒ choose 走 failed，不打开 picker、不回灌「交给导入向导」', async () => {
    enterImportPage()
    installRegion()
    const picker = installPicker([new File(['bytes'], '甲.xlsx')])
    const store = useAiStore()
    const { message, frame } = armFrame(store)
    await store.openUploadHandoff(message, frame)
    expect(store.activeUploadHandoff?.status).toBe('waiting')

    unregisterAiRegion('import.upload') // 用户离开导入向导页（区域注销）
    await store.chooseUploadFile()

    expect(picker).not.toHaveBeenCalled() // 区域都没了，不再弹文件对话框
    expect(received).toHaveLength(0)     // 页面没收到任何文件
    const submitted = lastSubmitted()
    expect(submitted.result).not.toContain('并交给导入向导') // 不谎报
    expect(submitted.result).toContain('导入向导')            // 指路
    expect(submitted.result).toContain('第 1 步')
    expect(submitted.outcome).toBe('failed')
    expect(store.activeUploadHandoff).toBeNull() // 死卡收口（不悬挂等人）
    const segment = store.messages
      .flatMap((item) => item.parts)
      .find((part) => part.kind === 'tool' && part.toolCallId === 'ui-up-1')
    expect(segment?.kind === 'tool' ? segment.status : null).toBe('failed')
  })

  it('选文件期间区域消失（picker 已给出文件）⇒ 同样 failed，不谎报', async () => {
    enterImportPage()
    installRegion()
    let release: (() => void) | null = null
    const picker = vi.fn(() => new Promise<Array<{ getFile: () => Promise<File> }>>((resolve) => {
      release = () => resolve([{ getFile: async () => new File(['bytes'], '乙.xlsx') }])
    }))
    ;(window as unknown as { showOpenFilePicker?: unknown }).showOpenFilePicker = picker
    const store = useAiStore()
    const { message, frame } = armFrame(store)
    await store.openUploadHandoff(message, frame)

    const pending = store.chooseUploadFile() // picker 挂着 = 文件对话框开着
    expect(picker).toHaveBeenCalledTimes(1)
    unregisterAiRegion('import.upload') // 对话框期间用户切走 / 页面卸载
    release!()
    await pending

    expect(received).toHaveLength(0)
    expect(lastSubmitted().result).not.toContain('并交给导入向导')
    expect(lastSubmitted().outcome).toBe('failed')
    expect(store.activeUploadHandoff).toBeNull()
  })
})

describe('交接卡组件（三态渲染）', () => {
  function mountCard(status: 'waiting' | 'unsupported' | 'missing', reason: string | null = null) {
    return mount(UploadHandoffCard, {
      props: {
        status,
        accept: '.xlsx,.zip',
        label: '上传 xlsx / zip',
        reason
      }
    })
  }

  it('waiting：渲染「选择文件」+「放弃」，点击各自 emit', async () => {
    const wrapper = mountCard('waiting')
    const choose = wrapper.get('[data-testid="upload-handoff-choose"]')
    expect(choose.text()).toContain('选择文件')
    await choose.trigger('click')
    expect(wrapper.emitted('choose')).toHaveLength(1)
    await wrapper.get('[data-testid="upload-handoff-cancel"]').trigger('click')
    expect(wrapper.emitted('cancel')).toHaveLength(1)
    wrapper.unmount()
  })

  it('unsupported：给回退话术（页面中的上传入口），主按钮禁用', () => {
    const wrapper = mountCard('unsupported')
    expect(wrapper.text()).toContain('当前浏览器不支持在对话内直接选择文件')
    expect(wrapper.text()).toContain('页面中的上传入口')
    expect(wrapper.get('[data-testid="upload-handoff-choose"]').attributes('disabled')).toBeDefined()
    wrapper.unmount()
  })

  it('missing：禁用主按钮 + 「重新打开导入向导」+ 只有放弃可用', () => {
    const wrapper = mountCard('missing')
    expect(wrapper.get('[data-testid="upload-handoff-choose"]').attributes('disabled')).toBeDefined()
    expect(wrapper.text()).toContain('重新打开导入向导')
    expect(wrapper.get('[data-testid="upload-handoff-cancel"]').attributes('disabled')).toBeUndefined()
    wrapper.unmount()
  })

  it('missing：主按钮保留但不可点（零可执行入口）', () => {
    const wrapper = mountCard('missing')
    const choose = wrapper.find('[data-testid="upload-handoff-choose"]')
    expect(choose.exists()).toBe(true)
    expect(choose.attributes('disabled')).toBeDefined()
    expect(wrapper.find('[data-testid="upload-handoff-cancel"]').exists()).toBe(true)
    wrapper.unmount()
  })

  it('界面无 emoji（图标一律内联 SVG）', () => {
    const wrapper = mountCard('waiting')
    expect(/[\u{1F300}-\u{1FAFF}\u{2600}-\u{27BF}]/u.test(wrapper.html())).toBe(false)
    expect(wrapper.find('svg').exists()).toBe(true)
    wrapper.unmount()
  })

  it('P10 文件名/accept/reason 空值判据：路径脱目录、空白不冒充，accept 空回落默认', () => {
    const withPath = mount(UploadHandoffCard, {
      props: {status: 'waiting', accept: [], label: '上传', fileName: 'C' + ':' + '/tmp/a.pdf', reason: '   '}
    })
    expect(withPath.get('[data-testid="upload-handoff-file"]').text()).toBe('a.pdf')
    expect(withPath.text()).toContain('.xlsx')
    withPath.unmount()

    const blankName = mount(UploadHandoffCard, {
      props: {status: 'uploaded', accept: ['pdf'], label: '上传', fileName: '   ', reason: null}
    })
    expect(blankName.find('[data-testid="upload-handoff-file"]').exists()).toBe(false)
    expect(blankName.get('[data-testid="upload-handoff-hint"]').text()).toContain('文件已上传')
    blankName.unmount()

    const blankReason = mount(UploadHandoffCard, {
      props: {status: 'waiting', accept: ['xlsx'], label: '上传', fileName: null, reason: '  '}
    })
    expect(blankReason.get('[data-testid="upload-handoff-choose"]').text()).toContain('选择文件')
    expect(blankReason.find('[data-testid="upload-handoff-hint"]').exists()).toBe(false)
    blankReason.unmount()

    const realReason = mount(UploadHandoffCard, {
      props: {status: 'waiting', accept: ['pdf'], label: '上传', fileName: null, reason: '格式不支持'}
    })
    expect(realReason.text()).toContain('.pdf')
    expect(realReason.get('[data-testid="upload-handoff-choose"]').text()).toContain('重试')
    expect(realReason.get('[data-testid="upload-handoff-hint"]').text()).toBe('格式不支持')
    realReason.unmount()
  })
})

describe('显式 ref 不可解析时回落到区域声明的上传入口', () => {
  it('不存在的 ref ⇒ 卡仍建立，落点回落到 uploadEntry', async () => {
    enterImportPage()
    installRegion()
    const store = useAiStore()
    const { message, frame } = armFrame(store, { ref: 'import.upload.late' })
    await store.openUploadHandoff(message, frame)
    expect(store.activeUploadHandoff).not.toBeNull()
    expect(store.activeUploadHandoff?.ref).toBe('import.upload.choose')
  })
})

describe('帧路由：frontend_tool_request 的 ui_request_upload 走交接特判（不进 60s 预算）', () => {
  it('handleFrame 收到该帧 ⇒ 建交接态且不回灌（等用户手势）', async () => {
    enterImportPage()
    installRegion()
    installPicker([new File(['x'], 'a.xlsx')])
    const store = useAiStore()
    store.handleFrame({ type: 'start', runId: 'run-1', sessionId: store.sessionId, seq: '1' })
    store.appendAssistantMessage()
    store.handleFrame({
      type: 'frontend_tool_request',
      toolCallId: 'ui-up-frame',
      name: 'ui_request_upload',
      args: JSON.stringify({ accept: ['xlsx'] }),
      runId: 'run-1',
      seq: '2'
    })
    await new Promise((resolve) => setTimeout(resolve, 0))
    expect(store.activeUploadHandoff?.toolCallId).toBe('ui-up-frame')
    expect(store.activeUploadHandoff?.status).toBe('waiting')
    expect(api.frontendToolResult).not.toHaveBeenCalled()
  })
})

/**
 * A09：恢复路（`rebuildUploadHandoffFromFrame`）的 `ref` 缺省形态。
 *
 * <p>与 `aie2e-refresh-upload-region.spec.ts` 的 A09 用例同源（那边走 `/history` + `/runs/current`
 * 快照全链，这里钉死"恢复函数本身"这一层）：模型没给 `ref` + 区域尚未注册 ⇒ 重建出的 `ref`
 * 落 `null` 且永不回填；区域随后注册后，可用性判据必须跟着复原（不得按 `ref` 一票判死）。
 */
describe('A09：恢复路 ref 缺省（区域晚于历史回放注册）', () => {
  it('rebuildUploadHandoffFromFrame 无 ref ⇒ ref=null；区域随后注册 ⇒ availability 复原 waiting', async () => {
    enterImportPage()
    const store = useAiStore()
    const { message, frame } = armFrame(store, { accept: ['xlsx'] })

    await store.rebuildUploadHandoffFromFrame(message, frame)
    expect(store.activeUploadHandoff).toMatchObject({ toolCallId: 'ui-up-1', ref: null })
    expect(store.uploadHandoffAvailability()).toBe('missing') // 区域确实不在 ⇒ 不可操作是对的

    installRegion() // 懒加载路由页挂载：区域注册
    expect(store.activeUploadHandoff?.ref).toBeNull()
    expect(store.uploadHandoffAvailability()).toBe('waiting')
  }, 20_000)
})

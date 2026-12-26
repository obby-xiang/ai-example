/**
 * 空态快捷 chips 选择后回填（不发送）与可用性闸。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { ChatDotRound, Download, Search, Upload } from '@element-plus/icons-vue'
import { createPinia, setActivePinia } from 'pinia'
import { useAiStore } from '@/stores/ai'
import { installIdentityFixture } from './ai-identity-fixture'

const expectedChipIcons = [
  { id: 'listDefs', component: Search },
  { id: 'createTask', component: Upload },
  { id: 'createImportTask', component: Download },
  { id: 'knowledgeQa', component: ChatDotRound }
] as const

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  frontendToolResult: vi.fn(),
  reattachRun: vi.fn(),
  chat: vi.fn(),
  confirm: vi.fn(),
  getContext: vi.fn()
}))

vi.mock('@/api/ai', () => ({ aiApi: api }))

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

async function mountPanel(): Promise<ReturnType<typeof mount>> {
  const { default: AiPanel } = await import('@/components/AiPanel/AiPanel.vue')
  const wrapper = mount(AiPanel, { global: { stubs } })
  await wrapper.vm.$nextTick()
  await flushPromises()
  return wrapper
}

function composerValue(wrapper: ReturnType<typeof mount>): string {
  return (wrapper.find('[data-testid="composer-input"]').element as HTMLTextAreaElement).value
}

beforeEach(() => {
  sessionStorage.clear()
  setActivePinia(createPinia())
  for (const fn of Object.values(api)) {
    fn.mockReset()
  }
  api.health.mockResolvedValue({
    available: true,
    code: 'AI_AVAILABLE',
    model: 'deepseek-flash',
    baseUrl: 'http://placeholder',
    sessionTtl: '1h',
    frontendToolTimeoutSeconds: 120,
    suspendPoolSize: 4,
    activeSuspendGates: 0,
    heldSessions: 0,
    sessionLockRenewals: 0,
    resumeOnStartup: false,
    instanceId: 'i',
    checkedAt: '2026-01-01T00:00:00Z',
    allowedParams: true,
    defaultParams: { temperature: 0.2, topP: null, maxTokens: 1024 }
  })
  api.history.mockResolvedValue({ count: 0, messages: [] })
  api.runsCurrent.mockResolvedValue({ found: false, runId: null, awaitingExternal: false, pendingEntries: [] })
  api.chat.mockResolvedValue(undefined)
  api.getContext.mockRejectedValue(new Error('not stubbed'))
  installIdentityFixture()
})

describe('空态 chips 选择后回填（不发送）', () => {
  it('空态 chips 选择后回填且不发送（listDefs 既有入口）', async () => {
    const wrapper = await mountPanel()

    const listDefs = wrapper.find('[data-testid="suggestion-chip"][data-suggestion-id="listDefs"]')
    expect(listDefs.exists()).toBe(true)
    expect(listDefs.text()).toContain('配置定义查询')
    expect(listDefs.text()).toContain('查看现有配置项、字段和用途')
    expect(listDefs.attributes('aria-label')).toBe('回填：配置定义查询')

    await listDefs.trigger('click')
    await flushPromises()

    expect(composerValue(wrapper)).toBe('列出全部配置定义')
    expect(api.chat).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('导出对照：createTask 选择后回填“创建导出配置任务”且不发送', async () => {
    const wrapper = await mountPanel()

    const exportChip = wrapper.find('[data-testid="suggestion-chip"][data-suggestion-id="createTask"]')
    expect(exportChip.exists()).toBe(true)
    expect(exportChip.text()).toContain('导出任务创建')
    expect(exportChip.text()).toContain('确认创建后，再选择配置和筛选条件')

    await exportChip.trigger('click')
    await flushPromises()

    expect(composerValue(wrapper)).toBe('创建导出配置任务')
    expect(api.chat).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('IMPORT：createImportTask 选择后回填“创建导入配置任务”且不发送', async () => {
    const wrapper = await mountPanel()

    const importChip = wrapper.find('[data-testid="suggestion-chip"][data-suggestion-id="createImportTask"]')
    expect(importChip.exists()).toBe(true)
    expect(importChip.text()).toContain('导入任务创建')
    expect(importChip.text()).toContain('确认创建后，再选择配置并上传文件')
    expect(importChip.findAllComponents(Download)).toHaveLength(1)

    await importChip.trigger('click')
    await flushPromises()

    expect(composerValue(wrapper)).toBe('创建导入配置任务')
    expect(api.chat).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('知识问答：knowledgeQa 选择后回填“知识库里有哪些内容？给我举3个例子”且不发送', async () => {
    const wrapper = await mountPanel()

    const knowledgeChip = wrapper.find('[data-testid="suggestion-chip"][data-suggestion-id="knowledgeQa"]')
    expect(knowledgeChip.exists()).toBe(true)
    expect(knowledgeChip.text()).toContain('配置知识问答')
    expect(knowledgeChip.text()).toContain('询问配置概念、使用方法和常见问题')

    await knowledgeChip.trigger('click')
    await flushPromises()

    expect(composerValue(wrapper)).toBe('知识库里有哪些内容？给我举3个例子')
    expect(api.chat).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('空态 chips 使用 A 组 Element Plus 图标组件：各 chip 内严格一个对应组件、26×26 容器与 16×16 SVG', async () => {
    const wrapper = await mountPanel()

    for (const { id, component } of expectedChipIcons) {
      const chip = wrapper.find(`[data-testid="suggestion-chip"][data-suggestion-id="${id}"]`)
      expect(chip.exists(), id).toBe(true)
      expect(chip.findAllComponents(component), id).toHaveLength(1)
      for (const other of expectedChipIcons) {
        expect(chip.findAllComponents(other.component), `${id} contains ${other.id}`).toHaveLength(other.id === id ? 1 : 0)
      }
      const iconBox = chip.findAll('span[aria-hidden="true"]')[0]
      expect(iconBox.classes(), id).toEqual(expect.arrayContaining(['h-[26px]', 'w-[26px]']))
      expect(iconBox.text(), id).toBe('')
      const svg = iconBox.find('svg')
      expect(svg.exists(), id).toBe(true)
      expect(svg.classes(), id).toEqual(expect.arrayContaining(['h-[16px]', 'w-[16px]']))
      expect(svg.attributes('viewBox'), id).toBe('0 0 1024 1024')
    }

    wrapper.unmount()
  })

  it('空态 chips 顺序为 listDefs → createTask → createImportTask → knowledgeQa', async () => {
    const wrapper = await mountPanel()

    const ids = wrapper
      .findAll('[data-testid="suggestion-chip"]')
      .map((chip) => chip.attributes('data-suggestion-id'))
    expect(ids).toEqual(['listDefs', 'createTask', 'createImportTask', 'knowledgeQa'])
    wrapper.unmount()
  })
})

describe('U3 可用性闸', () => {
  it('U3：空态 chips 与 composer 共用 health / 挂起 / 待决可用性闸', async () => {
    const wrapper = await mountPanel()
    const store = useAiStore()
    const chip = () => wrapper.find('[data-testid="suggestion-chip"]')

    // 健康可用：chips 可见且可点。
    expect(chip().exists()).toBe(true)
    expect(chip().attributes('disabled')).toBeUndefined()

    // health 不可用 ⇒ 发送闸关闭时 chips 置灰不可点、不回填、不发送。
    store.health = { ...store.health!, available: false }
    await wrapper.vm.$nextTick()
    expect(chip().exists()).toBe(true)
    expect(chip().attributes('disabled')).toBeDefined()
    await chip().trigger('click')
    expect(composerValue(wrapper)).toBe('')
    expect(api.chat).not.toHaveBeenCalled()

    // 挂起/待决等待 ⇒ 同样置灰不可点（pendingToolCall 由消息派生；空态下以挂起态覆盖同一闸）。
    store.health = { ...store.health!, available: true }
    store.suspended = true
    await wrapper.vm.$nextTick()
    expect(chip().attributes('disabled')).toBeDefined()
    await chip().trigger('click')
    expect(composerValue(wrapper)).toBe('')
    expect(api.chat).not.toHaveBeenCalled()

    wrapper.unmount()
  })
})

/**
 * 「AI 设置」页（模型配置专项批②）的单测：F1 三段渲染 + F2 key 掩码/留空不改 + F3 按 code 映射文案。
 *
 * 口径：
 * - 页面必须三段齐备（provider 卡 / 模型表 / 默认参数），且 `data-testid` 可选中；
 * - key 显示只给末 4 位；密钥输入框是 `type=password` + `autocomplete=new-password`，留空提交时
 *   请求体里**根本没有** `apiKey` 键（不是空串！）；
 * - 错误一律按稳定 code 查表，**不显示**后端中文 `message`（i18n 口径，F3 的证红方式就是"直接展示
 *   message"）。
 *
 * 证红：
 * - 删掉任一段（比如默认参数 section）⇒ F1 红；
 * - 把输入框的值无条件塞进请求体 ⇒ F2 红（`expect(body).not.toHaveProperty('apiKey')`）；
 * - 把 `error.message` 直接渲染 ⇒ F3 红（后端原文出现在 DOM 里）。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { ApiError } from '@/api/http'

const api = vi.hoisted(() => ({
  listProviders: vi.fn(),
  createProvider: vi.fn(),
  updateProvider: vi.fn(),
  deleteProvider: vi.fn(),
  testProvider: vi.fn(),
  fetchModels: vi.fn(),
  listModels: vi.fn(),
  addModel: vi.fn(),
  updateModel: vi.fn(),
  deleteModel: vi.fn(),
  getDefaults: vi.fn(),
  updateDefaults: vi.fn(),
  health: vi.fn()
}))

const confirmMock = vi.hoisted(() => vi.fn())
const toast = vi.hoisted(() => ({ success: vi.fn(), warning: vi.fn(), error: vi.fn() }))
/** 批次5A：本页进页即声明工作区上下文 —— 这里只钉「声明了什么」，store 的复位语义另有专测。 */
const workspaceEnterPage = vi.hoisted(() => vi.fn())

vi.mock('@/api/aiConfig', () => ({ aiConfigApi: api, default: undefined }))
vi.mock('@/api/ai', () => ({ aiApi: { health: api.health } }))
vi.mock('@/stores/workspace', () => ({ useWorkspaceStore: () => ({ enterPage: workspaceEnterPage }) }))
vi.mock('element-plus', () => ({
  ElMessage: toast,
  ElMessageBox: { confirm: confirmMock }
}))

import AiSettingsView from '@/views/AiSettingsView.vue'

const providersFixture = () => [
  {
    id: 7,
    code: 'deepseek',
    displayName: 'DeepSeek',
    protocol: 'OPENAI_COMPAT',
    baseUrl: 'https://api.deepseek.com',
    completionsPath: '/chat/completions',
    modelsPath: '/models',
    keyConfigured: true,
    keyLast4: 'ab12',
    keyRef: 'DB',
    keyStatus: 'OK',
    source: 'DB',
    enabled: true,
    models: [
      {
        id: 9,
        modelId: 'deepseek-flash',
        displayName: 'deepseek-flash',
        maxContext: 128000,
        maxOutput: 4096,
        enabled: true,
        isDefault: true,
        sortOrder: 0
      }
    ]
  }
]

const defaultsFixture = () => ({
  modelId: 'deepseek-flash',
  providerId: 7,
  temperature: 0.3,
  topP: 0.9,
  maxTokens: 1024,
  allowUserParams: true,
  version: 4
})

const healthFixture = () => ({ available: true, code: 'AI_AVAILABLE', providers: [] })

async function mountView(): Promise<ReturnType<typeof mount>> {
  const wrapper = mount(AiSettingsView)
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  Object.values(api).forEach((fn) => fn.mockReset())
  confirmMock.mockReset().mockResolvedValue(undefined)
  Object.values(toast).forEach((fn) => fn.mockReset())
  workspaceEnterPage.mockReset()
  api.listProviders.mockResolvedValue(providersFixture())
  api.getDefaults.mockResolvedValue(defaultsFixture())
  api.health.mockResolvedValue(healthFixture())
})

afterEach(() => {
  vi.restoreAllMocks()
})

describe('F1 三段式渲染与三态', () => {
  it('provider 卡 / 模型表 / 默认参数三段齐备且 testid 可选中', async () => {
    const wrapper = await mountView()

    expect(wrapper.find('[data-testid="provider-section"]').exists()).toBe(true)
    expect(wrapper.findAll('[data-testid="provider-card"]')).toHaveLength(1)
    expect(wrapper.find('[data-testid="model-section"]').exists()).toBe(true)
    expect(wrapper.findAll('[data-testid="model-row"]')).toHaveLength(1)
    expect(wrapper.find('[data-testid="defaults-section"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="default-temperature"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="save-defaults"]').exists()).toBe(true)
  })

  it('模型表不再展示能力位列，保存模型提交体不携带能力字段', async () => {
    const fixture = providersFixture()[0]
    const stringIdProviders = [
      { ...fixture, id: '7', models: fixture.models.map((model) => ({ ...model, id: '9' })) }
    ]
    api.listProviders.mockResolvedValue(stringIdProviders)
    api.getDefaults.mockResolvedValue({ ...defaultsFixture(), providerId: '7' })
    api.updateModel.mockResolvedValue({ ...stringIdProviders[0].models[0] })
    const wrapper = await mountView()

    const headers = wrapper
      .findAll('[data-testid="model-table"] thead th')
      .map((th) => th.text())
    expect(headers).not.toContain('工具调用')
    expect(headers).not.toContain('推理')
    expect(wrapper.findAll('[data-testid="model-row"] input[type="checkbox"]')).toHaveLength(2)

    await wrapper.find('[data-testid="save-model-row"]').trigger('click')
    await flushPromises()

    expect(api.updateModel).toHaveBeenCalledTimes(1)
    const payload = api.updateModel.mock.calls[0][2]
    expect(payload).not.toHaveProperty('supportsToolCalling')
    expect(payload).not.toHaveProperty('supportsReasoning')
    expect(payload).toEqual(
      expect.objectContaining({ maxContext: 128000, maxOutput: 4096, enabled: true, isDefault: true })
    )
  })

  it('空态：没有任何 provider 时给空提示而不是空白页', async () => {
    api.listProviders.mockResolvedValue([])
    api.getDefaults.mockResolvedValue({ ...defaultsFixture(), modelId: null })
    const wrapper = await mountView()

    expect(wrapper.find('[data-testid="ai-settings-empty"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="defaults-section"]').exists()).toBe(true)
  })

  it('错误态：加载失败显示错误块（而不是把异常抛出去）', async () => {
    api.listProviders.mockRejectedValue(new ApiError('boom', 500, 'UNREACHABLE', null))
    const wrapper = await mountView()

    expect(wrapper.find('[data-testid="ai-settings-error"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="provider-section"]').exists()).toBe(false)
  })

  it('M5：/health 有 env 兜底合成行时给出「未落库」提示', async () => {
    api.listProviders.mockResolvedValue([])
    api.health.mockResolvedValue({
      ...healthFixture(),
      providers: [
        {
          id: null,
          code: 'deepseek',
          name: 'DeepSeek',
          enabled: true,
          keyConfigured: true,
          keyRef: 'ENV',
          source: 'ENV_SEED',
          synthetic: true,
          status: 'OK'
        }
      ]
    })
    const wrapper = await mountView()

    const hint = wrapper.find('[data-testid="env-fallback-hint"]')
    expect(hint.exists()).toBe(true)
    expect(hint.text()).toContain('环境变量兜底')
  })
})

describe('F2 密钥掩码与「留空不改」', () => {
  it('只显示末 4 位，且输入框是 password + new-password', async () => {
    const wrapper = await mountView()

    const keyCell = wrapper.find('[data-testid="provider-key"]')
    expect(keyCell.text()).toContain('ab12')
    expect(keyCell.text()).not.toContain('new-key')

    const input = wrapper.find('[data-testid="key-input"]')
    expect(input.attributes('type')).toBe('password')
    expect(input.attributes('autocomplete')).toBe('new-password')
  })

  it('留空保存 ⇒ 请求体不含 apiKey 键', async () => {
    const wrapper = await mountView()
    api.updateProvider.mockResolvedValue(providersFixture()[0])

    await wrapper.find('[data-testid="save-provider"]').trigger('click')
    await flushPromises()

    expect(api.updateProvider).toHaveBeenCalledTimes(1)
    const [id, body] = api.updateProvider.mock.calls[0]
    expect(id).toBe(7)
    expect(body).not.toHaveProperty('apiKey')
    // 批③ I-3：<b>没改过的字段一律不提交</b>（原断言是"总是带 baseUrl"，那正是"改不动"的成因——
    // 后端会对没变的私网地址重跑 URL 闸）。口径收紧而非放宽：见下面两条"只带变化字段"用例。
    expect(body).not.toHaveProperty('baseUrl')
    expect(body).not.toHaveProperty('displayName')
  })

  it('填了密钥 ⇒ 请求体带 apiKey（且是用户输入的那一串）', async () => {
    const wrapper = await mountView()
    api.updateProvider.mockResolvedValue(providersFixture()[0])

    await wrapper.find('[data-testid="key-input"]').setValue('new-key-1234abcd')
    await wrapper.find('[data-testid="save-provider"]').trigger('click')
    await flushPromises()

    const [, body] = api.updateProvider.mock.calls[0]
    expect(body.apiKey).toBe('new-key-1234abcd')
  })

  it('批③ I-3：只改显示名 ⇒ 提交体只有 displayName（私网种子行也能保存）', async () => {
    const wrapper = await mountView()
    const seeded = { ...providersFixture()[0], baseUrl: 'http://127.0.0.1:18399', source: 'ENV_SEED' }
    api.listProviders.mockResolvedValue([seeded])
    api.updateProvider.mockResolvedValue(seeded)
    await flushPromises()

    await wrapper.find('[data-testid="provider-display-name"]').setValue('我的本地桩')
    await wrapper.find('[data-testid="save-provider"]').trigger('click')
    await flushPromises()

    const [, body] = api.updateProvider.mock.calls[0]
    expect(body).toEqual({ displayName: '我的本地桩' })
    expect(body).not.toHaveProperty('baseUrl')
  })

  it('批③ I-3 反例：改了 baseUrl ⇒ 提交体带 baseUrl（"变化字段"不是"永不带"）', async () => {
    const wrapper = await mountView()
    api.updateProvider.mockResolvedValue(providersFixture()[0])

    await wrapper.find('[data-testid="provider-base-url"]').setValue('https://gateway.example.com')
    await wrapper.find('[data-testid="save-provider"]').trigger('click')
    await flushPromises()

    const [, body] = api.updateProvider.mock.calls[0]
    expect(body.baseUrl).toBe('https://gateway.example.com')
    expect(body).not.toHaveProperty('displayName')
  })

  it('M-2：硬删被模型引用挡住（409 PROVIDER_IN_USE）⇒ 回落软删并说明原因', async () => {
    const wrapper = await mountView()
    api.deleteProvider.mockRejectedValueOnce(
      new ApiError('该 provider 仍有 1 个模型引用，不能硬删', 409, 'PROVIDER_IN_USE', null)
    )
    api.deleteProvider.mockResolvedValueOnce({ ...providersFixture()[0], enabled: false })

    await wrapper.find('[data-testid="remove-provider"]').trigger('click')
    await flushPromises()

    expect(api.deleteProvider).toHaveBeenNthCalledWith(1, 7, true)
    expect(api.deleteProvider).toHaveBeenNthCalledWith(2, 7, false)
    const warned = toast.warning.mock.calls.map((call: unknown[]) => String(call[0])).join(' ')
    expect(warned).toContain('1 个模型引用')
    expect(warned).toContain('停用')
    expect(toast.error).not.toHaveBeenCalled()
  })

  it('M-2：无模型引用时直接硬删（不回落、不告警）', async () => {
    const wrapper = await mountView()
    api.deleteProvider.mockResolvedValue({ ...providersFixture()[0], enabled: false })

    await wrapper.find('[data-testid="remove-provider"]').trigger('click')
    await flushPromises()

    expect(api.deleteProvider).toHaveBeenCalledTimes(1)
    expect(api.deleteProvider).toHaveBeenCalledWith(7, true)
    expect(toast.warning).not.toHaveBeenCalled()
  })

  it('M-1：探活回 AI_KEY_UNREADABLE 时显示映射文案（不显示后端原文）', async () => {
    const backendMessage = '库里的密钥无法解密（KEK 缺失）：AES/GCM 失败'
    api.testProvider.mockResolvedValue({
      ok: false,
      status: null,
      latencyMs: 0,
      code: 'AI_KEY_UNREADABLE',
      message: backendMessage,
      modelCount: 0
    })
    const wrapper = await mountView()

    await wrapper.find('[data-testid="test-provider"]').trigger('click')
    await flushPromises()

    const shown = wrapper.find('[data-testid="probe-result"]').text()
    expect(shown).toContain('无法解密')
    expect(shown).not.toContain(backendMessage)
  })

  it('I-3：AI_KEY_UNREADABLE 的 en 文案同样映射（不显示后端 KEK 原文）', async () => {
    const backendMessage = '库里的密钥无法解密（KEK 缺失）：AES/GCM 失败'
    api.testProvider.mockResolvedValue({
      ok: false,
      status: null,
      latencyMs: 0,
      code: 'AI_KEY_UNREADABLE',
      message: backendMessage,
      modelCount: 0
    })
    const { default: i18n } = await import('@/locales')
    i18n.global.locale.value = 'en-US'
    try {
      const wrapper = await mountView()
      await wrapper.find('[data-testid="test-provider"]').trigger('click')
      await flushPromises()

      const shown = wrapper.find('[data-testid="probe-result"]').text()
      expect(shown).toContain('decrypted')
      expect(shown).toContain('Settings → AI')
      expect(shown).not.toContain(backendMessage)
      expect(shown).not.toContain('KEK')
      expect(shown).not.toMatch(/[\u4e00-\u9fff]/)
    }
    finally {
      i18n.global.locale.value = 'zh-CN'
    }
  })

  it('清除密钥要二次确认，取消则不请求', async () => {
    const wrapper = await mountView()
    confirmMock.mockRejectedValueOnce(new Error('cancel'))

    await wrapper.find('[data-testid="clear-key"]').trigger('click')
    await flushPromises()

    expect(confirmMock).toHaveBeenCalled()
    expect(api.updateProvider).not.toHaveBeenCalled()
  })
})

describe('F4 默认目标是 (providerId, modelId) 二元组', () => {
  /** 两家 provider 都有同名模型：下拉选项与提交体都必须能区分。 */
  const twoProvidersWithSameModel = () => {
    const primary = providersFixture()[0]
    const secondary = {
      ...primary,
      id: 8,
      code: 'backup',
      displayName: 'Backup',
      baseUrl: 'https://backup.example.com',
      models: primary.models.map((model) => ({ ...model, id: 12 }))
    }
    return [primary, secondary]
  }

  it('同名模型不冲突：选项值带 providerId，保存提交二元组', async () => {
    api.listProviders.mockResolvedValue(twoProvidersWithSameModel())
    api.getDefaults.mockResolvedValue({ ...defaultsFixture(), providerId: 7 })
    api.updateDefaults.mockResolvedValue({ ...defaultsFixture(), providerId: 8 })

    const wrapper = await mountView()
    const select = wrapper.find('[data-testid="default-model"]')

    // 回显按 providerId 选中 A；两个同名模型是两条不同的 option value
    expect((select.element as HTMLSelectElement).value).toBe('7::deepseek-flash')
    const values = select.findAll('option').map((option) => (option.element as HTMLOptionElement).value)
    expect(values).toContain('8::deepseek-flash')
    expect(new Set(values).size).toBe(values.length)

    await select.setValue('8::deepseek-flash')
    await wrapper.find('[data-testid="save-defaults"]').trigger('click')
    await flushPromises()

    expect(api.updateDefaults).toHaveBeenCalledTimes(1)
    expect(api.updateDefaults.mock.calls[0][0]).toEqual(
      expect.objectContaining({ providerId: 8, modelId: 'deepseek-flash' })
    )
    // 回显：用后端返回的二元组还原选中项（不是"猜排序第一的 provider"）
    expect((wrapper.find('[data-testid="default-model"]').element as HTMLSelectElement).value).toBe(
      '8::deepseek-flash'
    )
  })

  it('大 providerId 全程保持十进制字符串：回显到默认保存不经 Number', async () => {
    const bigProviderId = '9007199254740993'
    const primary = providersFixture()[0]
    api.listProviders.mockResolvedValue([
      { ...primary, id: bigProviderId, models: [{ ...primary.models[0], id: '9007199254740995' }] }
    ])
    api.getDefaults.mockResolvedValue({ ...defaultsFixture(), providerId: bigProviderId })
    api.updateDefaults.mockResolvedValue({ ...defaultsFixture(), providerId: bigProviderId })

    const wrapper = await mountView()
    const select = wrapper.find('[data-testid="default-model"]')

    expect((select.element as HTMLSelectElement).value).toBe(`${bigProviderId}::deepseek-flash`)
    await select.setValue(`${bigProviderId}::deepseek-flash`)
    await wrapper.find('[data-testid="save-defaults"]').trigger('click')
    await flushPromises()

    expect(api.updateDefaults.mock.calls[0][0]).toEqual(
      expect.objectContaining({ providerId: bigProviderId, modelId: 'deepseek-flash' })
    )
  })

  it('旧配置只有 modelId：唯一所有者时仍能回显并保存为绑定后的二元组', async () => {
    api.getDefaults.mockResolvedValue({ ...defaultsFixture(), providerId: null })
    api.updateDefaults.mockResolvedValue({ ...defaultsFixture(), providerId: 7 })

    const wrapper = await mountView()

    expect((wrapper.find('[data-testid="default-model"]').element as HTMLSelectElement).value).toBe(
      '7::deepseek-flash'
    )
    await wrapper.find('[data-testid="save-defaults"]').trigger('click')
    await flushPromises()
    expect(api.updateDefaults.mock.calls[0][0]).toEqual(
      expect.objectContaining({ providerId: 7, modelId: 'deepseek-flash' })
    )
  })

  it('旧配置同名模型无法唯一归属 ⇒ 显示「未绑定」而不是静默清空', async () => {
    api.listProviders.mockResolvedValue(twoProvidersWithSameModel())
    api.getDefaults.mockResolvedValue({ ...defaultsFixture(), providerId: null })

    const wrapper = await mountView()
    const select = wrapper.find('[data-testid="default-model"]')

    expect((select.element as HTMLSelectElement).value).toBe('legacy::deepseek-flash')
    expect(wrapper.text()).toContain('未绑定供应商')

    await wrapper.find('[data-testid="save-defaults"]').trigger('click')
    await flushPromises()
    expect(api.updateDefaults.mock.calls[0][0]).toEqual(
      expect.objectContaining({ providerId: null, modelId: 'deepseek-flash' })
    )
  })

  it('已停用 provider 不作为可选目标；失效绑定显式显示，保存仍按二元组提交', async () => {
    const list = twoProvidersWithSameModel()
    list[1].enabled = false
    api.listProviders.mockResolvedValue(list)
    api.getDefaults.mockResolvedValue({ ...defaultsFixture(), providerId: 8 })

    const wrapper = await mountView()
    const select = wrapper.find('[data-testid="default-model"]')
    const values = select.findAll('option').map((option) => (option.element as HTMLOptionElement).value)

    expect(values).not.toContain('8::deepseek-flash')
    expect((select.element as HTMLSelectElement).value).toBe('invalid::8::deepseek-flash')
    expect(wrapper.text()).toContain('当前不可用')

    await wrapper.find('[data-testid="save-defaults"]').trigger('click')
    await flushPromises()
    expect(api.updateDefaults.mock.calls[0][0]).toEqual(
      expect.objectContaining({ providerId: 8, modelId: 'deepseek-flash' })
    )
  })

  it('绑定模型停用同样显式显示为不可用（不换同 provider 的其他模型）', async () => {
    const list = providersFixture()
    list[0].models = [{ ...list[0].models[0], enabled: false }]
    api.listProviders.mockResolvedValue(list)
    api.getDefaults.mockResolvedValue({ ...defaultsFixture(), providerId: 7 })

    const wrapper = await mountView()

    const select = wrapper.find('[data-testid="default-model"]')
    expect((select.element as HTMLSelectElement).value).toBe('invalid::7::deepseek-flash')
    expect(wrapper.text()).toContain('当前不可用')
  })

  it('清空默认模型 ⇒ providerId 与 modelId 一起清掉', async () => {
    api.getDefaults.mockResolvedValue({ ...defaultsFixture(), providerId: null, modelId: null })
    api.updateDefaults.mockResolvedValue({ ...defaultsFixture(), providerId: null, modelId: null })

    const wrapper = await mountView()
    await wrapper.find('[data-testid="save-defaults"]').trigger('click')
    await flushPromises()

    expect(api.updateDefaults.mock.calls[0][0]).toEqual(
      expect.objectContaining({ providerId: null, modelId: null })
    )
  })
})

describe('F3 按 code 映射文案（不显示后端中文）', () => {
  it('provider 保存失败：显示映射文案，不显示后端 message', async () => {
    const backendMessage = 'baseUrl 解析到私网/回环/保留地址（127.0.0.1 → 127.0.0.1）：默认禁止'
    api.updateProvider.mockRejectedValue(new ApiError(backendMessage, 400, 'BLOCKED_PRIVATE_ENDPOINT', null))
    const wrapper = await mountView()

    await wrapper.find('[data-testid="save-provider"]').trigger('click')
    await flushPromises()

    const shown = toast.error.mock.calls.map((call: unknown[]) => String(call[0])).join('\n')
    expect(shown).toContain('私网')
    expect(shown).not.toContain(backendMessage)
  })

  it('默认参数越界：显示映射文案，不显示后端 message', async () => {
    const backendMessage = 'temperature 必须在 [0.0,2.0] 之间（当前 = 3.0）'
    api.updateDefaults.mockRejectedValue(new ApiError(backendMessage, 400, 'INVALID_PARAM', null))
    const wrapper = await mountView()

    await wrapper.find('[data-testid="default-temperature"]').setValue('3.0')
    await wrapper.find('[data-testid="save-defaults"]').trigger('click')
    await flushPromises()

    const shown = toast.error.mock.calls.map((call: unknown[]) => String(call[0])).join('\n')
    expect(shown).toContain('允许范围')
    expect(shown).not.toContain(backendMessage)
    expect(wrapper.text()).not.toContain(backendMessage)
  })

  it('未知 code 走兜底文案而不是把后端原文放出来', async () => {
    api.listProviders.mockRejectedValue(new ApiError('内部细节：table not found', 500, 'SOMETHING_NEW', null))
    const wrapper = await mountView()

    expect(wrapper.find('[data-testid="ai-settings-error"]').text()).toContain('操作失败，请重试')
    expect(wrapper.text()).not.toContain('内部细节')
  })
})

describe('批次5A 页面上下文：设置页进页即声明并复位工作区', () => {
  it('挂载即声明真实 settings_ai + 全部任务态中性值（不继承上一页向导上下文）', async () => {
    await mountView()

    // 声明即全集：设置页使用真实页面 id（路由 meta / WorkspacePageId / PAGE_ROUTES 同源），
    // 七个页面级字段逐项显式中性；未声明的字段由 store 复位
    //（`tests/workspace-page-context-reset.spec.ts` 锁该语义）。
    expect(workspaceEnterPage).toHaveBeenCalledTimes(1)
    expect(workspaceEnterPage).toHaveBeenCalledWith({
      pageId: 'settings_ai',
      page: 'settings_ai',
      taskType: null,
      step: null,
      taskId: null,
      taskStatus: null,
      selectedDefs: [],
      importMode: null
    })
  })

  it('声明发生在加载数据之前（错误态也照样声明：页面身份与加载成败无关）', async () => {
    api.listProviders.mockRejectedValue(new ApiError('boom', 500, 'UNREACHABLE', null))

    const wrapper = await mountView()

    expect(wrapper.find('[data-testid="ai-settings-error"]').exists()).toBe(true)
    expect(workspaceEnterPage).toHaveBeenCalledTimes(1)
  })
})

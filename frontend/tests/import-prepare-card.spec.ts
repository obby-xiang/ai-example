/**
 * `ImportPrepareCard.vue`：宿主待决 `start_precheck` 的专用上传准备卡。
 *
 * 锁住：选择只暂存本地、提交才按选择顺序上传临时 fileId 并提交临时引用候选、全部满足才走唯一 submitHandler；
 * 文件卡三态（待上传/上传中…/已上传）、后选在前、上限禁用与截断提示、模式切换保留本地文件并重算；
 * 全局 6 类错误单区 + 文件级 6 类错误卡内展示；失败/未知/未匹配/对账失败均不得提交；
 * operation 代次在切任务/卸载/取消后作废迟到回包；提交后原卡只读并保留文件与下载入口。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type DOMWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { ApiError } from '@/api/http'
import ImportPrepareCard from '@/components/AiPanel/ImportPrepareCard.vue'
import { useWorkspaceStore } from '@/stores/workspace'
import { parseImportPrepareCandidate, parseImportPrepareSubmission } from '@/utils/import-prepare-submission'
import { applyLocale } from '@/locales'
import zhCN from '@/locales/zh-CN.json'
import enUS from '@/locales/en-US.json'
import type { Task, TaskFile } from '@/types/task'

const api = vi.hoisted(() => ({
  getTask: vi.fn(),
  getFiles: vi.fn(),
  uploadFile: vi.fn(),
  uploadToFileStorage: vi.fn(),
  downloadTemplates: vi.fn(),
  downloadUploadFile: vi.fn(),
  listDefinitions: vi.fn()
}))
const downloadBlob = vi.hoisted(() => vi.fn())
const message = vi.hoisted(() => ({ warning: vi.fn() }))

vi.mock('@/api/tasks', () => ({ tasksApi: api }))
vi.mock('@/api/definitions', () => ({ definitionsApi: api }))
vi.mock('@/utils/excel', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/utils/excel')>()
  return {
    ...actual,
    downloadBlob,
    xlsxFileName: (defCode: string, defName?: string | null) => defName ? `${defCode}_${defName}.xlsx` : `${defCode}.xlsx`
  }
})
vi.mock('@/utils/log-caught-error', () => ({ logCaughtError: vi.fn() }))
vi.mock('element-plus', () => ({ ElMessage: message }))

function taskOf(defCodes: string[]): Task {
  return {
    id: 7,
    type: 'IMPORT',
    title: '导入任务',
    currentStep: 'UPLOAD',
    status: 'ACTIVE',
    items: defCodes.map((defCode, index) => ({
      id: index + 1,
      taskId: 7,
      defCode,
      sortOrder: index,
      status: 'PENDING'
    }))
  }
}

function serverRow(defCode: string, fileName: string, uploadId = `upload-${defCode}`): TaskFile {
  return {
    id: defCode.length + 1,
    taskId: 7,
    defCode,
    fileType: 'UPLOAD',
    fileName,
    storageKey: `storage-${defCode}`,
    uploadFileId: uploadId
  }
}

function uploadFiles(defCodes: string[]): TaskFile[] {
  return defCodes.map((defCode) => serverRow(defCode, `${defCode}.xlsx`))
}

function deferred<T>() {
  let resolve!: (value: T) => void
  let reject!: (reason: unknown) => void
  const promise = new Promise<T>((done, fail) => {
    resolve = done
    reject = fail
  })
  return { promise, resolve, reject }
}

let toolCallSeq = 0

function mountCard(props: Record<string, unknown> = {}) {
  const toolCallId = typeof props.toolCallId === 'string' ? props.toolCallId : `call-precheck-${++toolCallSeq}`
  return mount(ImportPrepareCard, {
    props: {
      taskId: '7',
      submitHandler: vi.fn(async () => undefined),
      ...props,
      toolCallId
    }
  })
}

async function pickFiles(wrapper: ReturnType<typeof mountCard>, files: File[]): Promise<void> {
  const input = wrapper.get('[data-testid="import-prepare-file"]')
  Object.defineProperty(input.element, 'files', { value: files, configurable: true })
  await input.trigger('change')
  await flushPromises()
}

async function pickMode(wrapper: ReturnType<typeof mountCard>, mode: 'EXCEL' | 'ZIP'): Promise<void> {
  await wrapper.get(`[data-testid="import-prepare-mode-${mode}"]`).trigger('change')
  await flushPromises()
}

async function clickSubmit(wrapper: ReturnType<typeof mountCard>): Promise<void> {
  await wrapper.get('[data-testid="import-prepare-submit"]').trigger('click')
  await flushPromises()
}

function fileCards(wrapper: ReturnType<typeof mountCard>) {
  return wrapper.findAll('[data-testid="import-prepare-file-card"]')
}

function submittedArgOf(handler: {mock: {calls: readonly (readonly unknown[])[]}}): Record<string, unknown> | undefined {
  return handler.mock.calls[0]?.[0] as Record<string, unknown> | undefined
}

function cardNames(wrapper: ReturnType<typeof mountCard>): string[] {
  return fileCards(wrapper).map((card) => {
    const link = card.find('[data-testid="import-prepare-download"]')
    return link.exists() ? link.text().trim() : card.get('[data-testid="import-prepare-file-name"]').text().trim()
  })
}

function fileCard(wrapper: ReturnType<typeof mountCard>, name: string) {
  const found = fileCards(wrapper).find((card) => {
    const link = card.find('[data-testid="import-prepare-download"]')
    const text = link.exists() ? link.text().trim() : card.get('[data-testid="import-prepare-file-name"]').text().trim()
    return text === name
  })
  if (!found) {
    throw new Error(`file card not found: ${name}; have ${cardNames(wrapper).join(', ')}`)
  }
  return found
}

function statusOf(card: DOMWrapper<Element>): string {
  return card.get('[data-testid="import-prepare-file-status"]').text().trim()
}

function fileErrorOf(card: DOMWrapper<Element>): string {
  const error = card.find('[data-testid="import-prepare-file-error"]')
  return error.exists() ? error.text().trim() : ''
}

function globalError(wrapper: ReturnType<typeof mountCard>): string {
  const error = wrapper.find('[data-testid="import-prepare-error"]')
  return error.exists() ? error.text().trim() : ''
}

function successResult(file: File, defCode?: string) {
  const code = defCode ?? file.name.replace(/\.(xlsx|zip)$/i, '')
  return {
    fileId: code === '' ? undefined : `upload-${code}`,
    matchedFiles: code === '' ? [] : [{ defCode: code, fileName: file.name }],
    unmatchedFiles: [] as string[],
    count: code === '' ? 0 : 1
  }
}

function cardTestId(wrapper: ReturnType<typeof mountCard>, testId: string) {
  return wrapper.get(`[data-testid="${testId}"]`)
}

function storageKeysOf(storage: Storage): string[] {
  const keys: string[] = []
  for (let index = 0; index < storage.length; index += 1) {
    const key = storage.key(index)
    if (key !== null) {
      keys.push(key)
    }
  }
  return keys
}

beforeEach(() => {
  setActivePinia(createPinia())
  vi.clearAllMocks()
  useWorkspaceStore().enterPage({ pageId: 'import', page: 'import', taskType: 'IMPORT', step: 'UPLOAD', taskId: '7' })
  api.listDefinitions.mockResolvedValue([])
  api.downloadTemplates.mockResolvedValue(new Blob(['tpl']))
  api.downloadUploadFile.mockResolvedValue(new Blob(['upload']))
  api.getTask.mockResolvedValue(taskOf(['COUNTRY']))
  api.getFiles.mockResolvedValue([])
  api.uploadFile.mockResolvedValue({ matchedFiles: [], unmatchedFiles: [], count: 0 })
  api.uploadToFileStorage.mockResolvedValue('temp-default')
})

describe('ImportPrepareCard：卡面结构、模板与本地暂存', () => {
  it('单配置空态：模板链接、上传文件 radio、隐藏 file input、计数、空列表与禁用提交', async () => {
    const wrapper = mountCard()
    await flushPromises()

    expect(wrapper.find('[data-testid="import-prepare-card"]').exists()).toBe(true)
    expect(wrapper.text()).toContain('模板')
    expect(cardTestId(wrapper, 'import-prepare-mode-label').text().trim()).toBe('上传文件')
    const template = cardTestId(wrapper, 'import-prepare-template')
    expect(template.text()).toContain('下载')
    expect(template.classes().join(' ')).toContain('no-underline')
    expect((cardTestId(wrapper, 'import-prepare-mode-EXCEL').element as HTMLInputElement).checked).toBe(true)
    expect((cardTestId(wrapper, 'import-prepare-mode-ZIP').element as HTMLInputElement).checked).toBe(false)
    expect(cardTestId(wrapper, 'import-prepare-choose').text()).toContain('选择本地文件')
    expect(cardTestId(wrapper, 'import-prepare-count').text()).toBe('0/1')
    expect(cardTestId(wrapper, 'import-prepare-empty').text()).toContain('尚未选择文件')
    const input = cardTestId(wrapper, 'import-prepare-file').element as HTMLInputElement
    expect(input.accept).toBe('.xlsx')
    expect(input.multiple).toBe(false)
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeDefined()
    expect(cardTestId(wrapper, 'import-prepare-choose').attributes('disabled')).toBeUndefined()
    expect(api.uploadFile).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('上传文件行：标签在工具行上方且不加粗；选择按钮、单选组、计数同一行按序排列，单选组紧邻按钮并整体换行，计数独立右对齐', async () => {
    const wrapper = mountCard()
    await flushPromises()

    const following = Node.DOCUMENT_POSITION_FOLLOWING
    const templateField = cardTestId(wrapper, 'import-prepare-template-field')
    const templateLabel = cardTestId(wrapper, 'import-prepare-template-label')
    const templateButton = cardTestId(wrapper, 'import-prepare-template')
    const modeLabel = cardTestId(wrapper, 'import-prepare-mode-label')
    const choose = cardTestId(wrapper, 'import-prepare-choose')
    const modeField = cardTestId(wrapper, 'import-prepare-mode-field')
    const radioGroup = cardTestId(wrapper, 'import-prepare-radio-group')
    const count = cardTestId(wrapper, 'import-prepare-count')
    const hint = cardTestId(wrapper, 'import-prepare-action-hint')
    const submit = cardTestId(wrapper, 'import-prepare-submit')

    // 中英文标签资源与中文渲染文案精确，不加粗。
    expect(zhCN.ai.importPrepare.modeLabel).toBe('上传文件')
    expect(enUS.ai.importPrepare.modeLabel).toBe('Upload files')
    expect(modeLabel.text().trim()).toBe('上传文件')
    expect(modeLabel.classes()).not.toContain('font-semibold')
    expect(modeLabel.classes()).not.toContain('font-bold')
    expect(modeLabel.classes()).not.toContain('font-medium')

    // 模板行保持原样，仍是独立表单项（标签 + 下载按钮同一行）。
    expect(templateLabel.element.parentElement).toBe(templateField.element)
    expect(templateButton.element.parentElement).toBe(templateField.element)
    expect(templateField.classes()).toEqual(expect.arrayContaining(['flex', 'items-center']))

    // 上传标签位于工具行上方：在模板行之后、工具行控件之前，且不在工具行内。
    const row = choose.element.parentElement
    expect(row).not.toBeNull()
    expect(row?.contains(modeLabel.element)).toBe(false)
    expect(templateField.element.contains(modeLabel.element)).toBe(false)
    expect((templateField.element.compareDocumentPosition(modeLabel.element) & following) !== 0).toBe(true)
    expect((modeLabel.element.compareDocumentPosition(choose.element) & following) !== 0).toBe(true)

    // 选择按钮 → 单选组 → 计数在同一 flex flex-wrap 工具行内，单选组紧邻按钮。
    expect(row?.classList.contains('flex')).toBe(true)
    expect(row?.classList.contains('flex-wrap')).toBe(true)
    expect(row?.classList.contains('justify-between')).toBe(false)
    expect(modeField.element.parentElement).toBe(row)
    expect(count.element.parentElement).toBe(row)
    expect(choose.element.nextElementSibling).toBe(modeField.element)
    expect(modeField.element.previousElementSibling).toBe(choose.element)
    expect((choose.element.compareDocumentPosition(modeField.element) & following) !== 0).toBe(true)
    expect((modeField.element.compareDocumentPosition(count.element) & following) !== 0).toBe(true)

    // 单选组 flex-none 且不换行；计数 ml-auto flex-none 独立右对齐、不被挤压。
    expect(modeField.classes()).toEqual(expect.arrayContaining(['flex', 'flex-none', 'items-center']))
    expect(radioGroup.classes()).toEqual(expect.arrayContaining(['flex', 'flex-none']))
    expect(radioGroup.classes()).not.toContain('flex-wrap')
    expect(count.classes()).toEqual(expect.arrayContaining(['ml-auto', 'flex-none']))
    expect(count.classes()).toContain('whitespace-nowrap')

    // 原有 radiogroup 语义、label 关联、radio 横排与提示/提交顺序保持。
    expect(modeField.attributes('role')).toBe('radiogroup')
    expect(modeField.attributes('aria-labelledby')).toBe('import-prepare-mode-label')
    expect(modeLabel.attributes('id')).toBe('import-prepare-mode-label')
    expect(radioGroup.element.parentElement).toBe(modeField.element)
    expect(radioGroup.findAll('input[type="radio"]')).toHaveLength(2)
    expect((modeField.element.compareDocumentPosition(hint.element) & following) !== 0).toBe(true)
    expect((hint.element.compareDocumentPosition(submit.element) & following) !== 0).toBe(true)
    expect(wrapper.find('[data-testid="import-prepare-files"]').exists()).toBe(true)
    wrapper.unmount()
  })

  it('英文界面上传标签精确为 Upload files 且不加粗，布局与中文一致', async () => {
    applyLocale('en-US')
    try {
      const wrapper = mountCard()
      await flushPromises()

      const modeLabel = cardTestId(wrapper, 'import-prepare-mode-label')
      const choose = cardTestId(wrapper, 'import-prepare-choose')
      const modeField = cardTestId(wrapper, 'import-prepare-mode-field')
      const count = cardTestId(wrapper, 'import-prepare-count')
      expect(modeLabel.text().trim()).toBe('Upload files')
      expect(modeLabel.classes()).not.toContain('font-semibold')
      expect(modeLabel.classes()).not.toContain('font-bold')
      expect(modeLabel.classes()).not.toContain('font-medium')
      expect(choose.element.nextElementSibling).toBe(modeField.element)
      expect(modeField.classes()).toEqual(expect.arrayContaining(['flex', 'flex-none', 'items-center']))
      expect(count.classes()).toEqual(expect.arrayContaining(['ml-auto', 'flex-none']))
      wrapper.unmount()
    } finally {
      applyLocale('zh-CN')
    }
  })

  it('文件卡内错误采用紧凑辅助文本间距，全局错误条位置不变', async () => {
    const wrapper = mountCard()
    await flushPromises()
    await pickFiles(wrapper, [new File(['z'], 'wrong.zip')])

    const card = fileCard(wrapper, 'wrong.zip')
    expect(card.classes()).toContain('gap-[2px]')
    expect(card.classes()).not.toContain('gap-[8px]')
    const fileError = card.get('[data-testid="import-prepare-file-error"]')
    expect(fileError.classes()).toContain('text-[11.4px]')
    expect(fileError.classes()).toContain('leading-[1.5]')
    const global = cardTestId(wrapper, 'import-prepare-error')
    expect(global.classes()).toContain('mt-[5px]')
    expect(global.element.parentElement?.contains(card.element)).toBe(false)
    wrapper.unmount()
  })

  it('已提交文件名是普通蓝色文本按钮：无下划线、无边框背景，保留禁用与 focus-visible', async () => {
    api.getFiles.mockResolvedValue(uploadFiles(['COUNTRY']))
    const wrapper = mountCard()
    await flushPromises()

    const link = cardTestId(wrapper, 'import-prepare-download')
    expect(link.attributes('type')).toBe('button')
    const classes = link.classes().join(' ')
    expect(classes).toContain('no-underline')
    expect(classes).toContain('border-0')
    expect(classes).toContain('bg-transparent')
    expect(classes).toContain('shadow-none')
    expect(classes).toContain('text-[#2563eb]')
    expect(classes).toContain('disabled:cursor-default')
    expect(classes).toContain('disabled:opacity-50')
    expect(classes).toContain('focus-visible:outline')
    expect(classes).not.toContain('bg-[#')
    expect(classes).not.toContain('border-[#')
    wrapper.unmount()
  })

  it('多配置：默认 EXCEL multiple、切 ZIP 为 single .zip；模板按配置数命名', async () => {
    api.getTask.mockResolvedValue(taskOf(['CURRENCY', 'COUNTRY']))
    const wrapper = mountCard()
    await flushPromises()

    const input = cardTestId(wrapper, 'import-prepare-file').element as HTMLInputElement
    expect(input.accept).toBe('.xlsx')
    expect(input.multiple).toBe(true)
    expect(cardTestId(wrapper, 'import-prepare-count').text()).toBe('0/2')

    await cardTestId(wrapper, 'import-prepare-template').trigger('click')
    await flushPromises()
    expect(api.downloadTemplates).toHaveBeenCalledWith('7', ['CURRENCY', 'COUNTRY'])
    expect(downloadBlob).toHaveBeenCalledWith(expect.any(Blob), 'templates-7.zip')

    await pickMode(wrapper, 'ZIP')
    const zipInput = cardTestId(wrapper, 'import-prepare-file').element as HTMLInputElement
    expect(zipInput.accept).toBe('.zip')
    expect(zipInput.multiple).toBe(false)
    expect(cardTestId(wrapper, 'import-prepare-count').text()).toBe('0/1')
    wrapper.unmount()
  })

  it('单配置模板下载：按配置编码保存 xlsx；下载中禁用并显示“正在下载…”，不产生卡内错误', async () => {
    const pending = deferred<Blob>()
    api.downloadTemplates.mockReturnValueOnce(pending.promise)
    const wrapper = mountCard()
    await flushPromises()

    await cardTestId(wrapper, 'import-prepare-template').trigger('click')
    await flushPromises()
    expect(api.downloadTemplates).toHaveBeenCalledWith('7', ['COUNTRY'])
    expect(cardTestId(wrapper, 'import-prepare-template').text()).toContain('正在下载…')
    expect(cardTestId(wrapper, 'import-prepare-template').attributes('disabled')).toBeDefined()

    pending.resolve(new Blob(['tpl']))
    await flushPromises()
    expect(downloadBlob).toHaveBeenCalledWith(expect.any(Blob), 'COUNTRY.xlsx')
    expect(cardTestId(wrapper, 'import-prepare-template').text()).toContain('下载')
    wrapper.unmount()
  })

  it('模板下载失败：仅记录错误，不产生卡内全局错误', async () => {
    const { logCaughtError } = await import('@/utils/log-caught-error')
    api.downloadTemplates.mockRejectedValueOnce(new Error('模板下载失败'))
    const wrapper = mountCard()
    await flushPromises()

    await cardTestId(wrapper, 'import-prepare-template').trigger('click')
    await flushPromises()

    expect(logCaughtError).toHaveBeenCalled()
    expect(wrapper.find('[data-testid="import-prepare-error"]').exists()).toBe(false)
    expect(cardTestId(wrapper, 'import-prepare-template').text()).toContain('下载')
    wrapper.unmount()
  })

  it('选择文件只暂存本地：零上传/零额外对账，文件卡待上传且达到上限禁用选择与输入', async () => {
    const wrapper = mountCard()
    await flushPromises()
    expect(api.getFiles).toHaveBeenCalledTimes(1)

    const file = new File(['x'], 'COUNTRY.xlsx')
    await pickFiles(wrapper, [file])

    expect(api.uploadFile).not.toHaveBeenCalled()
    expect(api.getFiles).toHaveBeenCalledTimes(1)
    expect(cardNames(wrapper)).toEqual(['COUNTRY.xlsx'])
    const card = fileCard(wrapper, 'COUNTRY.xlsx')
    expect(statusOf(card)).toBe('待上传')
    expect(card.text()).toContain('1 B')
    expect(cardTestId(wrapper, 'import-prepare-count').text()).toBe('1/1')
    expect(cardTestId(wrapper, 'import-prepare-choose').attributes('disabled')).toBeDefined()
    expect((cardTestId(wrapper, 'import-prepare-file').element as HTMLInputElement).disabled).toBe(true)
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeUndefined()
    expect(globalError(wrapper)).toBe('')
    wrapper.unmount()
  })

  it('文件卡后选在前', async () => {
    api.getTask.mockResolvedValue(taskOf(['CURRENCY', 'COUNTRY']))
    const wrapper = mountCard()
    await flushPromises()

    await pickFiles(wrapper, [new File(['1'], 'CURRENCY.xlsx')])
    await pickFiles(wrapper, [new File(['2'], 'COUNTRY.xlsx')])

    expect(cardNames(wrapper)).toEqual(['COUNTRY.xlsx', 'CURRENCY.xlsx'])
    wrapper.unmount()
  })

  it('单次选择超过剩余上限：按顺序保留前 N 个，不形成卡内错误，仅本次弹一次数量提示', async () => {
    api.getTask.mockResolvedValue(taskOf(['CURRENCY', 'COUNTRY']))
    const wrapper = mountCard()
    await flushPromises()

    await pickFiles(wrapper, [
      new File(['1'], 'CURRENCY.xlsx'),
      new File(['2'], 'COUNTRY.xlsx'),
      new File(['3'], 'EXTRA.xlsx')
    ])

    expect(cardNames(wrapper)).toEqual(['COUNTRY.xlsx', 'CURRENCY.xlsx'])
    expect(cardTestId(wrapper, 'import-prepare-count').text()).toBe('2/2')
    expect(globalError(wrapper)).toBe('')
    expect(message.warning).toHaveBeenCalledTimes(1)
    expect(message.warning).toHaveBeenCalledWith(expect.objectContaining({
      message: '文件数量超出上限。',
      duration: 3000
    }))
    expect(cardTestId(wrapper, 'import-prepare-choose').attributes('disabled')).toBeDefined()
    expect((cardTestId(wrapper, 'import-prepare-file').element as HTMLInputElement).disabled).toBe(true)
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeUndefined()
    expect(api.uploadFile).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('删除本地文件零请求；降到上限以下后选择与输入恢复', async () => {
    const wrapper = mountCard()
    await flushPromises()
    await pickFiles(wrapper, [new File(['x'], 'COUNTRY.xlsx')])
    expect(cardTestId(wrapper, 'import-prepare-choose').attributes('disabled')).toBeDefined()

    await fileCard(wrapper, 'COUNTRY.xlsx').get('[data-testid="import-prepare-remove"]').trigger('click')
    await flushPromises()

    expect(fileCards(wrapper)).toHaveLength(0)
    expect(cardTestId(wrapper, 'import-prepare-empty').text()).toContain('尚未选择文件')
    expect(cardTestId(wrapper, 'import-prepare-count').text()).toBe('0/1')
    expect(cardTestId(wrapper, 'import-prepare-choose').attributes('disabled')).toBeUndefined()
    expect((cardTestId(wrapper, 'import-prepare-file').element as HTMLInputElement).disabled).toBe(false)
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeDefined()
    expect(api.uploadFile).not.toHaveBeenCalled()
    expect(api.getFiles).toHaveBeenCalledTimes(1)
    wrapper.unmount()
  })

  it('ZIP 模式选择：accept .zip / single，选择后仅暂存，提交才可用', async () => {
    api.getTask.mockResolvedValue(taskOf(['CURRENCY', 'COUNTRY']))
    const wrapper = mountCard()
    await flushPromises()
    await pickMode(wrapper, 'ZIP')

    await pickFiles(wrapper, [new File(['z'], 'bundle.zip')])

    expect(api.uploadFile).not.toHaveBeenCalled()
    expect(cardNames(wrapper)).toEqual(['bundle.zip'])
    expect(statusOf(fileCard(wrapper, 'bundle.zip'))).toBe('待上传')
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeUndefined()
    const zipInput = cardTestId(wrapper, 'import-prepare-file').element as HTMLInputElement
    expect(zipInput.accept).toBe('.zip')
    expect(zipInput.multiple).toBe(false)
    wrapper.unmount()
  })

  it('模式切换保留本地文件：超限显示卡内数量错误并禁用选择/提交，不弹 toast；切回恢复', async () => {
    api.getTask.mockResolvedValue(taskOf(['CURRENCY', 'COUNTRY']))
    const wrapper = mountCard()
    await flushPromises()
    await pickFiles(wrapper, [new File(['1'], 'CURRENCY.xlsx'), new File(['2'], 'COUNTRY.xlsx')])

    await pickMode(wrapper, 'ZIP')

    expect(cardNames(wrapper)).toEqual(['COUNTRY.xlsx', 'CURRENCY.xlsx'])
    expect(cardTestId(wrapper, 'import-prepare-count').text()).toBe('2/1')
    expect(globalError(wrapper)).toBe('文件数量超出上限。')
    expect(message.warning).not.toHaveBeenCalled()
    expect(cardTestId(wrapper, 'import-prepare-choose').attributes('disabled')).toBeDefined()
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeDefined()
    expect(fileErrorOf(fileCard(wrapper, 'CURRENCY.xlsx'))).toBe('文件与当前上传方式不匹配，请删除后重新选择。')

    await pickMode(wrapper, 'EXCEL')

    expect(globalError(wrapper)).toBe('')
    expect(fileErrorOf(fileCard(wrapper, 'CURRENCY.xlsx'))).toBe('')
    expect(cardTestId(wrapper, 'import-prepare-count').text()).toBe('2/2')
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeUndefined()
    wrapper.unmount()
  })

  it('模式不匹配：文件卡与全局同时提示，禁用选择与提交；删除后恢复选择', async () => {
    const wrapper = mountCard()
    await flushPromises()
    await pickFiles(wrapper, [new File(['z'], 'wrong.zip')])

    expect(fileErrorOf(fileCard(wrapper, 'wrong.zip'))).toBe('文件与当前上传方式不匹配，请删除后重新选择。')
    expect(globalError(wrapper)).toBe('文件与当前上传方式不匹配，请删除后重新选择。')
    expect(cardTestId(wrapper, 'import-prepare-choose').attributes('disabled')).toBeDefined()
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeDefined()

    await fileCard(wrapper, 'wrong.zip').get('[data-testid="import-prepare-remove"]').trigger('click')
    await flushPromises()
    expect(globalError(wrapper)).toBe('')
    expect(cardTestId(wrapper, 'import-prepare-choose').attributes('disabled')).toBeUndefined()
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeDefined()
    wrapper.unmount()
  })

  it('不可上传文件：类型不支持 / 超过 5MB / 空文件各自文件级错误，同类全局错误仅一条', async () => {
    api.getTask.mockResolvedValue(taskOf(['CURRENCY', 'COUNTRY']))
    const oversized = new File(['x'], 'oversized.xlsx')
    Object.defineProperty(oversized, 'size', { value: 5 * 1024 * 1024 + 1, configurable: true })
    const wrapper = mountCard()
    await flushPromises()

    await pickFiles(wrapper, [new File(['c'], 'legacy.csv')])
    expect(fileErrorOf(fileCard(wrapper, 'legacy.csv'))).toBe('文件类型不支持。')
    expect(globalError(wrapper)).toBe('存在不能上传的文件，请处理后再提交。')
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeDefined()
    await fileCard(wrapper, 'legacy.csv').get('[data-testid="import-prepare-remove"]').trigger('click')
    await flushPromises()

    await pickFiles(wrapper, [oversized])
    expect(fileErrorOf(fileCard(wrapper, 'oversized.xlsx'))).toBe('文件大小超过 5MB。')
    expect(globalError(wrapper)).toBe('存在不能上传的文件，请处理后再提交。')
    await fileCard(wrapper, 'oversized.xlsx').get('[data-testid="import-prepare-remove"]').trigger('click')
    await flushPromises()

    const empty = new File([], 'empty-file.xlsx')
    Object.defineProperty(empty, 'size', { value: 0, configurable: true })
    await pickFiles(wrapper, [empty])
    expect(fileErrorOf(fileCard(wrapper, 'empty-file.xlsx'))).toBe('空文件，请重新选择。')
    expect(globalError(wrapper)).toBe('存在不能上传的文件，请处理后再提交。')
    expect(wrapper.findAll('[data-testid="import-prepare-error"]')).toHaveLength(1)
    wrapper.unmount()
  })

  it('多文件同时非法：全局仅一个错误区，每个文件卡各自展示文件级错误', async () => {
    api.getTask.mockResolvedValue(taskOf(['CURRENCY', 'COUNTRY']))
    const wrapper = mountCard()
    await flushPromises()

    await pickFiles(wrapper, [new File(['a'], 'bad-a.csv'), new File(['b'], 'bad-b.csv')])

    expect(wrapper.findAll('[data-testid="import-prepare-error"]')).toHaveLength(1)
    expect(globalError(wrapper)).toBe('存在不能上传的文件，请处理后再提交。')
    expect(fileErrorOf(fileCard(wrapper, 'bad-a.csv'))).toBe('文件类型不支持。')
    expect(fileErrorOf(fileCard(wrapper, 'bad-b.csv'))).toBe('文件类型不支持。')
    expect(cardTestId(wrapper, 'import-prepare-choose').attributes('disabled')).toBeDefined()
    wrapper.unmount()
  })

  it('文件名超过 255 字符 / 重复同名同大小：文件级要求错误，未超限长文件名可提交', async () => {
    api.getTask.mockResolvedValue(taskOf(['CURRENCY', 'COUNTRY']))
    const wrapper = mountCard()
    await flushPromises()

    const tooLong = new File(['x'], `CURRENCY_${'a'.repeat(246)}.xlsx`)
    await pickFiles(wrapper, [tooLong])
    expect(fileErrorOf(fileCard(wrapper, tooLong.name))).toBe('文件不符合上传要求。')
    expect(globalError(wrapper)).toBe('存在不能上传的文件，请处理后再提交。')
    await fileCard(wrapper, tooLong.name).get('[data-testid="import-prepare-remove"]').trigger('click')
    await flushPromises()

    const validLong = new File(['x'], `CURRENCY_${'a'.repeat(240)}.xlsx`)
    await pickFiles(wrapper, [validLong])
    expect(fileErrorOf(fileCard(wrapper, validLong.name))).toBe('')
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeUndefined()
    await fileCard(wrapper, validLong.name).get('[data-testid="import-prepare-remove"]').trigger('click')
    await flushPromises()

    await pickFiles(wrapper, [new File(['same'], 'CURRENCY.xlsx'), new File(['same'], 'CURRENCY.xlsx')])
    for (const card of fileCards(wrapper)) {
      expect(fileErrorOf(card)).toBe('文件不符合上传要求。')
    }
    expect(globalError(wrapper)).toBe('存在不能上传的文件，请处理后再提交。')
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeDefined()
    wrapper.unmount()
  })
})

describe('ImportPrepareCard：提交上传与唯一提交出口', () => {
  it('提交才上传临时 fileId：上传中锁定并显示“上传中…”，成功后直接提交临时引用候选', async () => {
    const pending = deferred<string>()
    api.uploadToFileStorage.mockReturnValueOnce(pending.promise)
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()
    expect(api.getFiles).toHaveBeenCalledTimes(1)

    const file = new File(['x'], 'COUNTRY.xlsx')
    await pickFiles(wrapper, [file])
    expect(api.uploadToFileStorage).not.toHaveBeenCalled()
    expect(api.uploadFile).not.toHaveBeenCalled()

    await clickSubmit(wrapper)

    expect(api.uploadToFileStorage).toHaveBeenCalledTimes(1)
    expect(api.uploadToFileStorage).toHaveBeenCalledWith(file)
    expect(api.uploadFile).not.toHaveBeenCalled()
    expect(api.getFiles).toHaveBeenCalledTimes(1)
    expect(submitHandler).not.toHaveBeenCalled()
    expect(statusOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('上传中…')
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeDefined()
    expect(cardTestId(wrapper, 'import-prepare-choose').attributes('disabled')).toBeDefined()
    expect(fileCard(wrapper, 'COUNTRY.xlsx').get('[data-testid="import-prepare-remove"]').attributes('disabled')).toBeDefined()
    expect(cardTestId(wrapper, 'import-prepare-cancel').attributes('disabled')).toBeDefined()

    pending.resolve('temp-country')
    await flushPromises()
    await flushPromises()

    expect(api.getFiles).toHaveBeenCalledTimes(1)
    expect(submitHandler).toHaveBeenCalledTimes(1)
    expect(submittedArgOf(submitHandler)).toMatchObject({
      mode: 'EXCEL',
      defCodes: ['COUNTRY'],
      files: [{
        uploadFileId: 'temp-country',
        fileName: 'COUNTRY.xlsx',
        size: 1,
        type: 'xlsx',
        coveredDefCodes: ['COUNTRY']
      }]
    })
    expect(wrapper.emitted('confirmed')).toBeUndefined()
    expect(statusOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('已上传')
    expect(wrapper.find('[data-testid="import-prepare-submit"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="import-prepare-cancel"]').exists()).toBe(false)
    expect(fileCard(wrapper, 'COUNTRY.xlsx').find('[data-testid="import-prepare-download"]').exists()).toBe(true)
    wrapper.unmount()
  })

  it('多文件按选择顺序上传临时引用（即使展示为后选在前），全部上传后才提交', async () => {
    api.getTask.mockResolvedValue(taskOf(['CURRENCY', 'COUNTRY']))
    api.uploadToFileStorage.mockImplementation(async (file: File) => `temp-${file.name}`)
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    await pickFiles(wrapper, [new File(['a'], 'CURRENCY.xlsx'), new File(['b'], 'COUNTRY.xlsx')])
    await clickSubmit(wrapper)

    expect((api.uploadToFileStorage.mock.calls.map((call) => (call[0] as File).name)))
      .toEqual(['CURRENCY.xlsx', 'COUNTRY.xlsx'])
    expect(api.uploadFile).not.toHaveBeenCalled()
    expect(submitHandler).toHaveBeenCalledTimes(1)
    expect(submittedArgOf(submitHandler)).toMatchObject({
      mode: 'EXCEL',
      defCodes: ['CURRENCY', 'COUNTRY'],
      files: [
        {uploadFileId: 'temp-CURRENCY.xlsx', coveredDefCodes: ['CURRENCY']},
        {uploadFileId: 'temp-COUNTRY.xlsx', coveredDefCodes: ['COUNTRY']}
      ]
    })
    expect(statusOf(fileCard(wrapper, 'CURRENCY.xlsx'))).toBe('已上传')
    expect(statusOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('已上传')
    wrapper.unmount()
  })

  it('部分失败保留成功文件：失败文件回待上传并展示原因，不调用 submitHandler；重试仅上传失败项', async () => {
    api.getTask.mockResolvedValue(taskOf(['CURRENCY', 'COUNTRY']))
    let failCountry = true
    api.uploadToFileStorage.mockImplementation(async (file: File) => {
      if (file.name === 'COUNTRY.xlsx' && failCountry) {
        throw new ApiError('文件不合法', 400, 'BAD_REQUEST', null)
      }
      return `temp-${file.name}`
    })
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    await pickFiles(wrapper, [new File(['a'], 'CURRENCY.xlsx'), new File(['b'], 'COUNTRY.xlsx')])
    await clickSubmit(wrapper)

    expect(api.uploadToFileStorage).toHaveBeenCalledTimes(2)
    expect(api.uploadFile).not.toHaveBeenCalled()
    expect(api.getFiles).toHaveBeenCalledTimes(1)
    expect(submitHandler).not.toHaveBeenCalled()
    expect(statusOf(fileCard(wrapper, 'CURRENCY.xlsx'))).toBe('已上传')
    expect(statusOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('待上传')
    expect(fileErrorOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('上传失败，请重试。')
    expect(globalError(wrapper)).toBe('上传失败，请重试。')
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeUndefined()

    failCountry = false
    await clickSubmit(wrapper)
    await flushPromises()

    expect(api.uploadToFileStorage).toHaveBeenCalledTimes(3)
    expect((api.uploadToFileStorage.mock.calls[2]?.[0] as File).name).toBe('COUNTRY.xlsx')
    expect(submitHandler).toHaveBeenCalledTimes(1)
    expect(submittedArgOf(submitHandler)).toMatchObject({
      files: [
        {uploadFileId: 'temp-CURRENCY.xlsx', coveredDefCodes: ['CURRENCY']},
        {uploadFileId: 'temp-COUNTRY.xlsx', coveredDefCodes: ['COUNTRY']}
      ]
    })
    expect(statusOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('已上传')
    wrapper.unmount()
  })

  it('临时上传网络错误保持结果未知：展示上传失败文案且不提交，重试成功后可提交', async () => {
    api.uploadToFileStorage.mockRejectedValueOnce(new Error('network'))
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    const file = new File(['x'], 'COUNTRY.xlsx')
    await pickFiles(wrapper, [file])
    await clickSubmit(wrapper)

    expect(submitHandler).not.toHaveBeenCalled()
    expect(statusOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('待上传')
    expect(fileErrorOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('上传失败，请重试。')
    expect(globalError(wrapper)).toBe('上传失败，请重试。')

    api.uploadToFileStorage.mockResolvedValue('temp-country')
    await clickSubmit(wrapper)
    await flushPromises()

    expect(api.uploadFile).not.toHaveBeenCalled()
    expect(submitHandler).toHaveBeenCalledTimes(1)
    expect(statusOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('已上传')
    expect(globalError(wrapper)).toBe('')
    wrapper.unmount()
  })

  it('单配置临时上传网络未知：不提交且清除未取得引用的上传态，重试上传成功后可提交', async () => {
    const file = new File(['x'], 'COUNTRY.xlsx')
    api.uploadToFileStorage.mockRejectedValueOnce(new Error('network'))
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    await pickFiles(wrapper, [file])
    await clickSubmit(wrapper)
    await flushPromises()

    expect(submitHandler).not.toHaveBeenCalled()
    expect(fileCards(wrapper)).toHaveLength(1)
    expect(cardNames(wrapper)).toEqual(['COUNTRY.xlsx'])
    expect(statusOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('待上传')
    expect(fileErrorOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('上传失败，请重试。')
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeUndefined()

    api.uploadToFileStorage.mockResolvedValue('temp-country')
    await clickSubmit(wrapper)
    await flushPromises()

    expect(api.uploadToFileStorage).toHaveBeenCalledTimes(2)
    expect(api.uploadFile).not.toHaveBeenCalled()
    expect(submitHandler).toHaveBeenCalledTimes(1)
    expect(wrapper.find('[data-testid="import-prepare-submit"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('多配置临时上传部分失败：仅重试失败项，成功项保留临时引用，全部齐全后提交', async () => {
    api.getTask.mockResolvedValue(taskOf(['CURRENCY', 'COUNTRY']))
    let failCurrency = true
    api.uploadToFileStorage.mockImplementation(async (file: File) => {
      if (file.name === 'CURRENCY.xlsx' && failCurrency) {
        throw new Error('network')
      }
      return `temp-${file.name}`
    })
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    await pickFiles(wrapper, [new File(['a'], 'CURRENCY.xlsx'), new File(['b'], 'COUNTRY.xlsx')])
    await clickSubmit(wrapper)
    await flushPromises()

    expect(submitHandler).not.toHaveBeenCalled()
    expect(fileCards(wrapper)).toHaveLength(2)
    expect(cardTestId(wrapper, 'import-prepare-count').text()).toBe('2/2')
    expect(globalError(wrapper)).toBe('上传失败，请重试。')
    expect(statusOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('已上传')
    expect(statusOf(fileCard(wrapper, 'CURRENCY.xlsx'))).toBe('待上传')
    expect(fileErrorOf(fileCard(wrapper, 'CURRENCY.xlsx'))).toBe('上传失败，请重试。')
    expect(fileErrorOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('')
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeUndefined()

    failCurrency = false
    await clickSubmit(wrapper)
    await flushPromises()

    expect(api.uploadToFileStorage).toHaveBeenCalledTimes(3)
    expect((api.uploadToFileStorage.mock.calls[2]?.[0] as File).name).toBe('CURRENCY.xlsx')
    expect(submitHandler).toHaveBeenCalledTimes(1)
    expect(statusOf(fileCard(wrapper, 'CURRENCY.xlsx'))).toBe('已上传')
    expect(globalError(wrapper)).toBe('')
    wrapper.unmount()
  })

  it('确认 400 可编辑重试：保留本地文件与安全详情，旧临时引用失效并在重试时重新上传', async () => {
    const file = new File(['x'], 'COUNTRY.xlsx')
    api.uploadToFileStorage.mockResolvedValue('temp-country')
    const submitHandler = vi.fn()
      .mockRejectedValueOnce(new ApiError('导入提交校验失败', 400, 'BAD_REQUEST',
        {message: '临时上传校验失败：文件名无法匹配配置编码'}))
      .mockResolvedValueOnce(undefined)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    await pickFiles(wrapper, [file])
    await clickSubmit(wrapper)
    await flushPromises()

    expect(globalError(wrapper)).toBe('临时上传校验失败：文件名无法匹配配置编码')
    expect(wrapper.find('[data-testid="import-prepare-readonly"]').exists()).toBe(false)
    expect(cardNames(wrapper)).toEqual(['COUNTRY.xlsx'])
    expect(statusOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('待上传')
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeUndefined()
    const first = submitHandler.mock.calls[0]?.[0] as {attempt: string}
    expect(first.attempt).toEqual(expect.any(String))

    await clickSubmit(wrapper)
    await flushPromises()

    expect(api.uploadToFileStorage).toHaveBeenCalledTimes(2)
    expect(api.uploadFile).not.toHaveBeenCalled()
    expect(submitHandler).toHaveBeenCalledTimes(2)
    expect((submitHandler.mock.calls[1]?.[0] as {attempt: string}).attempt).toBe(first.attempt)
    expect(wrapper.find('[data-testid="import-prepare-submit"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('临时上传 409 冲突：映射为文件不符合上传要求与全局本地不合规，不提交', async () => {
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()
    api.uploadToFileStorage.mockRejectedValueOnce(new ApiError('Multiple files match the same configuration code: COUNTRY', 409, 'BAD_REQUEST', null))

    await pickFiles(wrapper, [new File(['x'], 'COUNTRY.xlsx')])
    await clickSubmit(wrapper)

    expect(submitHandler).not.toHaveBeenCalled()
    expect(fileErrorOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('文件不符合上传要求。')
    expect(globalError(wrapper)).toBe('存在不能上传的文件，请处理后再提交。')
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeDefined()
    wrapper.unmount()
  })

  it('上传失败有后端具体原因：全局错误条与对应文件卡同时优先展示安全字段内容', async () => {
    const cases = [
      { body: { message: '后端消息：文件名无法匹配配置编码' }, expected: '后端消息：文件名无法匹配配置编码' },
      { body: { error: '后端 error 字段原因' }, expected: '后端 error 字段原因' },
      { body: { detail: '后端 detail 字段原因' }, expected: '后端 detail 字段原因' },
      { body: { message: 'message 优先', error: 'error 次之', detail: 'detail 最后' }, expected: 'message 优先' }
    ]
    for (const item of cases) {
      api.uploadToFileStorage.mockRejectedValueOnce(new ApiError('上传失败', 400, 'BAD_REQUEST', item.body))
      const wrapper = mountCard()
      await flushPromises()
      await pickFiles(wrapper, [new File(['x'], 'COUNTRY.xlsx')])
      await clickSubmit(wrapper)

      expect(fileErrorOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe(item.expected)
      expect(globalError(wrapper)).toBe(item.expected)
      expect(wrapper.text()).not.toContain('"success"')
      expect(wrapper.text()).not.toContain('"code"')
      wrapper.unmount()
    }
  })

  it('上传失败无安全详情：全局错误条与文件卡同时回退通用文案，不展示 HTML 或完整响应体', async () => {
    const bodies: unknown[] = [
      null,
      '<!doctype html><html><body>502 Bad Gateway</body></html>',
      { stack: 'secret-stack' },
      { message: '   ' }
    ]
    for (const body of bodies) {
      api.uploadToFileStorage.mockRejectedValueOnce(new ApiError('上传失败', 400, 'BAD_REQUEST', body))
      const wrapper = mountCard()
      await flushPromises()
      await pickFiles(wrapper, [new File(['x'], 'COUNTRY.xlsx')])
      await clickSubmit(wrapper)

      expect(fileErrorOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('上传失败，请重试。')
      expect(globalError(wrapper)).toBe('上传失败，请重试。')
      expect(wrapper.text()).not.toContain('502 Bad Gateway')
      expect(wrapper.text()).not.toContain('secret-stack')
      wrapper.unmount()
    }
  })

  it('临时上传 409 冲突有具体原因：全局错误条与文件卡同时展示后端原因，无详情保持原通用兜底', async () => {
    api.uploadToFileStorage.mockRejectedValueOnce(new ApiError(
      'Multiple files match the same configuration code: COUNTRY',
      409,
      'BAD_REQUEST',
      { message: '多个文件匹配同一配置编码：COUNTRY' }
    ))
    const wrapper = mountCard()
    await flushPromises()
    await pickFiles(wrapper, [new File(['x'], 'COUNTRY.xlsx')])
    await clickSubmit(wrapper)

    expect(fileErrorOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('多个文件匹配同一配置编码：COUNTRY')
    expect(globalError(wrapper)).toBe('多个文件匹配同一配置编码：COUNTRY')
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeDefined()
    wrapper.unmount()
  })

  it('临时上传成功后不再调用 getFiles 对账，直接提交临时引用候选', async () => {
    const file = new File(['x'], 'COUNTRY.xlsx')
    api.uploadToFileStorage.mockResolvedValueOnce('temp-country')
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    await pickFiles(wrapper, [file])
    await clickSubmit(wrapper)
    await flushPromises()

    expect(api.getFiles).toHaveBeenCalledTimes(1)
    expect(api.uploadToFileStorage).toHaveBeenCalledWith(file)
    expect(api.uploadFile).not.toHaveBeenCalled()
    expect(submitHandler).toHaveBeenCalledTimes(1)
    expect(submittedArgOf(submitHandler)).toMatchObject({
      mode: 'EXCEL',
      defCodes: ['COUNTRY'],
      files: [{uploadFileId: 'temp-country', fileName: 'COUNTRY.xlsx'}]
    })
    expect(submittedArgOf(submitHandler)).not.toHaveProperty('serverFiles')
    wrapper.unmount()
  })

  it('临时上传进行中整卡锁定：取消禁用且点击零事件，完成后按临时引用继续提交', async () => {
    const file = new File(['x'], 'COUNTRY.xlsx')
    const pendingUpload = deferred<string>()
    api.uploadToFileStorage.mockReturnValueOnce(pendingUpload.promise)
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    await pickFiles(wrapper, [file])
    await clickSubmit(wrapper)
    await flushPromises()
    expect(statusOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('上传中…')
    expect(cardTestId(wrapper, 'import-prepare-cancel').attributes('disabled')).toBeDefined()
    expect(cardTestId(wrapper, 'import-prepare-template').attributes('disabled')).toBeDefined()
    await cardTestId(wrapper, 'import-prepare-cancel').trigger('click')
    await flushPromises()
    expect(wrapper.emitted('cancel')).toBeUndefined()
    expect(submitHandler).not.toHaveBeenCalled()

    pendingUpload.resolve('temp-country')
    await flushPromises()
    await flushPromises()
    expect(submitHandler).toHaveBeenCalledTimes(1)
    wrapper.unmount()
  })

  it('旧服务端 UPLOAD 行仅展示与下载，不作为临时候选；需选择本地临时文件后提交', async () => {
    api.getFiles.mockResolvedValue(uploadFiles(['COUNTRY']))
    api.uploadToFileStorage.mockResolvedValue('temp-country')
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    expect(cardNames(wrapper)).toEqual(['COUNTRY.xlsx'])
    expect(statusOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('已上传')
    expect(cardTestId(wrapper, 'import-prepare-count').text()).toBe('0/1')
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeDefined()
    await fileCard(wrapper, 'COUNTRY.xlsx').get('[data-testid="import-prepare-download"]').trigger('click')
    await flushPromises()
    expect(api.downloadUploadFile).toHaveBeenCalledWith('7', 'COUNTRY')
    expect(downloadBlob).toHaveBeenCalledWith(expect.any(Blob), 'COUNTRY.xlsx')

    await pickFiles(wrapper, [new File(['x'], 'COUNTRY.xlsx')])
    await clickSubmit(wrapper)
    await flushPromises()

    expect(api.uploadToFileStorage).toHaveBeenCalledTimes(1)
    expect(api.uploadFile).not.toHaveBeenCalled()
    expect(submitHandler).toHaveBeenCalledTimes(1)
    expect(submittedArgOf(submitHandler)).not.toHaveProperty('serverFiles')
    wrapper.unmount()
  })

  it('预检提交失败：展示“预检启动失败，请重试。”，文件保留并可重试', async () => {
    const file = new File(['x'], 'COUNTRY.xlsx')
    api.uploadToFileStorage.mockResolvedValue('temp-country')
    const submitHandler = vi.fn()
      .mockRejectedValueOnce(new Error('confirm failed'))
      .mockResolvedValueOnce(undefined)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    await pickFiles(wrapper, [file])
    await clickSubmit(wrapper)
    await flushPromises()

    expect(submitHandler).toHaveBeenCalledTimes(1)
    expect(globalError(wrapper)).toBe('预检启动失败，请重试。')
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeUndefined()
    expect(statusOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('已上传')

    await clickSubmit(wrapper)
    await flushPromises()

    expect(submitHandler).toHaveBeenCalledTimes(2)
    expect(api.uploadToFileStorage).toHaveBeenCalledTimes(1)
    expect(api.uploadFile).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="import-prepare-submit"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('预检提交失败：全局错误条优先展示后端具体原因，文件卡不重复文件错误', async () => {
    const file = new File(['x'], 'COUNTRY.xlsx')
    api.uploadToFileStorage.mockResolvedValue('temp-country')
    const submitHandler = vi.fn().mockRejectedValueOnce(new ApiError(
      'Precheck failed',
      400,
      'PRECHECK_NOT_PASSED',
      { success: false, code: 'PRECHECK_NOT_PASSED', message: '预检未通过：任务状态已变更' }
    ))
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    await pickFiles(wrapper, [file])
    await clickSubmit(wrapper)

    expect(globalError(wrapper)).toBe('预检未通过：任务状态已变更')
    expect(fileErrorOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('')
    expect(wrapper.text()).not.toContain('上传失败，请重试')
    wrapper.unmount()
  })

  it('serverError 展示后端具体原因并禁用/锁定提交入口（不可提交时）', async () => {
    api.getFiles.mockResolvedValue(uploadFiles(['COUNTRY']))
    const wrapper = mountCard({ serverError: '后端预检失败：任务状态已变更' })
    await flushPromises()

    expect(globalError(wrapper)).toBe('后端预检失败：任务状态已变更')
    wrapper.unmount()
  })

  it('取消操作：发出 cancel，不触发上传或提交', async () => {
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    await cardTestId(wrapper, 'import-prepare-cancel').trigger('click')
    await flushPromises()

    expect(wrapper.emitted('cancel')).toHaveLength(1)
    expect(api.uploadFile).not.toHaveBeenCalled()
    expect(submitHandler).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('上传中取消禁用：点击零事件/零请求/零清理；迟到中断不会卡在上传中', async () => {
    const pending = deferred<string>()
    const file = new File(['x'], 'COUNTRY.xlsx')
    api.uploadToFileStorage.mockReturnValueOnce(pending.promise)
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    await pickFiles(wrapper, [file])
    await clickSubmit(wrapper)
    api.getFiles.mockClear()

    const cancel = cardTestId(wrapper, 'import-prepare-cancel')
    expect(cancel.attributes('disabled')).toBeDefined()
    expect(cardTestId(wrapper, 'import-prepare-template').attributes('disabled')).toBeDefined()
    expect(cardTestId(wrapper, 'import-prepare-choose').attributes('disabled')).toBeDefined()
    expect(cardTestId(wrapper, 'import-prepare-mode-EXCEL').attributes('disabled')).toBeDefined()
    expect(fileCard(wrapper, 'COUNTRY.xlsx').get('[data-testid="import-prepare-remove"]').attributes('disabled')).toBeDefined()
    await cancel.trigger('click')
    await flushPromises()

    expect(wrapper.emitted('cancel')).toBeUndefined()
    expect(statusOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('上传中…')

    pending.reject(new Error('upload aborted'))
    await flushPromises()
    await flushPromises()

    expect(api.getFiles).not.toHaveBeenCalled()
    expect(submitHandler).not.toHaveBeenCalled()
    expect(wrapper.emitted('cancel')).toBeUndefined()
    expect(statusOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('待上传')
    expect(fileErrorOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('上传失败，请重试。')
    expect(cardTestId(wrapper, 'import-prepare-cancel').attributes('disabled')).toBeUndefined()
    wrapper.unmount()
  })

  it('上传在途转为只读/停止：清本地未提交草稿，迟到中断不发起对账也不提交', async () => {
    const pending = deferred<string>()
    const file = new File(['x'], 'COUNTRY.xlsx')
    api.uploadToFileStorage.mockReturnValueOnce(pending.promise)
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    await pickFiles(wrapper, [file])
    await clickSubmit(wrapper)
    expect(statusOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('上传中…')
    api.getFiles.mockClear()

    await wrapper.setProps({ readonly: true })
    await flushPromises()
    expect(fileCards(wrapper)).toHaveLength(0)
    expect(cardTestId(wrapper, 'import-prepare-readonly').text()).not.toContain('COUNTRY.xlsx')

    pending.reject(new Error('late upload abort'))
    await flushPromises()
    await flushPromises()

    expect(api.getFiles).not.toHaveBeenCalled()
    expect(submitHandler).not.toHaveBeenCalled()
    expect(fileCards(wrapper)).toHaveLength(0)
    wrapper.unmount()
  })

  it('上传在途转为只读后迟到成功响应：不把临时引用或本地草稿写成已提交值', async () => {
    const pending = deferred<string>()
    const file = new File(['x'], 'COUNTRY.xlsx')
    api.uploadToFileStorage.mockReturnValueOnce(pending.promise)
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    await pickFiles(wrapper, [file])
    await clickSubmit(wrapper)
    await wrapper.setProps({ readonly: true })
    await flushPromises()
    expect(fileCards(wrapper)).toHaveLength(0)
    api.getFiles.mockClear()

    pending.resolve('temp-country')
    await flushPromises()
    await flushPromises()

    expect(api.getFiles).not.toHaveBeenCalled()
    expect(submitHandler).not.toHaveBeenCalled()
    expect(fileCards(wrapper)).toHaveLength(0)
    wrapper.unmount()
  })
})

describe('ImportPrepareCard：operation 代次、任务切换与只读', () => {
  it('初始加载核对中整卡禁用（模式/模板/取消）：旧加载不被作废，核对完成后恢复且可提交', async () => {
    const pendingTask = deferred<Task>()
    const pendingFiles = deferred<TaskFile[]>()
    api.getTask.mockReset()
    api.getTask.mockReturnValueOnce(pendingTask.promise)
    api.getFiles.mockReset()
    api.getFiles.mockReturnValueOnce(pendingFiles.promise)
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler, defCodes: ['COUNTRY'] })
    await flushPromises()

    expect(wrapper.find('[data-testid="import-prepare-reconciling"]').exists()).toBe(true)
    expect(cardTestId(wrapper, 'import-prepare-mode-ZIP').attributes('disabled')).toBeDefined()
    expect(cardTestId(wrapper, 'import-prepare-template').attributes('disabled')).toBeDefined()
    expect(cardTestId(wrapper, 'import-prepare-cancel').attributes('disabled')).toBeDefined()
    api.downloadTemplates.mockClear()
    await pickMode(wrapper, 'ZIP')
    await cardTestId(wrapper, 'import-prepare-template').trigger('click')
    await cardTestId(wrapper, 'import-prepare-cancel').trigger('click')
    await flushPromises()
    expect((cardTestId(wrapper, 'import-prepare-mode-ZIP').element as HTMLInputElement).checked).toBe(false)
    expect(api.downloadTemplates).not.toHaveBeenCalled()
    expect(wrapper.emitted('cancel')).toBeUndefined()
    expect(wrapper.find('[data-testid="import-prepare-reconciling"]').exists()).toBe(true)

    pendingTask.resolve(taskOf(['COUNTRY']))
    pendingFiles.resolve(uploadFiles(['COUNTRY']))
    await flushPromises()
    await flushPromises()

    expect(api.getTask).toHaveBeenCalledTimes(1)
    expect(api.getFiles).toHaveBeenCalledTimes(1)
    expect(wrapper.find('[data-testid="import-prepare-reconciling"]').exists()).toBe(false)
    expect(cardNames(wrapper)).toEqual(['COUNTRY.xlsx'])
    expect(statusOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('已上传')
    expect(cardTestId(wrapper, 'import-prepare-count').text()).toBe('0/1')
    expect(cardTestId(wrapper, 'import-prepare-cancel').attributes('disabled')).toBeUndefined()
    await pickMode(wrapper, 'ZIP')
    expect((cardTestId(wrapper, 'import-prepare-mode-ZIP').element as HTMLInputElement).checked).toBe(true)
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeDefined()
    api.uploadToFileStorage.mockResolvedValue('temp-zip')
    await pickFiles(wrapper, [new File(['z'], 'bundle.zip')])
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeUndefined()
    await clickSubmit(wrapper)
    await flushPromises()
    expect(api.uploadFile).not.toHaveBeenCalled()
    expect(api.uploadToFileStorage).toHaveBeenCalledWith(expect.any(File))
    expect(submitHandler).toHaveBeenCalledTimes(1)
    wrapper.unmount()
  })

  it('初始加载核对中模板禁用且零请求：核对完成后模板下载恢复，不打断任务与文件加载', async () => {
    const pendingTask = deferred<Task>()
    const pendingFiles = deferred<TaskFile[]>()
    const pendingTemplate = deferred<Blob>()
    api.getTask.mockReset()
    api.getTask.mockReturnValueOnce(pendingTask.promise)
    api.getFiles.mockReset()
    api.getFiles.mockReturnValueOnce(pendingFiles.promise)
    api.downloadTemplates.mockReturnValueOnce(pendingTemplate.promise)
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler, defCodes: ['COUNTRY'] })
    await flushPromises()

    expect(wrapper.find('[data-testid="import-prepare-reconciling"]').exists()).toBe(true)
    const template = cardTestId(wrapper, 'import-prepare-template')
    expect(template.attributes('disabled')).toBeDefined()
    await template.trigger('click')
    await flushPromises()
    expect(api.downloadTemplates).not.toHaveBeenCalled()
    expect(template.text()).toContain('下载')

    pendingTask.resolve(taskOf(['COUNTRY']))
    pendingFiles.resolve(uploadFiles(['COUNTRY']))
    await flushPromises()
    expect(wrapper.find('[data-testid="import-prepare-reconciling"]').exists()).toBe(false)
    expect(cardNames(wrapper)).toEqual(['COUNTRY.xlsx'])
    expect(statusOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('已上传')
    expect(cardTestId(wrapper, 'import-prepare-count').text()).toBe('0/1')
    expect(template.attributes('disabled')).toBeUndefined()
    await template.trigger('click')
    await flushPromises()
    expect(api.downloadTemplates).toHaveBeenCalledWith('7', ['COUNTRY'])
    expect(cardTestId(wrapper, 'import-prepare-template').text()).toContain('正在下载…')

    pendingTemplate.resolve(new Blob(['tpl']))
    await flushPromises()
    expect(downloadBlob).toHaveBeenCalledWith(expect.any(Blob), 'COUNTRY.xlsx')
    expect(cardTestId(wrapper, 'import-prepare-template').text()).toContain('下载')
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeDefined()

    api.uploadToFileStorage.mockResolvedValue('temp-country')
    await pickFiles(wrapper, [new File(['x'], 'COUNTRY.xlsx')])
    await clickSubmit(wrapper)
    await flushPromises()
    expect(api.uploadFile).not.toHaveBeenCalled()
    expect(api.uploadToFileStorage).toHaveBeenCalledWith(expect.any(File))
    expect(submitHandler).toHaveBeenCalledTimes(1)
    wrapper.unmount()
  })

  it('工作区切到 B：原任务数据与本地文件保留、无 stale、仍可操作；取消不保存', async () => {
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler, defCodes: ['COUNTRY'] })
    await flushPromises()
    await pickFiles(wrapper, [new File(['x'], 'COUNTRY.xlsx')])
    expect(api.getTask).toHaveBeenCalledTimes(1)
    expect(api.getFiles).toHaveBeenCalledTimes(1)

    useWorkspaceStore().enterPage({ pageId: 'import', page: 'import', taskType: 'IMPORT', step: 'UPLOAD', taskId: '99' })
    await flushPromises()

    expect(api.getTask).toHaveBeenCalledTimes(1)
    expect(api.getFiles).toHaveBeenCalledTimes(1)
    expect(wrapper.find('[data-testid="import-prepare-stale"]').exists()).toBe(false)
    expect(fileCards(wrapper)).toHaveLength(1)
    expect(cardNames(wrapper)).toEqual(['COUNTRY.xlsx'])
    expect(cardTestId(wrapper, 'import-prepare-template').attributes('disabled')).toBeUndefined()
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeUndefined()
    expect(cardTestId(wrapper, 'import-prepare-cancel').attributes('disabled')).toBeUndefined()
    expect((cardTestId(wrapper, 'import-prepare-mode-EXCEL').element as HTMLInputElement).disabled).toBe(false)

    const sessionBefore = storageKeysOf(sessionStorage)
    const localBefore = storageKeysOf(localStorage)
    api.uploadFile.mockClear()
    await cardTestId(wrapper, 'import-prepare-cancel').trigger('click')
    await flushPromises()
    expect(wrapper.emitted('cancel')).toHaveLength(1)
    expect(api.uploadFile).not.toHaveBeenCalled()
    expect(submitHandler).not.toHaveBeenCalled()
    expect(storageKeysOf(sessionStorage)).toEqual(sessionBefore)
    expect(storageKeysOf(localStorage)).toEqual(localBefore)
    wrapper.unmount()
  })

  it('切到 B 再切回原任务 A：不额外刷新检测，不重复请求 getTask/getFiles', async () => {
    const wrapper = mountCard()
    await flushPromises()
    expect(api.getTask).toHaveBeenCalledTimes(1)
    expect(api.getFiles).toHaveBeenCalledTimes(1)

    useWorkspaceStore().enterPage({ pageId: 'import', page: 'import', taskType: 'IMPORT', step: 'UPLOAD', taskId: '99' })
    await flushPromises()
    expect(wrapper.find('[data-testid="import-prepare-stale"]').exists()).toBe(false)

    useWorkspaceStore().enterPage({ pageId: 'import', page: 'import', taskType: 'IMPORT', step: 'UPLOAD', taskId: '7' })
    await flushPromises()

    expect(api.getTask).toHaveBeenCalledTimes(1)
    expect(api.getFiles).toHaveBeenCalledTimes(1)
    expect(wrapper.find('[data-testid="import-prepare-stale"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="import-prepare-reconciling"]').exists()).toBe(false)
    expect(cardTestId(wrapper, 'import-prepare-count').text()).toBe('0/1')
    wrapper.unmount()
  })

  it('workspace B/null 下取消仍发出且不保存业务值（零上传/零提交/零存储写入）', async () => {
    for (const target of ['99', null] as const) {
      vi.clearAllMocks()
      api.listDefinitions.mockResolvedValue([])
      api.downloadTemplates.mockResolvedValue(new Blob(['tpl']))
      api.downloadUploadFile.mockResolvedValue(new Blob(['upload']))
      api.getTask.mockResolvedValue(taskOf(['COUNTRY']))
      api.getFiles.mockResolvedValue([])
      useWorkspaceStore().enterPage({
        pageId: 'import',
        page: 'import',
        taskType: target === null ? null : 'IMPORT',
        step: target === null ? null : 'UPLOAD',
        taskId: target
      })
      const submitHandler = vi.fn(async () => undefined)
      const wrapper = mountCard({ submitHandler })
      await flushPromises()
      const sessionBefore = storageKeysOf(sessionStorage)
      const localBefore = storageKeysOf(localStorage)

      const cancelButton = cardTestId(wrapper, 'import-prepare-cancel')
      expect(cancelButton.attributes('disabled')).toBeUndefined()
      await cancelButton.trigger('click')
      await flushPromises()

      expect(wrapper.emitted('cancel')).toHaveLength(1)
      expect(api.uploadFile).not.toHaveBeenCalled()
      expect(submitHandler).not.toHaveBeenCalled()
      expect(storageKeysOf(sessionStorage)).toEqual(sessionBefore)
      expect(storageKeysOf(localStorage)).toEqual(localBefore)
      wrapper.unmount()
    }
  })

  it('workspace.taskId=null 挂载：仍按 props.taskId=7 加载原任务并可选择文件，无 stale', async () => {
    useWorkspaceStore().enterPage({ pageId: 'import', page: 'import', taskType: null, step: null, taskId: null })
    api.getTask.mockResolvedValue(taskOf(['COUNTRY']))
    api.getFiles.mockResolvedValue([])
    api.listDefinitions.mockResolvedValue([{ code: 'COUNTRY', name: '国家' }])
    const submitHandler = vi.fn(async () => undefined)

    const wrapper = mountCard({ submitHandler, defCodes: ['COUNTRY'] })
    await flushPromises()

    expect(api.getTask).toHaveBeenCalledWith('7')
    expect(api.getFiles).toHaveBeenCalledWith('7')
    expect(wrapper.find('[data-testid="import-prepare-stale"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="import-prepare-reconciling"]').exists()).toBe(false)
    expect(cardTestId(wrapper, 'import-prepare-template').attributes('disabled')).toBeUndefined()
    expect(cardTestId(wrapper, 'import-prepare-cancel').attributes('disabled')).toBeUndefined()
    expect((cardTestId(wrapper, 'import-prepare-mode-EXCEL').element as HTMLInputElement).disabled).toBe(false)

    await pickFiles(wrapper, [new File(['x'], 'COUNTRY.xlsx')])
    expect(fileCards(wrapper)).toHaveLength(1)
    expect(cardNames(wrapper)).toEqual(['COUNTRY.xlsx'])
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeUndefined()
    wrapper.unmount()
  })

  it('上传在途切到 B：迟到临时上传回包仍收口原卡并提交（workspace 不再作废在途操作）', async () => {
    const pending = deferred<string>()
    api.uploadToFileStorage.mockReturnValueOnce(pending.promise)
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler, defCodes: ['COUNTRY'] })
    await flushPromises()

    await pickFiles(wrapper, [new File(['x'], 'COUNTRY.xlsx')])
    await clickSubmit(wrapper)
    api.getFiles.mockClear()

    useWorkspaceStore().enterPage({ pageId: 'import', page: 'import', taskType: 'IMPORT', step: 'UPLOAD', taskId: '99' })
    await flushPromises()
    pending.resolve('temp-country')
    await flushPromises()
    await flushPromises()

    expect(api.getFiles).not.toHaveBeenCalled()
    expect(submitHandler).toHaveBeenCalledTimes(1)
    expect(submittedArgOf(submitHandler)).toMatchObject({
      files: [{uploadFileId: 'temp-country', fileName: 'COUNTRY.xlsx'}]
    })
    expect(fileCards(wrapper)).toHaveLength(1)
    expect(wrapper.find('[data-testid="import-prepare-stale"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('workspace B/null 交替连续 3 次刷新：每次按 props.taskId=7 加载同一原任务且无 stale', async () => {
    api.getTask.mockResolvedValue(taskOf(['COUNTRY']))
    api.getFiles.mockResolvedValue(uploadFiles(['COUNTRY']))
    api.listDefinitions.mockResolvedValue([{ code: 'COUNTRY', name: '国家' }])
    const targets = ['99', null, '7'] as const
    for (const target of targets) {
      api.getTask.mockClear()
      api.getFiles.mockClear()
      api.listDefinitions.mockClear()
      useWorkspaceStore().enterPage({
        pageId: 'import',
        page: 'import',
        taskType: target === null ? null : 'IMPORT',
        step: target === null ? null : 'UPLOAD',
        taskId: target
      })
      const wrapper = mountCard()
      await flushPromises()

      expect(api.getTask).toHaveBeenCalledTimes(1)
      expect(api.getTask).toHaveBeenCalledWith('7')
      expect(api.getFiles).toHaveBeenCalledTimes(1)
      expect(api.getFiles).toHaveBeenCalledWith('7')
      expect(wrapper.find('[data-testid="import-prepare-stale"]').exists()).toBe(false)
      expect(cardNames(wrapper)).toEqual(['COUNTRY.xlsx'])
      expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeDefined()
      wrapper.unmount()
    }
  })

  it('上传在途卸载组件 ⇒ 迟到回包不写状态、不发起对账', async () => {
    const pending = deferred<string>()
    api.uploadToFileStorage.mockReturnValueOnce(pending.promise)
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    await pickFiles(wrapper, [new File(['x'], 'COUNTRY.xlsx')])
    await clickSubmit(wrapper)
    api.getFiles.mockClear()
    wrapper.unmount()
    pending.resolve('temp-country')
    await flushPromises()

    expect(api.getFiles).not.toHaveBeenCalled()
    expect(submitHandler).not.toHaveBeenCalled()
  })

  it('只读历史卡：不加载当前任务，显示中性配置说明且原卡控件全部禁用、无操作区', async () => {
    const wrapper = mountCard({ readonly: true })
    await flushPromises()

    expect(api.getTask).not.toHaveBeenCalled()
    expect(api.getFiles).not.toHaveBeenCalled()
    const readonly = cardTestId(wrapper, 'import-prepare-readonly')
    expect(readonly.text()).toContain('配置项以任务记录为准')
    expect(readonly.text()).not.toContain('尚未选择配置项')
    expect(cardTestId(wrapper, 'import-prepare-defs').text()).toBe('配置项以任务记录为准')
    expect(readonly.text()).toContain('文件清单以任务记录为准')
    expect(readonly.text()).not.toContain('尚未选择文件')
    expect(cardTestId(wrapper, 'import-prepare-count').text()).toBe('—')
    expect(readonly.findAll('[data-testid="import-prepare-file-card"]')).toHaveLength(0)
    expect(cardTestId(wrapper, 'import-prepare-choose').attributes('disabled')).toBeDefined()
    expect((cardTestId(wrapper, 'import-prepare-file').element as HTMLInputElement).disabled).toBe(true)
    expect((cardTestId(wrapper, 'import-prepare-mode-EXCEL').element as HTMLInputElement).disabled).toBe(true)
    expect((cardTestId(wrapper, 'import-prepare-mode-ZIP').element as HTMLInputElement).disabled).toBe(true)
    expect(cardTestId(wrapper, 'import-prepare-template').attributes('disabled')).toBeDefined()
    expect(wrapper.find('[data-testid="import-prepare-submit"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="import-prepare-cancel"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('提交仅发送临时引用候选、零存储写入；只读卡只能凭服务端受理快照恢复（临时引用不恢复为提交值）', async () => {
    const file = new File(['x'], 'COUNTRY.xlsx')
    api.uploadToFileStorage.mockResolvedValue('temp-country')
    const storageWrites: string[] = []
    const setItemSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation((key) => {
      storageWrites.push(String(key))
    })
    const submitHandler = vi.fn(async (_submission: unknown) => undefined)
    const toolCallId = 'call-readonly-snapshot'
    const live = mountCard({ submitHandler, toolCallId })
    await flushPromises()

    await pickFiles(live, [file])
    await clickSubmit(live)
    await flushPromises()
    expect(submitHandler).toHaveBeenCalledTimes(1)
    const candidate = submittedArgOf(submitHandler) as unknown as Record<string, unknown> & {
      files: Array<Record<string, unknown>>
    }
    expect(candidate.mode).toBe('EXCEL')
    expect(candidate.defCodes).toEqual(['COUNTRY'])
    expect(candidate.attempt).toEqual(expect.any(String))
    expect(candidate).not.toHaveProperty('serverFiles')
    expect(candidate.files).toEqual([{
      uploadFileId: 'temp-country',
      fileName: 'COUNTRY.xlsx',
      size: 1,
      type: 'xlsx',
      coveredDefCodes: ['COUNTRY']
    }])
    expect(parseImportPrepareSubmission(candidate)).toBeNull()
    expect(storageWrites).toEqual([])
    const storedKeys = storageKeysOf(sessionStorage).concat(storageKeysOf(localStorage))
    expect(storedKeys.some((key) => /import|draft|prepare|call-readonly-snapshot/i.test(key))).toBe(false)
    expect(live.find('[data-testid="import-prepare-submit"]').exists()).toBe(false)
    expect(live.find('[data-testid="import-prepare-cancel"]').exists()).toBe(false)
    live.unmount()
    setItemSpy.mockRestore()

    const acceptedSnapshot = {
      mode: 'EXCEL',
      defCodes: ['COUNTRY'],
      files: [{
        uploadFileId: 'temp-country',
        fileName: 'COUNTRY.xlsx',
        size: 1,
        type: 'xlsx',
        coveredDefCodes: ['COUNTRY']
      }],
      serverFiles: [{
        defCode: 'COUNTRY',
        fileName: 'COUNTRY.xlsx',
        fileType: 'UPLOAD',
        storageKey: 'storage-COUNTRY'
      }]
    }
    api.getTask.mockClear()
    api.getFiles.mockClear()
    api.downloadUploadFile.mockClear()
    downloadBlob.mockClear()
    const readonly = mountCard({
      readonly: true,
      toolCallId,
      submission: JSON.parse(JSON.stringify(acceptedSnapshot))
    })
    await flushPromises()

    expect(api.getTask).not.toHaveBeenCalled()
    expect(api.getFiles).not.toHaveBeenCalled()
    const readonlyRoot = cardTestId(readonly, 'import-prepare-readonly')
    expect(readonlyRoot.findAll('[data-testid="import-prepare-file-card"]')).toHaveLength(1)
    expect(cardNames(readonly)).toEqual(['COUNTRY.xlsx'])
    expect(statusOf(fileCard(readonly, 'COUNTRY.xlsx'))).toBe('已上传')
    expect(cardTestId(readonly, 'import-prepare-count').text()).toBe('1/1')
    expect(cardTestId(readonly, 'import-prepare-choose').attributes('disabled')).toBeDefined()
    expect((cardTestId(readonly, 'import-prepare-file').element as HTMLInputElement).disabled).toBe(true)
    expect((cardTestId(readonly, 'import-prepare-mode-EXCEL').element as HTMLInputElement).disabled).toBe(true)
    expect(fileCard(readonly, 'COUNTRY.xlsx').get('[data-testid="import-prepare-remove"]').attributes('disabled')).toBeDefined()
    expect(readonly.find('[data-testid="import-prepare-submit"]').exists()).toBe(false)
    expect(readonly.find('[data-testid="import-prepare-cancel"]').exists()).toBe(false)

    await fileCard(readonly, 'COUNTRY.xlsx').get('[data-testid="import-prepare-download"]').trigger('click')
    await flushPromises()
    expect(api.downloadUploadFile).toHaveBeenCalledWith('7', 'COUNTRY')
    expect(downloadBlob).toHaveBeenCalledWith(expect.any(Blob), 'COUNTRY.xlsx')
    readonly.unmount()
  })

  it('服务端已有 UPLOAD 仅展示不作为临时候选 → 选择本地临时文件提交 → 只读实例凭受理快照恢复文件与下载入口', async () => {
    api.getFiles.mockResolvedValue(uploadFiles(['COUNTRY']))
    api.uploadToFileStorage.mockResolvedValue('temp-country')
    const submitHandler = vi.fn(async (_submission: unknown) => undefined)
    const toolCallId = 'call-readonly-server-snapshot'
    const live = mountCard({ submitHandler, toolCallId })
    await flushPromises()

    expect(cardNames(live)).toEqual(['COUNTRY.xlsx'])
    expect(statusOf(fileCard(live, 'COUNTRY.xlsx'))).toBe('已上传')
    expect(cardTestId(live, 'import-prepare-submit').attributes('disabled')).toBeDefined()
    await pickFiles(live, [new File(['x'], 'COUNTRY.xlsx')])
    await clickSubmit(live)
    await flushPromises()
    expect(submitHandler).toHaveBeenCalledTimes(1)
    expect(api.uploadFile).not.toHaveBeenCalled()
    const candidate = submittedArgOf(submitHandler) as unknown as Record<string, unknown> & {
      files: Array<Record<string, unknown>>
    }
    expect(candidate).not.toHaveProperty('serverFiles')
    expect(candidate.files).toEqual([{
      uploadFileId: 'temp-country',
      fileName: 'COUNTRY.xlsx',
      size: 1,
      type: 'xlsx',
      coveredDefCodes: ['COUNTRY']
    }])
    expect(live.find('[data-testid="import-prepare-submit"]').exists()).toBe(false)
    live.unmount()

    const acceptedSnapshot = {
      mode: 'EXCEL',
      defCodes: ['COUNTRY'],
      files: [{
        uploadFileId: 'temp-country',
        fileName: 'COUNTRY.xlsx',
        size: 1,
        type: 'xlsx',
        coveredDefCodes: ['COUNTRY']
      }],
      serverFiles: [{
        defCode: 'COUNTRY',
        fileName: 'COUNTRY.xlsx',
        fileType: 'UPLOAD',
        storageKey: 'storage-COUNTRY'
      }]
    }
    api.getTask.mockClear()
    api.getFiles.mockClear()
    api.uploadFile.mockClear()
    api.downloadUploadFile.mockClear()
    downloadBlob.mockClear()
    const readonly = mountCard({
      readonly: true,
      toolCallId,
      submission: JSON.parse(JSON.stringify(acceptedSnapshot))
    })
    await flushPromises()

    expect(api.getTask).not.toHaveBeenCalled()
    expect(api.getFiles).not.toHaveBeenCalled()
    const readonlyRoot = cardTestId(readonly, 'import-prepare-readonly')
    expect(readonlyRoot.findAll('[data-testid="import-prepare-file-card"]')).toHaveLength(1)
    expect(cardNames(readonly)).toEqual(['COUNTRY.xlsx'])
    expect(statusOf(fileCard(readonly, 'COUNTRY.xlsx'))).toBe('已上传')
    expect(cardTestId(readonly, 'import-prepare-count').text()).toBe('1/1')
    expect(readonlyRoot.text()).not.toContain('尚未选择文件')
    expect(cardTestId(readonly, 'import-prepare-choose').attributes('disabled')).toBeDefined()
    expect((cardTestId(readonly, 'import-prepare-file').element as HTMLInputElement).disabled).toBe(true)
    expect((cardTestId(readonly, 'import-prepare-mode-EXCEL').element as HTMLInputElement).disabled).toBe(true)
    expect(fileCard(readonly, 'COUNTRY.xlsx').get('[data-testid="import-prepare-remove"]').attributes('disabled')).toBeDefined()
    expect(readonly.find('[data-testid="import-prepare-submit"]').exists()).toBe(false)
    expect(readonly.find('[data-testid="import-prepare-cancel"]').exists()).toBe(false)

    await fileCard(readonly, 'COUNTRY.xlsx').get('[data-testid="import-prepare-download"]').trigger('click')
    await flushPromises()
    expect(api.downloadUploadFile).toHaveBeenCalledWith('7', 'COUNTRY')
    expect(downloadBlob).toHaveBeenCalledWith(expect.any(Blob), 'COUNTRY.xlsx')
    readonly.unmount()
  })

  it('只读原因原文展示（用于已决失败/过期原因）', async () => {
    const wrapper = mountCard({ readonly: true, readOnlyReason: '会话已过期，请重新发起。', readOnlyReasonTone: 'neutral' })
    await flushPromises()

    const reason = cardTestId(wrapper, 'import-prepare-readonly-reason')
    expect(reason.text()).toContain('会话已过期，请重新发起。')
    expect(reason.classes().join(' ')).toContain('text-[#57606a]')
    wrapper.unmount()
  })

  it('ZIP 临时上传网络未知：保留本地文件为待上传，重试取得临时引用后可提交', async () => {
    api.getTask.mockResolvedValue(taskOf(['CURRENCY', 'COUNTRY']))
    api.uploadToFileStorage.mockRejectedValueOnce(new Error('network'))
    api.uploadToFileStorage.mockResolvedValueOnce('temp-zip')
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    await pickMode(wrapper, 'ZIP')
    await pickFiles(wrapper, [new File(['z'], 'bundle.zip')])
    await clickSubmit(wrapper)
    await flushPromises()
    await flushPromises()

    expect(submitHandler).not.toHaveBeenCalled()
    expect(fileCards(wrapper)).toHaveLength(1)
    expect(cardNames(wrapper)).toEqual(['bundle.zip'])
    expect(statusOf(fileCard(wrapper, 'bundle.zip'))).toBe('待上传')
    expect(fileErrorOf(fileCard(wrapper, 'bundle.zip'))).toBe('上传失败，请重试。')
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeUndefined()

    await clickSubmit(wrapper)
    await flushPromises()
    expect(api.uploadToFileStorage).toHaveBeenCalledTimes(2)
    expect(api.uploadFile).not.toHaveBeenCalled()
    expect(submitHandler).toHaveBeenCalledTimes(1)
    expect(submittedArgOf(submitHandler)).toMatchObject({
      mode: 'ZIP',
      defCodes: ['CURRENCY', 'COUNTRY'],
      files: [{
        uploadFileId: 'temp-zip',
        fileName: 'bundle.zip',
        type: 'zip',
        coveredDefCodes: ['CURRENCY', 'COUNTRY']
      }]
    })
    wrapper.unmount()
  })

  it('部分 ZIP 确认 400 后旧临时引用清理：可删除替换为完整 ZIP，新候选使用新 attempt 再次提交', async () => {
    const codes = ['A', 'B', 'C', 'D', 'E']
    api.getTask.mockResolvedValue(taskOf(codes))
    api.uploadToFileStorage.mockImplementation(async (file: File) => (
      file.name === 'partial.zip' ? 'temp-partial' : 'temp-complete'
    ))
    const submitHandler = vi.fn()
      .mockRejectedValueOnce(new ApiError('导入提交校验失败', 400, 'BAD_REQUEST',
        { message: 'ZIP 必须完整覆盖全部配置项' }))
      .mockResolvedValueOnce(undefined)
    const wrapper = mountCard({ submitHandler, defCodes: codes })
    await flushPromises()

    await pickMode(wrapper, 'ZIP')
    await pickFiles(wrapper, [new File(['p'], 'partial.zip')])
    await clickSubmit(wrapper)
    await flushPromises()
    expect(globalError(wrapper)).toBe('ZIP 必须完整覆盖全部配置项')
    expect(cardNames(wrapper)).toEqual(['partial.zip'])
    expect(statusOf(fileCard(wrapper, 'partial.zip'))).toBe('待上传')
    const first = submitHandler.mock.calls[0]?.[0] as {attempt: string; files: Array<Record<string, unknown>>}
    expect(first.files).toEqual([{
      uploadFileId: 'temp-partial',
      fileName: 'partial.zip',
      size: 1,
      type: 'zip',
      coveredDefCodes: codes
    }])
    expect(wrapper.find('[data-testid="import-prepare-submit"]').exists()).toBe(true)

    await fileCard(wrapper, 'partial.zip').get('[data-testid="import-prepare-remove"]').trigger('click')
    await flushPromises()
    expect(fileCards(wrapper)).toHaveLength(0)
    await pickFiles(wrapper, [new File(['c'], 'complete.zip')])
    await clickSubmit(wrapper)
    await flushPromises()

    expect(submitHandler).toHaveBeenCalledTimes(2)
    const second = submitHandler.mock.calls[1]?.[0] as {attempt: string; files: Array<Record<string, unknown>>}
    expect(second.attempt).not.toBe(first.attempt)
    expect(second.files).toEqual([{
      uploadFileId: 'temp-complete',
      fileName: 'complete.zip',
      size: 1,
      type: 'zip',
      coveredDefCodes: codes
    }])
    expect(api.uploadFile).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="import-prepare-submit"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('ZIP 提交候选：临时引用覆盖全部选择项，不携带 serverFiles', async () => {
    api.getTask.mockResolvedValue(taskOf(['CURRENCY', 'COUNTRY']))
    api.uploadToFileStorage.mockResolvedValueOnce('temp-zip-1')
    const submitHandler = vi.fn(async (_submission: unknown) => undefined)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    await pickMode(wrapper, 'ZIP')
    await pickFiles(wrapper, [new File(['z'], 'bundle.zip')])
    await clickSubmit(wrapper)
    await flushPromises()

    expect(submitHandler).toHaveBeenCalledTimes(1)
    const submission = submitHandler.mock.calls[0]?.[0] as Record<string, unknown> & {
      mode: string
      defCodes: string[]
      files: Array<Record<string, unknown>>
    }
    expect(submission.mode).toBe('ZIP')
    expect(submission.defCodes).toEqual(['CURRENCY', 'COUNTRY'])
    expect(submission.attempt).toEqual(expect.any(String))
    expect(submission).not.toHaveProperty('serverFiles')
    expect(submission.files).toEqual([{
      uploadFileId: 'temp-zip-1',
      fileName: 'bundle.zip',
      size: 1,
      type: 'zip',
      coveredDefCodes: ['CURRENCY', 'COUNTRY']
    }])
    wrapper.unmount()
  })

  it('选择/删除/模式切换/上传中/失败零草稿读写（不写 sessionStorage/localStorage，不调用正式落库上传）', async () => {
    const setItemSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => undefined)
    const removeSpy = vi.spyOn(Storage.prototype, 'removeItem').mockImplementation(() => undefined)
    const pending = deferred<string>()
    api.uploadToFileStorage.mockReturnValueOnce(pending.promise)
    const wrapper = mountCard({ submitHandler: vi.fn(async () => undefined) })
    await flushPromises()
    const file = new File(['x'], 'COUNTRY.xlsx')

    await pickFiles(wrapper, [file])
    await fileCard(wrapper, 'COUNTRY.xlsx').get('[data-testid="import-prepare-remove"]').trigger('click')
    await flushPromises()
    await pickMode(wrapper, 'ZIP')
    await pickMode(wrapper, 'EXCEL')
    await pickFiles(wrapper, [file])
    await clickSubmit(wrapper)
    expect(statusOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('上传中…')
    pending.reject(new Error('network'))
    await flushPromises()

    expect(api.uploadFile).not.toHaveBeenCalled()
    expect(setItemSpy).not.toHaveBeenCalled()
    expect(removeSpy).not.toHaveBeenCalled()
    const storedKeys = storageKeysOf(sessionStorage).concat(storageKeysOf(localStorage))
    expect(storedKeys.some((key) => /import|draft|prepare/i.test(key))).toBe(false)
    expect(Object.keys(api).sort()).toEqual([
      'downloadTemplates', 'downloadUploadFile', 'getFiles', 'getTask', 'listDefinitions',
      'uploadFile', 'uploadToFileStorage'
    ])
    wrapper.unmount()
    setItemSpy.mockRestore()
    removeSpy.mockRestore()
  })

  it('无结构化来源的 fileErrorContentUnreadable 文案键已移除', () => {
    expect(zhCN.ai.importPrepare).not.toHaveProperty('fileErrorContentUnreadable')
    expect(enUS.ai.importPrepare).not.toHaveProperty('fileErrorContentUnreadable')
  })
})

describe('ImportPrepareCard：server-only ZIP 权威组聚合与提交', () => {
  function rejectPrecheckExpected() {
    return vi.fn(async (_submission: unknown) => undefined)
  }

  it('旧服务端 ZIP 权威组仅展示且不占临时候选名额；本次提交仅用本地临时 ZIP 引用', async () => {
    api.getTask.mockResolvedValue(taskOf(['CURRENCY', 'COUNTRY']))
    api.getFiles.mockResolvedValue([
      serverRow('CURRENCY', 'CURRENCY.xlsx', 'upload-zip-1'),
      serverRow('COUNTRY', 'COUNTRY.xlsx', 'upload-zip-1')
    ])
    api.uploadToFileStorage.mockResolvedValue('temp-zip-new')
    const submitHandler = vi.fn(async (_submission: unknown) => undefined)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    await pickMode(wrapper, 'ZIP')
    expect(fileCards(wrapper)).toHaveLength(1)
    expect(cardNames(wrapper)).toEqual(['upload-zip-1'])
    expect(cardTestId(wrapper, 'import-prepare-count').text()).toBe('0/1')
    expect(cardTestId(wrapper, 'import-prepare-choose').attributes('disabled')).toBeUndefined()
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeDefined()

    await pickFiles(wrapper, [new File(['z'], 'bundle.zip')])
    await clickSubmit(wrapper)
    await flushPromises()

    expect(api.uploadFile).not.toHaveBeenCalled()
    expect(api.uploadToFileStorage).toHaveBeenCalledTimes(1)
    expect(submitHandler).toHaveBeenCalledTimes(1)
    const submission = submitHandler.mock.calls[0]?.[0] as Record<string, unknown> & {
      files: Array<Record<string, unknown>>
    }
    expect(submission).not.toHaveProperty('serverFiles')
    expect(submission).toMatchObject({
      mode: 'ZIP',
      defCodes: ['CURRENCY', 'COUNTRY'],
      attempt: expect.any(String),
      files: [{
        uploadFileId: 'temp-zip-new',
        fileName: 'bundle.zip',
        type: 'zip',
        coveredDefCodes: ['CURRENCY', 'COUNTRY']
      }]
    })
    expect(parseImportPrepareSubmission(submission)).toBeNull()
    wrapper.unmount()
  })

  it('组内 fileName 一致时展示名取该一致名，组身份仍为 uploadFileId；旧行不构成提交候选', async () => {
    api.getTask.mockResolvedValue(taskOf(['CURRENCY', 'COUNTRY']))
    api.getFiles.mockResolvedValue([
      serverRow('CURRENCY', 'bundle.xlsx', 'upload-zip-2'),
      serverRow('COUNTRY', 'bundle.xlsx', 'upload-zip-2')
    ])
    const submitHandler = rejectPrecheckExpected()
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    await pickMode(wrapper, 'ZIP')
    expect(fileCards(wrapper)).toHaveLength(1)
    expect(cardNames(wrapper)).toEqual(['bundle.xlsx'])
    expect(cardTestId(wrapper, 'import-prepare-count').text()).toBe('0/1')
    await clickSubmit(wrapper)
    await flushPromises()

    expect(submitHandler).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('混合 uploadFileId（多组各覆盖部分配置项）：按两组分别展示，旧服务端行不构成临时候选故禁止提交，不猜测', async () => {
    api.getTask.mockResolvedValue(taskOf(['CURRENCY', 'COUNTRY']))
    api.getFiles.mockResolvedValue([
      serverRow('CURRENCY', 'CURRENCY.xlsx', 'upload-zip-1'),
      serverRow('COUNTRY', 'COUNTRY.xlsx', 'upload-zip-2')
    ])
    const submitHandler = rejectPrecheckExpected()
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    await pickMode(wrapper, 'ZIP')
    expect(fileCards(wrapper)).toHaveLength(2)
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeDefined()
    await clickSubmit(wrapper)
    await flushPromises()
    expect(submitHandler).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('同源组覆盖不全（缺少配置项的 UPLOAD 行）：禁止提交', async () => {
    api.getTask.mockResolvedValue(taskOf(['CURRENCY', 'COUNTRY']))
    api.getFiles.mockResolvedValue([serverRow('CURRENCY', 'CURRENCY.xlsx', 'upload-zip-1')])
    const submitHandler = rejectPrecheckExpected()
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    await pickMode(wrapper, 'ZIP')
    expect(fileCards(wrapper)).toHaveLength(1)
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeDefined()
    await clickSubmit(wrapper)
    await flushPromises()
    expect(submitHandler).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('旧服务端行不满足临时候选；缺失项在单错误区列出，选择本地文件补齐后提交临时引用', async () => {
    api.getTask.mockResolvedValue(taskOf(['CURRENCY', 'COUNTRY']))
    api.getFiles.mockResolvedValue([serverRow('CURRENCY', 'CURRENCY.xlsx')])
    api.uploadToFileStorage.mockImplementation(async (file: File) => `temp-${file.name}`)
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeDefined()
    await pickFiles(wrapper, [new File(['c'], 'COUNTRY.xlsx')])
    await clickSubmit(wrapper)
    await flushPromises()
    expect(globalError(wrapper)).toContain('CURRENCY')
    expect(globalError(wrapper)).not.toContain('COUNTRY')
    expect(submitHandler).not.toHaveBeenCalled()

    await pickFiles(wrapper, [new File(['x'], 'CURRENCY.xlsx')])
    expect(globalError(wrapper)).toBe('')
    await clickSubmit(wrapper)
    await flushPromises()
    expect(submitHandler).toHaveBeenCalledTimes(1)
    expect(submittedArgOf(submitHandler)).toMatchObject({
      mode: 'EXCEL',
      defCodes: ['CURRENCY', 'COUNTRY'],
      files: [
        {uploadFileId: 'temp-COUNTRY.xlsx', coveredDefCodes: ['COUNTRY']},
        {uploadFileId: 'temp-CURRENCY.xlsx', coveredDefCodes: ['CURRENCY']}
      ]
    })
    wrapper.unmount()
  })

  it('多个缺失配置项全部列出，完整本地临时候选不显示缺失错误且可提交', async () => {
    api.getTask.mockResolvedValue(taskOf(['A', 'B', 'C']))
    api.getFiles.mockResolvedValue([serverRow('A', 'A.xlsx')])
    const incomplete = mountCard()
    await flushPromises()
    expect(globalError(incomplete)).toContain('A')
    expect(globalError(incomplete)).toContain('B')
    expect(globalError(incomplete)).toContain('C')
    incomplete.unmount()

    api.getTask.mockResolvedValue(taskOf(['CURRENCY', 'COUNTRY']))
    api.getFiles.mockResolvedValue([])
    const complete = mountCard()
    await flushPromises()
    await pickFiles(complete, [new File(['a'], 'CURRENCY.xlsx'), new File(['b'], 'COUNTRY.xlsx')])
    expect(complete.find('[data-testid="import-prepare-error"]').exists()).toBe(false)
    expect(cardTestId(complete, 'import-prepare-submit').attributes('disabled')).toBeUndefined()
    complete.unmount()
  })

  it('更高优先级的加载错误不被缺失配置项原因覆盖', async () => {
    api.getTask.mockRejectedValue(new Error('load failed'))
    api.getFiles.mockResolvedValue([])
    const wrapper = mountCard()
    await flushPromises()

    expect(globalError(wrapper)).toContain('读取失败')
    expect(globalError(wrapper)).not.toContain('COUNTRY')
    wrapper.unmount()
  })

  it('旧服务端行不补足缺失项：需选择全部本地临时文件，载荷仅含临时引用、不含 serverFiles', async () => {
    api.getTask.mockResolvedValue(taskOf(['CURRENCY', 'COUNTRY']))
    api.getFiles.mockResolvedValue([serverRow('CURRENCY', 'CURRENCY.xlsx')])
    api.uploadToFileStorage.mockImplementation(async (file: File) => `temp-${file.name}`)
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeDefined()
    await pickFiles(wrapper, [new File(['x'], 'COUNTRY.xlsx')])
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeUndefined()

    await clickSubmit(wrapper)
    await flushPromises()
    expect(submitHandler).not.toHaveBeenCalled()
    expect(globalError(wrapper)).toContain('CURRENCY')

    await pickFiles(wrapper, [new File(['y'], 'CURRENCY.xlsx')])
    await clickSubmit(wrapper)
    await flushPromises()
    expect(submitHandler).toHaveBeenCalledTimes(1)
    const candidate = submittedArgOf(submitHandler)
    expect(candidate).not.toHaveProperty('serverFiles')
    expect(candidate).toMatchObject({
      mode: 'EXCEL',
      defCodes: ['CURRENCY', 'COUNTRY'],
      files: [
        {uploadFileId: 'temp-COUNTRY.xlsx', coveredDefCodes: ['COUNTRY']},
        {uploadFileId: 'temp-CURRENCY.xlsx', coveredDefCodes: ['CURRENCY']}
      ]
    })
    wrapper.unmount()
  })

  it('临时上传返回空 fileId：失败关闭，不构造候选且不调用 submitHandler', async () => {
    api.getTask.mockResolvedValue(taskOf(['COUNTRY']))
    api.getFiles.mockResolvedValue([])
    api.uploadToFileStorage.mockResolvedValue('')
    const submitHandler = rejectPrecheckExpected()
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    await pickFiles(wrapper, [new File(['x'], 'COUNTRY.xlsx')])
    await clickSubmit(wrapper)
    await flushPromises()
    expect(submitHandler).not.toHaveBeenCalled()
    expect(globalError(wrapper)).toBe('上传失败，请重试。')
    expect(statusOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('待上传')
    wrapper.unmount()
  })
})

describe('ImportPrepareCard：提交后果提示行', () => {
  it('可编辑卡在底部操作按钮上方显示一行中文后果提示', async () => {
    const wrapper = mountCard()
    await flushPromises()

    const hint = cardTestId(wrapper, 'import-prepare-action-hint')
    expect(hint.text().trim()).toBe('提交后将启动预检作业。')
    expect(hint.classes()).toEqual(expect.arrayContaining(['text-[#57606a]']))
    const submit = cardTestId(wrapper, 'import-prepare-submit')
    expect((hint.element.compareDocumentPosition(submit.element) & Node.DOCUMENT_POSITION_FOLLOWING) !== 0).toBe(true)
    wrapper.unmount()
  })

  it('英文界面显示精确英文后果提示', async () => {
    applyLocale('en-US')
    const wrapper = mountCard()
    await flushPromises()

    expect(cardTestId(wrapper, 'import-prepare-action-hint').text().trim())
      .toBe('A precheck job will start after submission.')
    wrapper.unmount()
  })

  it('只读卡不显示后果提示', async () => {
    const wrapper = mountCard({ readonly: true })
    await flushPromises()

    expect(wrapper.find('[data-testid="import-prepare-action-hint"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('提交成功后转只读，后果提示不再显示', async () => {
    const uploaded: TaskFile[] = []
    api.getFiles.mockImplementation(async () => [...uploaded])
    const file = new File(['x'], 'COUNTRY.xlsx')
    api.uploadFile.mockImplementation(async () => {
      uploaded.push(serverRow('COUNTRY', 'COUNTRY.xlsx'))
      return successResult(file)
    })
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()
    expect(cardTestId(wrapper, 'import-prepare-action-hint').text().trim()).toBe('提交后将启动预检作业。')

    await pickFiles(wrapper, [file])
    await clickSubmit(wrapper)
    await flushPromises()
    await flushPromises()

    expect(submitHandler).toHaveBeenCalledTimes(1)
    expect(wrapper.find('[data-testid="import-prepare-submit"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="import-prepare-action-hint"]').exists()).toBe(false)
    wrapper.unmount()
  })
})

describe('ImportPrepareCard：上传/对账窗口缺失提示抑制', () => {
  function observeMissingAlerts(wrapper: ReturnType<typeof mountCard>) {
    const seen: string[] = []
    const observer = new MutationObserver((records) => {
      for (const record of records) {
        for (const node of Array.from(record.addedNodes)) {
          if (!(node instanceof Element)) {
            continue
          }
          const candidates = node.matches('[data-testid="import-prepare-error"]')
            ? [node]
            : Array.from(node.querySelectorAll('[data-testid="import-prepare-error"]'))
          for (const candidate of candidates) {
            const text = candidate.textContent?.trim() ?? ''
            if (text.includes('尚未上传文件')) {
              seen.push(text)
            }
          }
        }
      }
    })
    observer.observe(wrapper.element, { childList: true, subtree: true })
    return {
      seen,
      stop: () => observer.disconnect()
    }
  }

  it('多配置临时上传中不误报缺失，全部上传后按临时引用提交', async () => {
    api.getTask.mockResolvedValue(taskOf(['CURRENCY', 'COUNTRY']))
    api.getFiles.mockResolvedValue([])
    const uploadPending = deferred<string>()
    api.uploadToFileStorage.mockReturnValueOnce(uploadPending.promise)
    api.uploadToFileStorage.mockResolvedValue('temp-country')
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler })
    let observed: ReturnType<typeof observeMissingAlerts> | null = null
    try {
      await flushPromises()

      await pickFiles(wrapper, [new File(['a'], 'CURRENCY.xlsx'), new File(['b'], 'COUNTRY.xlsx')])
      observed = observeMissingAlerts(wrapper)

      await clickSubmit(wrapper)
      expect(statusOf(fileCard(wrapper, 'CURRENCY.xlsx'))).toBe('上传中…')
      expect(wrapper.find('[data-testid="import-prepare-error"]').exists()).toBe(false)
      expect(wrapper.text()).not.toContain('以下配置项尚未上传文件')
      expect(observed?.seen ?? []).toEqual([])
      expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeDefined()
      expect(submitHandler).not.toHaveBeenCalled()

      uploadPending.resolve('temp-currency')
      await flushPromises()
      await flushPromises()

      expect(submitHandler).toHaveBeenCalledTimes(1)
      expect(submittedArgOf(submitHandler)).toMatchObject({
        files: [
          {uploadFileId: 'temp-currency', coveredDefCodes: ['CURRENCY']},
          {uploadFileId: 'temp-country', coveredDefCodes: ['COUNTRY']}
        ]
      })
      expect(observed?.seen ?? []).toEqual([])
    } finally {
      observed?.stop()
      wrapper.unmount()
    }
  })

  it('真实临时上传 400 失败：上传中不显示伪缺失，失败后保留真实上传错误与文件错误', async () => {
    api.getTask.mockResolvedValue(taskOf(['CURRENCY', 'COUNTRY']))
    const uploadPending = deferred<never>()
    api.getFiles.mockResolvedValue([])
    api.uploadToFileStorage.mockReturnValueOnce(uploadPending.promise)
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler })
    try {
      await flushPromises()

      await pickFiles(wrapper, [new File(['x'], 'COUNTRY.xlsx')])
      await clickSubmit(wrapper)
      expect(statusOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('上传中…')
      expect(wrapper.find('[data-testid="import-prepare-error"]').exists()).toBe(false)

      uploadPending.reject(new ApiError('请求参数不合法', 400, 'BAD_REQUEST', { message: '请求参数不合法' }))
      await flushPromises()
      await flushPromises()

      expect(submitHandler).not.toHaveBeenCalled()
      expect(globalError(wrapper)).toBe('请求参数不合法')
      expect(globalError(wrapper)).not.toContain('尚未上传文件')
      expect(fileErrorOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('请求参数不合法')
      expect(statusOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('待上传')
      expect(wrapper.text()).not.toContain('以下配置项尚未上传文件')
    } finally {
      wrapper.unmount()
    }
  })

  it('既有本地校验对照：多文件含非法文件时保持原错误且不发起上传', async () => {
    api.getTask.mockResolvedValue(taskOf(['CURRENCY', 'COUNTRY']))
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler })
    try {
      await flushPromises()

      await pickFiles(wrapper, [new File(['a'], 'COUNTRY.xlsx'), new File(['b'], 'bad.csv')])

      expect(globalError(wrapper)).toBe('存在不能上传的文件，请处理后再提交。')
      expect(fileErrorOf(fileCard(wrapper, 'bad.csv'))).toBe('文件类型不支持。')
      expect(fileErrorOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('')
      expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeDefined()
      await clickSubmit(wrapper)
      expect(api.uploadFile).not.toHaveBeenCalled()
      expect(submitHandler).not.toHaveBeenCalled()
    } finally {
      wrapper.unmount()
    }
  })
})

describe('Task 4 · 只读导入准备卡不展示自由文本最终事实', () => {
  it('只读实例不展示 finalFactMessage 自由文本；结构化字段保留且组件无该 prop', async () => {
    const wrapper = mountCard({
      readonly: true,
      finalFactMessage: '预检作业 #20002 已启动（任务 #7）'
    })
    await flushPromises()

    expect(wrapper.findAll('[data-testid="import-prepare-final-fact"]')).toHaveLength(0)
    expect(wrapper.text()).not.toContain('预检作业 #20002 已启动（任务 #7）')
    expect(wrapper.props()).not.toHaveProperty('finalFactMessage')
    expect(wrapper.find('[data-testid="import-prepare-readonly"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="import-prepare-defs"]').exists()).toBe(true)
    expect((wrapper.get('[data-testid="import-prepare-mode-EXCEL"]').element as HTMLInputElement).checked).toBe(true)
    wrapper.unmount()
  })
})

describe('ImportPrepareCard：业务阻塞与整卡锁定', () => {
  it('businessWriteBlocked：整卡操作（含取消）禁用，点击零请求/零事件/无本地清理；解除后取消真实执行', async () => {
    api.getTask.mockResolvedValue(taskOf(['CURRENCY', 'COUNTRY']))
    api.getFiles.mockResolvedValue([serverRow('CURRENCY', 'CURRENCY.xlsx')])
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()
    await pickFiles(wrapper, [new File(['x'], 'COUNTRY.xlsx')])
    expect(cardTestId(wrapper, 'import-prepare-cancel').attributes('disabled')).toBeUndefined()

    api.downloadTemplates.mockClear()
    api.downloadUploadFile.mockClear()
    downloadBlob.mockClear()
    api.uploadFile.mockClear()
    api.uploadToFileStorage.mockClear()
    await wrapper.setProps({ businessWriteBlocked: true })
    await flushPromises()

    expect(cardTestId(wrapper, 'import-prepare-cancel').attributes('disabled')).toBeDefined()
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeDefined()
    expect(cardTestId(wrapper, 'import-prepare-template').attributes('disabled')).toBeDefined()
    expect(cardTestId(wrapper, 'import-prepare-choose').attributes('disabled')).toBeDefined()
    expect(cardTestId(wrapper, 'import-prepare-mode-EXCEL').attributes('disabled')).toBeDefined()
    expect(fileCard(wrapper, 'COUNTRY.xlsx').get('[data-testid="import-prepare-remove"]').attributes('disabled')).toBeDefined()
    const downloadLink = fileCard(wrapper, 'CURRENCY.xlsx').get('[data-testid="import-prepare-download"]')
    expect(downloadLink.attributes('disabled')).toBeDefined()

    await cardTestId(wrapper, 'import-prepare-cancel').trigger('click')
    await cardTestId(wrapper, 'import-prepare-template').trigger('click')
    await downloadLink.trigger('click')
    await cardTestId(wrapper, 'import-prepare-submit').trigger('click')
    await cardTestId(wrapper, 'import-prepare-mode-ZIP').trigger('change')
    await pickFiles(wrapper, [new File(['y'], 'EXTRA.xlsx')])
    await flushPromises()

    expect(wrapper.emitted('cancel')).toBeUndefined()
    expect(api.downloadTemplates).not.toHaveBeenCalled()
    expect(api.downloadUploadFile).not.toHaveBeenCalled()
    expect(downloadBlob).not.toHaveBeenCalled()
    expect(api.uploadToFileStorage).not.toHaveBeenCalled()
    expect(api.uploadFile).not.toHaveBeenCalled()
    expect(submitHandler).not.toHaveBeenCalled()
    expect(cardNames(wrapper)).toEqual(['COUNTRY.xlsx', 'CURRENCY.xlsx'])
    expect(statusOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('待上传')
    expect(cardTestId(wrapper, 'import-prepare-count').text()).toBe('1/2')
    expect((cardTestId(wrapper, 'import-prepare-mode-EXCEL').element as HTMLInputElement).checked).toBe(true)

    await wrapper.setProps({ businessWriteBlocked: false })
    await flushPromises()
    expect(cardTestId(wrapper, 'import-prepare-cancel').attributes('disabled')).toBeUndefined()
    await cardTestId(wrapper, 'import-prepare-cancel').trigger('click')
    await flushPromises()
    expect(wrapper.emitted('cancel')).toHaveLength(1)
    expect(api.uploadFile).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('提交中整卡操作禁用且取消不可用；提交完成转只读', async () => {
    api.getFiles.mockResolvedValue([])
    api.uploadToFileStorage.mockResolvedValue('temp-country')
    const pendingSubmit = deferred<void>()
    const submitHandler = vi.fn(async () => pendingSubmit.promise)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    await pickFiles(wrapper, [new File(['x'], 'COUNTRY.xlsx')])
    await clickSubmit(wrapper)
    await flushPromises()
    expect(submitHandler).toHaveBeenCalledTimes(1)
    expect(cardTestId(wrapper, 'import-prepare-cancel').attributes('disabled')).toBeDefined()
    expect(cardTestId(wrapper, 'import-prepare-template').attributes('disabled')).toBeDefined()
    expect(cardTestId(wrapper, 'import-prepare-choose').attributes('disabled')).toBeDefined()
    expect(cardTestId(wrapper, 'import-prepare-mode-EXCEL').attributes('disabled')).toBeDefined()
    expect(fileCard(wrapper, 'COUNTRY.xlsx').get('[data-testid="import-prepare-download"]').attributes('disabled')).toBeDefined()

    api.downloadTemplates.mockClear()
    api.downloadUploadFile.mockClear()
    await cardTestId(wrapper, 'import-prepare-cancel').trigger('click')
    await cardTestId(wrapper, 'import-prepare-template').trigger('click')
    await fileCard(wrapper, 'COUNTRY.xlsx').get('[data-testid="import-prepare-download"]').trigger('click')
    await flushPromises()
    expect(wrapper.emitted('cancel')).toBeUndefined()
    expect(api.downloadTemplates).not.toHaveBeenCalled()
    expect(api.downloadUploadFile).not.toHaveBeenCalled()

    pendingSubmit.resolve()
    await flushPromises()
    await flushPromises()
    expect(wrapper.find('[data-testid="import-prepare-submit"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="import-prepare-cancel"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('临时上传进行中整卡锁定：取消禁用且点击零事件，完成后按临时引用继续提交', async () => {
    const file = new File(['x'], 'COUNTRY.xlsx')
    const pendingUpload = deferred<string>()
    api.uploadToFileStorage.mockReturnValueOnce(pendingUpload.promise)
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    await pickFiles(wrapper, [file])
    await clickSubmit(wrapper)
    await flushPromises()
    expect(statusOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('上传中…')
    expect(cardTestId(wrapper, 'import-prepare-cancel').attributes('disabled')).toBeDefined()
    expect(cardTestId(wrapper, 'import-prepare-template').attributes('disabled')).toBeDefined()
    await cardTestId(wrapper, 'import-prepare-cancel').trigger('click')
    await flushPromises()
    expect(wrapper.emitted('cancel')).toBeUndefined()

    pendingUpload.resolve('temp-country')
    await flushPromises()
    await flushPromises()
    expect(submitHandler).toHaveBeenCalledTimes(1)
    wrapper.unmount()
  })
})

describe('Task 2 · 导入卡临时引用替换重试与本地草稿', () => {
  it('部分 ZIP 失败可保留重试并删除替换：只上传临时 fileId，替换生成新 attempt、重试保持 attempt', async () => {
    const codes = ['A', 'B', 'C', 'D', 'E']
    api.getTask.mockResolvedValue(taskOf(codes))
    api.getFiles.mockResolvedValue([])
    api.uploadToFileStorage.mockImplementation(async (file: File) => (
      file.name === 'partial.zip' ? 'temp-partial' : 'temp-complete'
    ))
    const submitHandler = vi.fn()
      .mockRejectedValueOnce(new ApiError('ZIP coverage incomplete', 400, 'BAD_REQUEST',
        {message: 'ZIP 覆盖不完整'}))
      .mockRejectedValueOnce(new ApiError('ZIP coverage incomplete', 400, 'BAD_REQUEST',
        {message: 'ZIP 覆盖不完整'}))
      .mockResolvedValueOnce(undefined)
    const wrapper = mountCard({submitHandler, defCodes: codes})
    await flushPromises()

    await pickMode(wrapper, 'ZIP')
    await pickFiles(wrapper, [new File(['p'], 'partial.zip')])
    await clickSubmit(wrapper)
    await flushPromises()

    expect(api.uploadFile).not.toHaveBeenCalled()
    expect(api.uploadToFileStorage).toHaveBeenCalledTimes(1)
    expect(submitHandler).toHaveBeenCalledTimes(1)
    const first = submitHandler.mock.calls[0]?.[0] as Record<string, unknown> & {
      files: Array<Record<string, unknown>>
    }
    expect(first.mode).toBe('ZIP')
    expect(first.defCodes).toEqual(codes)
    expect(first.attempt).toMatch(/^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$/)
    expect(first).not.toHaveProperty('serverFiles')
    expect(first.files).toEqual([{
      uploadFileId: 'temp-partial',
      fileName: 'partial.zip',
      size: 1,
      type: 'zip',
      coveredDefCodes: codes
    }])
    expect(wrapper.find('[data-testid="import-prepare-readonly"]').exists()).toBe(false)
    expect(globalError(wrapper)).toBe('ZIP 覆盖不完整')
    expect(statusOf(fileCard(wrapper, 'partial.zip'))).toBe('待上传')

    await clickSubmit(wrapper)
    await flushPromises()
    const second = submitHandler.mock.calls[1]?.[0] as {attempt: string}
    expect(submitHandler).toHaveBeenCalledTimes(2)
    expect(api.uploadToFileStorage).toHaveBeenCalledTimes(2)
    expect(second.attempt).toBe(first.attempt)

    await fileCard(wrapper, 'partial.zip').get('[data-testid="import-prepare-remove"]').trigger('click')
    await flushPromises()
    expect(fileCards(wrapper)).toHaveLength(0)
    await pickFiles(wrapper, [new File(['c'], 'complete.zip')])
    await clickSubmit(wrapper)
    await flushPromises()

    expect(api.uploadToFileStorage).toHaveBeenCalledTimes(3)
    const third = submitHandler.mock.calls[2]?.[0] as Record<string, unknown> & {
      attempt: string
      files: Array<Record<string, unknown>>
    }
    expect(third.attempt).not.toBe(first.attempt)
    expect(third).not.toHaveProperty('serverFiles')
    expect(third.files).toEqual([{
      uploadFileId: 'temp-complete',
      fileName: 'complete.zip',
      size: 1,
      type: 'zip',
      coveredDefCodes: codes
    }])
    expect(wrapper.find('[data-testid="import-prepare-submit"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('旧服务端 ZIP 行不占名额：仍可选择并提交仅含临时引用的完整 ZIP 候选', async () => {
    const codes = ['A', 'B', 'C', 'D', 'E']
    api.getTask.mockResolvedValue(taskOf(codes))
    api.getFiles.mockResolvedValue(codes.map((code) => serverRow(code, `${code}.xlsx`, 'old-upload')))
    api.uploadToFileStorage.mockResolvedValue('temp-full')
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({submitHandler, defCodes: codes})
    await flushPromises()

    await pickMode(wrapper, 'ZIP')
    expect(cardTestId(wrapper, 'import-prepare-choose').attributes('disabled')).toBeUndefined()
    await pickFiles(wrapper, [new File(['z'], 'full.zip')])
    await clickSubmit(wrapper)
    await flushPromises()

    expect(api.uploadFile).not.toHaveBeenCalled()
    expect(api.uploadToFileStorage).toHaveBeenCalledTimes(1)
    expect(submitHandler).toHaveBeenCalledTimes(1)
    const candidate = submittedArgOf(submitHandler) as unknown as Record<string, unknown> & {
      files: Array<Record<string, unknown>>
    }
    expect(candidate).not.toHaveProperty('serverFiles')
    expect(candidate.files).toEqual([{
      uploadFileId: 'temp-full',
      fileName: 'full.zip',
      size: 1,
      type: 'zip',
      coveredDefCodes: codes
    }])
    expect(candidate.attempt).toEqual(expect.any(String))
    wrapper.unmount()
  })

  it('Excel 多文件仍以多文件临时引用提交，不回退单文件或正式落库上传', async () => {
    api.getTask.mockResolvedValue(taskOf(['CURRENCY', 'COUNTRY']))
    api.getFiles.mockResolvedValue([])
    api.uploadToFileStorage.mockImplementation(async (file: File) => (
      file.name === 'CURRENCY.xlsx' ? 'temp-currency' : 'temp-country'
    ))
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({submitHandler, defCodes: ['CURRENCY', 'COUNTRY']})
    await flushPromises()

    await pickFiles(wrapper, [new File(['c'], 'CURRENCY.xlsx'), new File(['x'], 'COUNTRY.xlsx')])
    await clickSubmit(wrapper)
    await flushPromises()

    expect(api.uploadFile).not.toHaveBeenCalled()
    expect(api.uploadToFileStorage).toHaveBeenCalledTimes(2)
    expect(submitHandler).toHaveBeenCalledTimes(1)
    const candidate = submittedArgOf(submitHandler) as unknown as Record<string, unknown> & {
      files: Array<Record<string, unknown>>
    }
    expect(candidate.mode).toBe('EXCEL')
    expect(candidate.defCodes).toEqual(['CURRENCY', 'COUNTRY'])
    expect(candidate).not.toHaveProperty('serverFiles')
    expect(candidate.files).toEqual([
      {
        uploadFileId: 'temp-currency',
        fileName: 'CURRENCY.xlsx',
        size: 1,
        type: 'xlsx',
        coveredDefCodes: ['CURRENCY']
      },
      {
        uploadFileId: 'temp-country',
        fileName: 'COUNTRY.xlsx',
        size: 1,
        type: 'xlsx',
        coveredDefCodes: ['COUNTRY']
      }
    ])
    wrapper.unmount()
  })

  it('取消清理本地未提交草稿与临时引用；转只读且无权威快照时不显示为已提交值', async () => {
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({submitHandler})
    await flushPromises()
    await pickFiles(wrapper, [new File(['x'], 'COUNTRY.xlsx')])
    await cardTestId(wrapper, 'import-prepare-cancel').trigger('click')
    await flushPromises()

    expect(wrapper.emitted('cancel')).toHaveLength(1)
    expect(fileCards(wrapper)).toHaveLength(0)
    expect(api.uploadFile).not.toHaveBeenCalled()
    expect(api.uploadToFileStorage).not.toHaveBeenCalled()
    wrapper.unmount()

    const rejected = mountCard({submitHandler})
    await flushPromises()
    await pickFiles(rejected, [new File(['x'], 'COUNTRY.xlsx')])
    await rejected.setProps({readonly: true})
    await flushPromises()
    expect(fileCards(rejected)).toHaveLength(0)
    expect(cardTestId(rejected, 'import-prepare-readonly').text()).not.toContain('COUNTRY.xlsx')
    rejected.unmount()
  })
})

describe('Task 2 清理 · Excel 即时 invalidRequirements 与候选覆盖一致性', () => {
  function candidateFile(name: string, coveredDefCodes: unknown, uploadFileId = 'temp-1', type = 'xlsx') {
    return {uploadFileId, fileName: name, size: 1, type, coveredDefCodes}
  }

  function candidateOf(mode: 'EXCEL' | 'ZIP', defCodes: string[], files: unknown[]) {
    return {attempt: 'attempt-1', mode, defCodes, files}
  }

  it('parseImportPrepareCandidate 校验 coveredDefCodes 覆盖与去重：非法候选一律拒绝', () => {
    expect(parseImportPrepareCandidate(candidateOf('EXCEL', ['A', 'B'], [
      candidateFile('A.xlsx', ['A'], 't1'), candidateFile('B.xlsx', ['B'], 't2')
    ]))).not.toBeNull()
    expect(parseImportPrepareCandidate(candidateOf('ZIP', ['A', 'B'], [
      candidateFile('all.zip', ['A', 'B'], 't1', 'zip')
    ]))).not.toBeNull()

    expect(parseImportPrepareCandidate(candidateOf('EXCEL', ['A', 'B'], [
      candidateFile('A.xlsx', ['A'], 't1'), candidateFile('A2.xlsx', ['A'], 't2')
    ]))).toBeNull()
    expect(parseImportPrepareCandidate(candidateOf('EXCEL', ['A', 'B'], [
      candidateFile('A.xlsx', ['A', 'B'], 't1'), candidateFile('B.xlsx', ['B'], 't2')
    ]))).toBeNull()
    expect(parseImportPrepareCandidate(candidateOf('EXCEL', ['A', 'B'], [
      candidateFile('A.xlsx', ['A'], 't1'), candidateFile('B.xlsx', [], 't2')
    ]))).toBeNull()
    expect(parseImportPrepareCandidate(candidateOf('ZIP', ['A', 'B'], [
      candidateFile('all.zip', ['A'], 't1', 'zip')
    ]))).toBeNull()
    expect(parseImportPrepareCandidate(candidateOf('ZIP', ['A', 'B'], [
      candidateFile('all.zip', ['A', 'A'], 't1', 'zip')
    ]))).toBeNull()
    expect(parseImportPrepareCandidate(candidateOf('ZIP', ['A', 'B'], [
      candidateFile('all.zip', ['A', 'B', 'C'], 't1', 'zip')
    ]))).toBeNull()
  })

  it('Excel 文件名不匹配配置编码：即时 invalidRequirements 并禁用提交，不上传不提交', async () => {
    api.getTask.mockResolvedValue(taskOf(['CURRENCY', 'COUNTRY']))
    api.getFiles.mockResolvedValue([])
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({submitHandler})
    await flushPromises()

    await pickFiles(wrapper, [new File(['x'], 'CURRENCY.xlsx'), new File(['x'], 'WRONG.xlsx')])
    await flushPromises()

    expect(fileErrorOf(fileCard(wrapper, 'WRONG.xlsx'))).toBe('文件不符合上传要求。')
    expect(fileErrorOf(fileCard(wrapper, 'CURRENCY.xlsx'))).toBe('')
    expect(globalError(wrapper)).toBe('存在不能上传的文件，请处理后再提交。')
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeDefined()
    await clickSubmit(wrapper)
    await flushPromises()
    expect(api.uploadToFileStorage).not.toHaveBeenCalled()
    expect(submitHandler).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('Excel 重复覆盖同一配置编码：即时 invalidRequirements，不因数量就绪放行提交', async () => {
    api.getTask.mockResolvedValue(taskOf(['CURRENCY', 'COUNTRY']))
    api.getFiles.mockResolvedValue([])
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({submitHandler})
    await flushPromises()

    await pickFiles(wrapper, [new File(['a'], 'CURRENCY.xlsx'), new File(['b'], 'CURRENCY_币种.xlsx')])
    await flushPromises()

    expect(cardTestId(wrapper, 'import-prepare-count').text()).toBe('2/2')
    expect(fileErrorOf(fileCard(wrapper, 'CURRENCY.xlsx'))).toBe('文件不符合上传要求。')
    expect(fileErrorOf(fileCard(wrapper, 'CURRENCY_币种.xlsx'))).toBe('文件不符合上传要求。')
    expect(globalError(wrapper)).toBe('存在不能上传的文件，请处理后再提交。')
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeDefined()
    await clickSubmit(wrapper)
    await flushPromises()
    expect(api.uploadToFileStorage).not.toHaveBeenCalled()
    expect(submitHandler).not.toHaveBeenCalled()
    wrapper.unmount()
  })
})

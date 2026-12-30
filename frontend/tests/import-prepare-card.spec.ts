/**
 * `ImportPrepareCard.vue`：宿主待决 `start_precheck` 的专用上传准备卡。
 *
 * 锁住：选择只暂存本地、提交才按选择顺序上传并 getFiles 对账、全部满足才走唯一 submitHandler；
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
import { parseImportPrepareSubmission } from '@/utils/import-prepare-submission'
import { applyLocale } from '@/locales'
import zhCN from '@/locales/zh-CN.json'
import enUS from '@/locales/en-US.json'
import type { Task, TaskFile } from '@/types/task'

const api = vi.hoisted(() => ({
  getTask: vi.fn(),
  getFiles: vi.fn(),
  uploadFile: vi.fn(),
  downloadTemplates: vi.fn(),
  downloadUploadFile: vi.fn(),
  listDefinitions: vi.fn()
}))
const downloadBlob = vi.hoisted(() => vi.fn())
const message = vi.hoisted(() => ({ warning: vi.fn() }))

vi.mock('@/api/tasks', () => ({ tasksApi: api }))
vi.mock('@/api/definitions', () => ({ definitionsApi: api }))
vi.mock('@/utils/excel', () => ({
  downloadBlob,
  xlsxFileName: (defCode: string, defName?: string | null) => defName ? `${defCode}_${defName}.xlsx` : `${defCode}.xlsx`
}))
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

    await pickFiles(wrapper, [new File(['1'], 'older-selection.xlsx')])
    await pickFiles(wrapper, [new File(['2'], 'newer-selection.xlsx')])

    expect(cardNames(wrapper)).toEqual(['newer-selection.xlsx', 'older-selection.xlsx'])
    wrapper.unmount()
  })

  it('单次选择超过剩余上限：按顺序保留前 N 个，不形成卡内错误，仅本次弹一次数量提示', async () => {
    api.getTask.mockResolvedValue(taskOf(['CURRENCY', 'COUNTRY']))
    const wrapper = mountCard()
    await flushPromises()

    await pickFiles(wrapper, [
      new File(['1'], 'first.xlsx'),
      new File(['2'], 'second.xlsx'),
      new File(['3'], 'third.xlsx')
    ])

    expect(cardNames(wrapper)).toEqual(['second.xlsx', 'first.xlsx'])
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
    await pickFiles(wrapper, [new File(['1'], 'local-a.xlsx'), new File(['2'], 'local-b.xlsx')])

    await pickMode(wrapper, 'ZIP')

    expect(cardNames(wrapper)).toEqual(['local-b.xlsx', 'local-a.xlsx'])
    expect(cardTestId(wrapper, 'import-prepare-count').text()).toBe('2/1')
    expect(globalError(wrapper)).toBe('文件数量超出上限。')
    expect(message.warning).not.toHaveBeenCalled()
    expect(cardTestId(wrapper, 'import-prepare-choose').attributes('disabled')).toBeDefined()
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeDefined()
    expect(fileErrorOf(fileCard(wrapper, 'local-a.xlsx'))).toBe('文件与当前上传方式不匹配，请删除后重新选择。')

    await pickMode(wrapper, 'EXCEL')

    expect(globalError(wrapper)).toBe('')
    expect(fileErrorOf(fileCard(wrapper, 'local-a.xlsx'))).toBe('')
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

    const tooLong = new File(['x'], `${'a'.repeat(251)}.xlsx`)
    await pickFiles(wrapper, [tooLong])
    expect(fileErrorOf(fileCard(wrapper, tooLong.name))).toBe('文件不符合上传要求。')
    expect(globalError(wrapper)).toBe('存在不能上传的文件，请处理后再提交。')
    await fileCard(wrapper, tooLong.name).get('[data-testid="import-prepare-remove"]').trigger('click')
    await flushPromises()

    const validLong = new File(['x'], `${'a'.repeat(250)}.xlsx`)
    await pickFiles(wrapper, [validLong])
    expect(fileErrorOf(fileCard(wrapper, validLong.name))).toBe('')
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeUndefined()
    await fileCard(wrapper, validLong.name).get('[data-testid="import-prepare-remove"]').trigger('click')
    await flushPromises()

    await pickFiles(wrapper, [new File(['same'], 'duplicate-file.xlsx'), new File(['same'], 'duplicate-file.xlsx')])
    for (const card of fileCards(wrapper)) {
      expect(fileErrorOf(card)).toBe('文件不符合上传要求。')
    }
    expect(globalError(wrapper)).toBe('存在不能上传的文件，请处理后再提交。')
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeDefined()
    wrapper.unmount()
  })
})

describe('ImportPrepareCard：提交上传、对账与唯一提交出口', () => {
  it('提交才上传：上传中锁定并显示“上传中…”，成功后 getFiles 对账并调用 submitHandler', async () => {
    const uploaded: TaskFile[] = []
    const pending = deferred<{ matchedFiles: Array<{ defCode: string; fileName: string }>; unmatchedFiles: string[]; count: number }>()
    api.getFiles.mockImplementation(async () => [...uploaded])
    api.uploadFile.mockReturnValueOnce(pending.promise)
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()
    expect(api.getFiles).toHaveBeenCalledTimes(1)

    const file = new File(['x'], 'COUNTRY.xlsx')
    await pickFiles(wrapper, [file])
    expect(api.uploadFile).not.toHaveBeenCalled()

    await clickSubmit(wrapper)

    expect(api.uploadFile).toHaveBeenCalledTimes(1)
    expect(api.uploadFile).toHaveBeenCalledWith('7', file, ['COUNTRY'], {},
      expect.objectContaining({ onFileId: expect.any(Function) }))
    expect(api.getFiles).toHaveBeenCalledTimes(1)
    expect(submitHandler).not.toHaveBeenCalled()
    expect(statusOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('上传中…')
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeDefined()
    expect(cardTestId(wrapper, 'import-prepare-choose').attributes('disabled')).toBeDefined()
    expect(fileCard(wrapper, 'COUNTRY.xlsx').get('[data-testid="import-prepare-remove"]').attributes('disabled')).toBeDefined()
    expect(cardTestId(wrapper, 'import-prepare-cancel').attributes('disabled')).toBeDefined()

    uploaded.push(serverRow('COUNTRY', 'COUNTRY.xlsx'))
    pending.resolve(successResult(file))
    await flushPromises()
    await flushPromises()

    expect(api.getFiles.mock.calls.length).toBeGreaterThanOrEqual(2)
    expect(submitHandler).toHaveBeenCalledTimes(1)
    expect(wrapper.emitted('confirmed')).toBeUndefined()
    expect(statusOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('已上传')
    expect(wrapper.find('[data-testid="import-prepare-submit"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="import-prepare-cancel"]').exists()).toBe(false)
    expect(fileCard(wrapper, 'COUNTRY.xlsx').find('[data-testid="import-prepare-download"]').exists()).toBe(true)
    wrapper.unmount()
  })

  it('多文件按选择顺序上传（即使展示为后选在前），对账齐全后才提交', async () => {
    api.getTask.mockResolvedValue(taskOf(['CURRENCY', 'COUNTRY']))
    const uploaded: TaskFile[] = []
    api.uploadFile.mockImplementation(async (_taskId: string, file: File) => {
      const result = successResult(file)
      const matched = result.matchedFiles[0]
      uploaded.push(serverRow(matched!.defCode, file.name))
      return result
    })
    api.getFiles.mockImplementation(async () => [...uploaded])
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    await pickFiles(wrapper, [new File(['a'], 'CURRENCY.xlsx'), new File(['b'], 'COUNTRY.xlsx')])
    await clickSubmit(wrapper)

    expect((api.uploadFile.mock.calls.map((call) => (call[1] as File).name))).toEqual(['CURRENCY.xlsx', 'COUNTRY.xlsx'])
    expect(submitHandler).toHaveBeenCalledTimes(1)
    expect(statusOf(fileCard(wrapper, 'CURRENCY.xlsx'))).toBe('已上传')
    expect(statusOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('已上传')
    wrapper.unmount()
  })

  it('部分失败保留成功文件：失败文件回待上传并展示原因，不调用 submitHandler；重试仅上传失败项', async () => {
    api.getTask.mockResolvedValue(taskOf(['CURRENCY', 'COUNTRY']))
    const uploaded: TaskFile[] = []
    let failCountry = true
    api.uploadFile.mockImplementation(async (_taskId: string, file: File) => {
      if (file.name === 'COUNTRY.xlsx' && failCountry) {
        throw new ApiError('文件不合法', 400, 'BAD_REQUEST', null)
      }
      const result = successResult(file)
      const matched = result.matchedFiles[0]
      uploaded.push(serverRow(matched!.defCode, file.name))
      return result
    })
    api.getFiles.mockImplementation(async () => [...uploaded])
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    await pickFiles(wrapper, [new File(['a'], 'CURRENCY.xlsx'), new File(['b'], 'COUNTRY.xlsx')])
    await clickSubmit(wrapper)

    expect(api.uploadFile).toHaveBeenCalledTimes(2)
    expect(api.getFiles.mock.calls.length).toBeGreaterThanOrEqual(2)
    expect(submitHandler).not.toHaveBeenCalled()
    expect(statusOf(fileCard(wrapper, 'CURRENCY.xlsx'))).toBe('已上传')
    expect(statusOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('待上传')
    expect(fileErrorOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('上传失败，请重试。')
    expect(globalError(wrapper)).toBe('上传失败，请重试。')
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeUndefined()

    failCountry = false
    await clickSubmit(wrapper)
    await flushPromises()

    expect(api.uploadFile).toHaveBeenCalledTimes(3)
    expect((api.uploadFile.mock.calls[2]?.[1] as File).name).toBe('COUNTRY.xlsx')
    expect(submitHandler).toHaveBeenCalledTimes(1)
    expect(statusOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('已上传')
    wrapper.unmount()
  })

  it('网络错误保持结果未知：展示上传失败文案且不提交，重试成功后可提交', async () => {
    const uploaded: TaskFile[] = []
    api.uploadFile.mockRejectedValueOnce(new Error('network'))
    api.getFiles.mockImplementation(async () => [...uploaded])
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

    api.uploadFile.mockImplementation(async () => {
      uploaded.push(serverRow('COUNTRY', file.name))
      return successResult(file)
    })
    await clickSubmit(wrapper)
    await flushPromises()

    expect(submitHandler).toHaveBeenCalledTimes(1)
    expect(statusOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('已上传')
    expect(globalError(wrapper)).toBe('')
    wrapper.unmount()
  })

  it('单配置 UNKNOWN 且服务端已接收：对账收口为已上传、无重复卡与超限，重试提交成功', async () => {
    const uploaded: TaskFile[] = []
    const file = new File(['x'], 'COUNTRY.xlsx')
    api.uploadFile.mockRejectedValueOnce(new Error('network'))
    api.getFiles
      .mockResolvedValueOnce([])
      .mockImplementationOnce(async () => {
        uploaded.push(serverRow('COUNTRY', 'COUNTRY.xlsx'))
        return [...uploaded]
      })
      .mockImplementation(async () => [...uploaded])
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    await pickFiles(wrapper, [file])
    await clickSubmit(wrapper)
    await flushPromises()
    await flushPromises()

    expect(submitHandler).not.toHaveBeenCalled()
    expect(fileCards(wrapper)).toHaveLength(1)
    expect(cardNames(wrapper)).toEqual(['COUNTRY.xlsx'])
    expect(statusOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('已上传')
    expect(cardTestId(wrapper, 'import-prepare-count').text()).toBe('1/1')
    expect(globalError(wrapper)).toBe('')
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeUndefined()

    await clickSubmit(wrapper)
    await flushPromises()

    expect(api.uploadFile).toHaveBeenCalledTimes(1)
    expect(submitHandler).toHaveBeenCalledTimes(1)
    expect(wrapper.find('[data-testid="import-prepare-submit"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('多配置 UNKNOWN 部分已被服务端接收：仅收口已接收项，真正未知项保持错误并可重试提交', async () => {
    api.getTask.mockResolvedValue(taskOf(['CURRENCY', 'COUNTRY']))
    const uploaded: TaskFile[] = []
    let uploadAttempts = 0
    api.uploadFile.mockImplementation(async (_taskId: string, file: File) => {
      uploadAttempts += 1
      if (uploadAttempts <= 2) {
        if (file.name === 'COUNTRY.xlsx') {
          uploaded.push(serverRow('COUNTRY', 'COUNTRY.xlsx'))
        }
        throw new Error('network')
      }
      const result = successResult(file)
      const matched = result.matchedFiles[0]
      uploaded.push(serverRow(matched!.defCode, file.name))
      return result
    })
    api.getFiles
      .mockResolvedValueOnce([])
      .mockImplementation(async () => [...uploaded])
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    await pickFiles(wrapper, [new File(['a'], 'CURRENCY.xlsx'), new File(['b'], 'COUNTRY.xlsx')])
    await clickSubmit(wrapper)
    await flushPromises()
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

    await clickSubmit(wrapper)
    await flushPromises()

    expect(api.uploadFile).toHaveBeenCalledTimes(3)
    expect((api.uploadFile.mock.calls[2]?.[1] as File).name).toBe('CURRENCY.xlsx')
    expect(submitHandler).toHaveBeenCalledTimes(1)
    expect(statusOf(fileCard(wrapper, 'CURRENCY.xlsx'))).toBe('已上传')
    expect(globalError(wrapper)).toBe('')
    wrapper.unmount()
  })

  it('后端返回未匹配文件：文件卡要求错误 + 全局本地不合规错误，即使 getFiles 齐全也不提交', async () => {
    const uploaded: TaskFile[] = []
    api.uploadFile.mockResolvedValueOnce({
      matchedFiles: [{ defCode: 'COUNTRY', fileName: 'COUNTRY.xlsx' }],
      unmatchedFiles: ['ghost.xlsx'],
      count: 1
    })
    api.getFiles.mockImplementation(async () => [...uploaded])
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    await pickFiles(wrapper, [new File(['x'], 'COUNTRY.xlsx')])
    uploaded.push(serverRow('COUNTRY', 'COUNTRY.xlsx'))
    await clickSubmit(wrapper)

    expect(submitHandler).not.toHaveBeenCalled()
    expect(fileErrorOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('文件不符合上传要求。')
    expect(globalError(wrapper)).toBe('存在不能上传的文件，请处理后再提交。')
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeDefined()
    wrapper.unmount()
  })

  it('后端 409 冲突（如多文件匹配同一配置）：映射为文件不符合上传要求与全局本地不合规，不提交', async () => {
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()
    api.uploadFile.mockRejectedValueOnce(new ApiError('Multiple files match the same configuration code: COUNTRY', 409, 'BAD_REQUEST', null))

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
      api.uploadFile.mockRejectedValueOnce(new ApiError('上传失败', 400, 'BAD_REQUEST', item.body))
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
      api.uploadFile.mockRejectedValueOnce(new ApiError('上传失败', 400, 'BAD_REQUEST', body))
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

  it('后端 409 上传冲突有具体原因：全局错误条与文件卡同时展示后端原因，无详情保持原通用兜底', async () => {
    api.uploadFile.mockRejectedValueOnce(new ApiError(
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

  it('上传后 getFiles 对账失败：保持结果未知并禁止提交', async () => {
    const file = new File(['x'], 'COUNTRY.xlsx')
    api.uploadFile.mockResolvedValueOnce(successResult(file))
    api.getFiles
      .mockResolvedValueOnce([])
      .mockRejectedValueOnce(new Error('读取失败'))
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    await pickFiles(wrapper, [file])
    await clickSubmit(wrapper)
    await flushPromises()

    expect(submitHandler).not.toHaveBeenCalled()
    expect(globalError(wrapper)).toContain('已上传文件结果未知')
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeDefined()
    expect(wrapper.text()).not.toContain('全部配置项均已上传文件')
    wrapper.unmount()
  })

  it('上传后 getFiles 对账进行中：显示核对中并禁用提交，结果仍缺项时不提交', async () => {
    const file = new File(['x'], 'COUNTRY.xlsx')
    const pendingFiles = deferred<TaskFile[]>()
    api.uploadFile.mockResolvedValueOnce(successResult(file))
    api.getFiles
      .mockResolvedValueOnce([])
      .mockReturnValueOnce(pendingFiles.promise)
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    await pickFiles(wrapper, [file])
    await clickSubmit(wrapper)
    await flushPromises()

    expect(wrapper.find('[data-testid="import-prepare-reconciling"]').exists()).toBe(true)
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeDefined()
    expect(submitHandler).not.toHaveBeenCalled()

    pendingFiles.resolve([])
    await flushPromises()
    expect(wrapper.find('[data-testid="import-prepare-reconciling"]').exists()).toBe(false)
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeDefined()
    expect(submitHandler).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('服务端已有已上传文件：显示已上传卡与下载入口，可直接提交且不重复上传', async () => {
    api.getFiles.mockResolvedValue(uploadFiles(['COUNTRY']))
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    expect(cardNames(wrapper)).toEqual(['COUNTRY.xlsx'])
    expect(statusOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('已上传')
    expect(cardTestId(wrapper, 'import-prepare-count').text()).toBe('1/1')
    expect(cardTestId(wrapper, 'import-prepare-choose').attributes('disabled')).toBeDefined()
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeUndefined()

    await fileCard(wrapper, 'COUNTRY.xlsx').get('[data-testid="import-prepare-download"]').trigger('click')
    await flushPromises()
    expect(api.downloadUploadFile).toHaveBeenCalledWith('7', 'COUNTRY')
    expect(downloadBlob).toHaveBeenCalledWith(expect.any(Blob), 'COUNTRY.xlsx')

    await clickSubmit(wrapper)
    await flushPromises()

    expect(api.uploadFile).not.toHaveBeenCalled()
    expect(submitHandler).toHaveBeenCalledTimes(1)
    wrapper.unmount()
  })

  it('预检提交失败：展示“预检启动失败，请重试。”，文件保留并可重试', async () => {
    const uploaded: TaskFile[] = []
    const file = new File(['x'], 'COUNTRY.xlsx')
    api.uploadFile.mockImplementation(async () => {
      uploaded.push(serverRow('COUNTRY', file.name))
      return successResult(file)
    })
    api.getFiles.mockImplementation(async () => [...uploaded])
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
    expect(wrapper.find('[data-testid="import-prepare-submit"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('预检提交失败：全局错误条优先展示后端具体原因，文件卡不重复文件错误', async () => {
    const uploaded: TaskFile[] = []
    const file = new File(['x'], 'COUNTRY.xlsx')
    api.uploadFile.mockImplementation(async () => {
      uploaded.push(serverRow('COUNTRY', file.name))
      return successResult(file)
    })
    api.getFiles.mockImplementation(async () => [...uploaded])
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
    const uploaded: TaskFile[] = []
    const pending = deferred<{ matchedFiles: Array<{ defCode: string; fileName: string }>; unmatchedFiles: string[]; count: number }>()
    const file = new File(['x'], 'COUNTRY.xlsx')
    api.getFiles.mockImplementation(async () => [...uploaded])
    api.uploadFile.mockReturnValueOnce(pending.promise)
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

    expect(api.getFiles).toHaveBeenCalledTimes(1)
    expect(submitHandler).not.toHaveBeenCalled()
    expect(wrapper.emitted('cancel')).toBeUndefined()
    expect(statusOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('待上传')
    expect(fileErrorOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('上传失败，请重试。')
    expect(cardTestId(wrapper, 'import-prepare-cancel').attributes('disabled')).toBeUndefined()
    wrapper.unmount()
  })

  it('上传在途转为只读/停止：立即收口不再显示上传中，迟到中断不发起对账也不提交', async () => {
    const uploaded: TaskFile[] = []
    const pending = deferred<{ matchedFiles: Array<{ defCode: string; fileName: string }>; unmatchedFiles: string[]; count: number }>()
    const file = new File(['x'], 'COUNTRY.xlsx')
    api.getFiles.mockImplementation(async () => [...uploaded])
    api.uploadFile.mockReturnValueOnce(pending.promise)
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    await pickFiles(wrapper, [file])
    await clickSubmit(wrapper)
    expect(statusOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('上传中…')
    api.getFiles.mockClear()

    await wrapper.setProps({ readonly: true })
    await flushPromises()
    expect(statusOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('待上传')
    expect(fileErrorOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('上传失败，请重试。')

    pending.reject(new Error('late upload abort'))
    await flushPromises()
    await flushPromises()

    expect(api.getFiles).not.toHaveBeenCalled()
    expect(submitHandler).not.toHaveBeenCalled()
    expect(statusOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('待上传')
    wrapper.unmount()
  })

  it('上传在途转为只读后迟到成功响应：按服务端上传结果收口为已上传，不永久上传中', async () => {
    const uploaded: TaskFile[] = []
    const pending = deferred<{ fileId?: string; matchedFiles: Array<{ defCode: string; fileName: string }>; unmatchedFiles: string[]; count: number }>()
    const file = new File(['x'], 'COUNTRY.xlsx')
    api.getFiles.mockImplementation(async () => [...uploaded])
    api.uploadFile.mockReturnValueOnce(pending.promise)
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    await pickFiles(wrapper, [file])
    await clickSubmit(wrapper)
    await wrapper.setProps({ readonly: true })
    await flushPromises()
    expect(statusOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('待上传')
    api.getFiles.mockClear()

    pending.resolve(successResult(file))
    await flushPromises()
    await flushPromises()

    expect(api.getFiles).not.toHaveBeenCalled()
    expect(submitHandler).not.toHaveBeenCalled()
    expect(statusOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('已上传')
    expect(fileErrorOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('')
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
    expect(cardTestId(wrapper, 'import-prepare-count').text()).toBe('1/1')
    expect(cardTestId(wrapper, 'import-prepare-cancel').attributes('disabled')).toBeUndefined()
    await pickMode(wrapper, 'ZIP')
    expect((cardTestId(wrapper, 'import-prepare-mode-ZIP').element as HTMLInputElement).checked).toBe(true)
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeUndefined()

    api.getFiles.mockResolvedValue(uploadFiles(['COUNTRY']))
    await clickSubmit(wrapper)
    await flushPromises()
    expect(api.uploadFile).not.toHaveBeenCalled()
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
    expect(cardTestId(wrapper, 'import-prepare-count').text()).toBe('1/1')
    expect(template.attributes('disabled')).toBeUndefined()
    await template.trigger('click')
    await flushPromises()
    expect(api.downloadTemplates).toHaveBeenCalledWith('7', ['COUNTRY'])
    expect(cardTestId(wrapper, 'import-prepare-template').text()).toContain('正在下载…')

    pendingTemplate.resolve(new Blob(['tpl']))
    await flushPromises()
    expect(downloadBlob).toHaveBeenCalledWith(expect.any(Blob), 'COUNTRY.xlsx')
    expect(cardTestId(wrapper, 'import-prepare-template').text()).toContain('下载')
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeUndefined()

    api.getFiles.mockResolvedValue(uploadFiles(['COUNTRY']))
    await clickSubmit(wrapper)
    await flushPromises()
    expect(api.uploadFile).not.toHaveBeenCalled()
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

  it('上传在途切到 B：迟到回包仍收口原卡并提交（workspace 不再作废在途操作）', async () => {
    const pending = deferred<{
      fileId?: string
      matchedFiles: Array<{ defCode: string; fileName: string }>
      unmatchedFiles: string[]
      count: number
    }>()
    api.uploadFile.mockReturnValueOnce(pending.promise)
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler, defCodes: ['COUNTRY'] })
    await flushPromises()

    await pickFiles(wrapper, [new File(['x'], 'COUNTRY.xlsx')])
    await clickSubmit(wrapper)
    api.getFiles.mockResolvedValue(uploadFiles(['COUNTRY']))
    api.getFiles.mockClear()

    useWorkspaceStore().enterPage({ pageId: 'import', page: 'import', taskType: 'IMPORT', step: 'UPLOAD', taskId: '99' })
    await flushPromises()
    pending.resolve({
      fileId: 'upload-COUNTRY',
      matchedFiles: [{ defCode: 'COUNTRY', fileName: 'COUNTRY.xlsx' }],
      unmatchedFiles: [],
      count: 1
    })
    await flushPromises()
    await flushPromises()

    expect(api.getFiles).toHaveBeenCalledWith('7')
    expect(submitHandler).toHaveBeenCalledTimes(1)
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
      expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeUndefined()
      wrapper.unmount()
    }
  })

  it('上传在途卸载组件 ⇒ 迟到回包不写状态、不发起对账', async () => {
    const pending = deferred<{ matchedFiles: Array<{ defCode: string; fileName: string }>; unmatchedFiles: string[]; count: number }>()
    api.uploadFile.mockReturnValueOnce(pending.promise)
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    await pickFiles(wrapper, [new File(['x'], 'COUNTRY.xlsx')])
    await clickSubmit(wrapper)
    api.getFiles.mockClear()
    wrapper.unmount()
    pending.resolve({
      matchedFiles: [{ defCode: 'COUNTRY', fileName: 'COUNTRY.xlsx' }],
      unmatchedFiles: ['late.xlsx'],
      count: 1
    })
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

  it('提交仅上传白名单候选、零存储写入；只读卡凭提交值恢复文件与下载入口（不请求任务/文件）', async () => {
    const uploaded: TaskFile[] = []
    const file = new File(['x'], 'COUNTRY.xlsx')
    api.uploadFile.mockImplementation(async () => {
      uploaded.push(serverRow('COUNTRY', file.name))
      return successResult(file)
    })
    api.getFiles.mockImplementation(async () => [...uploaded])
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
    const submission = submitHandler.mock.calls[0]?.[0] as {
      mode: string
      defCodes: string[]
      files: Array<Record<string, unknown>>
      serverFiles: Array<Record<string, unknown>>
    }
    expect(submission.mode).toBe('EXCEL')
    expect(submission.defCodes).toEqual(['COUNTRY'])
    expect(submission.files).toEqual([{
      uploadFileId: 'upload-COUNTRY',
      fileName: 'COUNTRY.xlsx',
      size: 1,
      type: 'xlsx',
      coveredDefCodes: ['COUNTRY']
    }])
    expect(submission.serverFiles).toEqual([{
      defCode: 'COUNTRY',
      fileName: 'COUNTRY.xlsx',
      fileType: 'UPLOAD',
      storageKey: 'storage-COUNTRY'
    }])
    expect(storageWrites).toEqual([])
    const storedKeys = storageKeysOf(sessionStorage).concat(storageKeysOf(localStorage))
    expect(storedKeys.some((key) => /import|draft|prepare|call-readonly-snapshot/i.test(key))).toBe(false)
    expect(live.find('[data-testid="import-prepare-submit"]').exists()).toBe(false)
    expect(live.find('[data-testid="import-prepare-cancel"]').exists()).toBe(false)
    live.unmount()
    setItemSpy.mockRestore()

    api.getTask.mockClear()
    api.getFiles.mockClear()
    api.downloadUploadFile.mockClear()
    downloadBlob.mockClear()
    const readonly = mountCard({
      readonly: true,
      toolCallId,
      submission: JSON.parse(JSON.stringify(submission))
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

  it('服务端已有 UPLOAD → 直接提交候选来自权威行 → 只读实例凭提交值恢复文件显示与下载入口', async () => {
    api.getFiles.mockResolvedValue(uploadFiles(['COUNTRY']))
    const submitHandler = vi.fn(async (_submission: unknown) => undefined)
    const toolCallId = 'call-readonly-server-snapshot'
    const live = mountCard({ submitHandler, toolCallId })
    await flushPromises()

    expect(cardNames(live)).toEqual(['COUNTRY.xlsx'])
    expect(statusOf(fileCard(live, 'COUNTRY.xlsx'))).toBe('已上传')
    await clickSubmit(live)
    await flushPromises()
    expect(submitHandler).toHaveBeenCalledTimes(1)
    expect(api.uploadFile).not.toHaveBeenCalled()
    const submission = submitHandler.mock.calls[0]?.[0] as {
      files: Array<Record<string, unknown>>
      serverFiles: Array<Record<string, unknown>>
    }
    expect(submission.files).toEqual([{
      uploadFileId: 'upload-COUNTRY',
      fileName: 'COUNTRY.xlsx',
      type: 'xlsx',
      coveredDefCodes: ['COUNTRY']
    }])
    expect(submission.serverFiles).toEqual([{
      defCode: 'COUNTRY',
      fileName: 'COUNTRY.xlsx',
      fileType: 'UPLOAD',
      storageKey: 'storage-COUNTRY'
    }])
    expect(live.find('[data-testid="import-prepare-submit"]').exists()).toBe(false)
    live.unmount()

    api.getTask.mockClear()
    api.getFiles.mockClear()
    api.uploadFile.mockClear()
    api.downloadUploadFile.mockClear()
    downloadBlob.mockClear()
    const readonly = mountCard({
      readonly: true,
      toolCallId,
      submission: JSON.parse(JSON.stringify(submission))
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

  it('同页 UNKNOWN ZIP：仅按来源 uploadFileId 权威组收口，不猜剩余项', async () => {
    api.getTask.mockResolvedValue(taskOf(['CURRENCY', 'COUNTRY']))
    const zipRow = (defCode: string, uploadId = 'upload-zip-1') => serverRow(defCode, `${defCode}.xlsx`, uploadId)
    api.uploadFile.mockImplementationOnce(async (
      _taskId: string,
      _file: File,
      _codes: readonly string[],
      _config: unknown,
      hooks?: { onFileId?: (fileId: string) => void }
    ) => {
      hooks?.onFileId?.('upload-zip-1')
      throw new Error('network')
    })
    api.getFiles.mockResolvedValueOnce([]).mockImplementation(async () => [
      zipRow('CURRENCY'),
      zipRow('COUNTRY')
    ])
    const wrapper = mountCard({ submitHandler: vi.fn(async () => undefined) })
    await flushPromises()

    await pickMode(wrapper, 'ZIP')
    await pickFiles(wrapper, [new File(['z'], 'bundle.zip')])
    await clickSubmit(wrapper)
    await flushPromises()
    await flushPromises()

    expect(fileCards(wrapper)).toHaveLength(1)
    expect(cardNames(wrapper)).toEqual(['bundle.zip'])
    expect(statusOf(fileCard(wrapper, 'bundle.zip'))).toBe('已上传')
    expect(cardTestId(wrapper, 'import-prepare-count').text()).toBe('1/1')
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeUndefined()

    // 服务端仅有别的上传（uploadFileId 不同）时不得把剩余行猜成这份 ZIP 的覆盖项
    api.getFiles.mockResolvedValueOnce([]).mockImplementation(async () => [
      zipRow('CURRENCY', 'upload-zip-8'),
      zipRow('COUNTRY', 'upload-zip-8')
    ])
    const other = mountCard({ submitHandler: vi.fn(async () => undefined) })
    await flushPromises()
    api.uploadFile.mockImplementationOnce(async (
      _taskId: string,
      _file: File,
      _codes: readonly string[],
      _config: unknown,
      hooks?: { onFileId?: (fileId: string) => void }
    ) => {
      hooks?.onFileId?.('upload-zip-9')
      throw new Error('network')
    })
    await pickMode(other, 'ZIP')
    await pickFiles(other, [new File(['z'], 'bundle.zip')])
    await clickSubmit(other)
    await flushPromises()
    await flushPromises()
    expect(statusOf(fileCard(other, 'bundle.zip'))).toBe('待上传')
    expect(fileErrorOf(fileCard(other, 'bundle.zip'))).toBe('上传失败，请重试。')
    expect(cardNames(other)).toEqual(expect.arrayContaining(['upload-zip-8', 'bundle.zip']))
    wrapper.unmount()
    other.unmount()
  })

  it('确认失败保留本地文件与错误详情、保持可编辑，可重试提交（不重复上传）', async () => {
    const uploaded: TaskFile[] = []
    const file = new File(['x'], 'COUNTRY.xlsx')
    api.uploadFile.mockImplementation(async () => {
      uploaded.push(serverRow('COUNTRY', file.name))
      return successResult(file)
    })
    api.getFiles.mockImplementation(async () => [...uploaded])
    const submitHandler = vi.fn()
      .mockRejectedValueOnce(new ApiError('导入提交与权威上传记录不一致', 400, 'BAD_REQUEST',
        { message: '导入提交与权威上传记录不一致' }))
      .mockResolvedValueOnce(undefined)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    await pickFiles(wrapper, [file])
    await clickSubmit(wrapper)
    await flushPromises()

    expect(globalError(wrapper)).toBe('导入提交与权威上传记录不一致')
    expect(cardNames(wrapper)).toEqual(['COUNTRY.xlsx'])
    expect(statusOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('已上传')
    expect(wrapper.find('[data-testid="import-prepare-submit"]').exists()).toBe(true)
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeUndefined()
    expect(cardTestId(wrapper, 'import-prepare-remove').attributes('disabled')).toBeUndefined()

    await clickSubmit(wrapper)
    await flushPromises()

    expect(submitHandler).toHaveBeenCalledTimes(2)
    expect(api.uploadFile).toHaveBeenCalledTimes(1)
    expect(wrapper.find('[data-testid="import-prepare-submit"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('ZIP 提交候选：单一来源文件覆盖全部选择项，serverFiles 来自权威 UPLOAD 行', async () => {
    api.getTask.mockResolvedValue(taskOf(['CURRENCY', 'COUNTRY']))
    const zipRows: TaskFile[] = [
      serverRow('CURRENCY', 'CURRENCY.xlsx', 'upload-zip-1'),
      serverRow('COUNTRY', 'COUNTRY.xlsx', 'upload-zip-1')
    ]
    api.getFiles.mockResolvedValueOnce([]).mockImplementation(async () => [...zipRows])
    api.uploadFile.mockResolvedValueOnce({
      fileId: 'upload-zip-1',
      matchedFiles: [
        { defCode: 'CURRENCY', fileName: 'CURRENCY.xlsx' },
        { defCode: 'COUNTRY', fileName: 'COUNTRY.xlsx' }
      ],
      unmatchedFiles: [],
      count: 2
    })
    const submitHandler = vi.fn(async (_submission: unknown) => undefined)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    await pickMode(wrapper, 'ZIP')
    await pickFiles(wrapper, [new File(['z'], 'bundle.zip')])
    await clickSubmit(wrapper)
    await flushPromises()

    expect(submitHandler).toHaveBeenCalledTimes(1)
    const submission = submitHandler.mock.calls[0]?.[0] as {
      mode: string
      defCodes: string[]
      files: Array<Record<string, unknown>>
      serverFiles: Array<Record<string, unknown>>
    }
    expect(submission.mode).toBe('ZIP')
    expect(submission.defCodes).toEqual(['CURRENCY', 'COUNTRY'])
    expect(submission.files).toEqual([{
      uploadFileId: 'upload-zip-1',
      fileName: 'bundle.zip',
      size: 1,
      type: 'zip',
      coveredDefCodes: ['CURRENCY', 'COUNTRY']
    }])
    expect(submission.serverFiles).toEqual([
      { defCode: 'CURRENCY', fileName: 'CURRENCY.xlsx', fileType: 'UPLOAD', storageKey: 'storage-CURRENCY' },
      { defCode: 'COUNTRY', fileName: 'COUNTRY.xlsx', fileType: 'UPLOAD', storageKey: 'storage-COUNTRY' }
    ])
    wrapper.unmount()
  })

  it('选择/删除/模式切换/上传中/失败零草稿读写（不写 sessionStorage/localStorage，不新增 API）', async () => {
    const setItemSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => undefined)
    const removeSpy = vi.spyOn(Storage.prototype, 'removeItem').mockImplementation(() => undefined)
    const pending = deferred<{ matchedFiles: Array<{ defCode: string; fileName: string }>; unmatchedFiles: string[]; count: number }>()
    api.uploadFile.mockReturnValueOnce(pending.promise)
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
    pending.resolve({ matchedFiles: [], unmatchedFiles: [file.name], count: 0 })
    await flushPromises()

    expect(setItemSpy).not.toHaveBeenCalled()
    expect(removeSpy).not.toHaveBeenCalled()
    const storedKeys = storageKeysOf(sessionStorage).concat(storageKeysOf(localStorage))
    expect(storedKeys.some((key) => /import|draft|prepare/i.test(key))).toBe(false)
    expect(Object.keys(api).sort()).toEqual([
      'downloadTemplates', 'downloadUploadFile', 'getFiles', 'getTask', 'listDefinitions', 'uploadFile'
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

  it('同一 uploadFileId 的多条 UPLOAD 行聚合为一个 ZIP 候选：covered 并集、展示取组身份、再次解析一致', async () => {
    api.getTask.mockResolvedValue(taskOf(['CURRENCY', 'COUNTRY']))
    api.getFiles.mockResolvedValue([
      serverRow('CURRENCY', 'CURRENCY.xlsx', 'upload-zip-1'),
      serverRow('COUNTRY', 'COUNTRY.xlsx', 'upload-zip-1')
    ])
    const submitHandler = rejectPrecheckExpected()
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    await pickMode(wrapper, 'ZIP')
    expect(fileCards(wrapper)).toHaveLength(1)
    expect(cardNames(wrapper)).toEqual(['upload-zip-1'])
    expect(cardTestId(wrapper, 'import-prepare-count').text()).toBe('1/1')
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeUndefined()

    await clickSubmit(wrapper)
    await flushPromises()

    expect(api.uploadFile).not.toHaveBeenCalled()
    expect(submitHandler).toHaveBeenCalledTimes(1)
    const submission = submitHandler.mock.calls[0]?.[0]
    expect(submission).toEqual({
      mode: 'ZIP',
      defCodes: ['CURRENCY', 'COUNTRY'],
      files: [{
        uploadFileId: 'upload-zip-1',
        fileName: 'upload-zip-1',
        type: 'zip',
        coveredDefCodes: ['CURRENCY', 'COUNTRY']
      }],
      serverFiles: [
        { defCode: 'CURRENCY', fileName: 'CURRENCY.xlsx', fileType: 'UPLOAD', storageKey: 'storage-CURRENCY' },
        { defCode: 'COUNTRY', fileName: 'COUNTRY.xlsx', fileType: 'UPLOAD', storageKey: 'storage-COUNTRY' }
      ]
    })
    expect(parseImportPrepareSubmission(submission)).toEqual(submission)
    wrapper.unmount()
  })

  it('组内 fileName 一致时展示名取该一致名，组身份仍为 uploadFileId', async () => {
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
    await clickSubmit(wrapper)
    await flushPromises()

    expect(submitHandler).toHaveBeenCalledTimes(1)
    const submission = submitHandler.mock.calls[0]?.[0] as { files: Array<Record<string, unknown>> }
    expect(submission.files).toEqual([{
      uploadFileId: 'upload-zip-2',
      fileName: 'bundle.xlsx',
      type: 'zip',
      coveredDefCodes: ['CURRENCY', 'COUNTRY']
    }])
    wrapper.unmount()
  })

  it('混合 uploadFileId（多组各覆盖部分配置项）：按两组分别展示并因超过 ZIP 上限禁止提交，不猜测', async () => {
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

  it('缺失配置项导致禁止提交时在单错误区列出具体缺失编码', async () => {
    api.getTask.mockResolvedValue(taskOf(['CURRENCY', 'COUNTRY']))
    api.getFiles.mockResolvedValue([serverRow('CURRENCY', 'CURRENCY.xlsx')])
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    expect(globalError(wrapper)).toContain('COUNTRY')
    expect(globalError(wrapper)).not.toContain('CURRENCY')
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeDefined()
    await clickSubmit(wrapper)
    await flushPromises()
    expect(submitHandler).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('多个缺失配置项全部列出，完整上传不显示缺失错误且仍可提交', async () => {
    api.getTask.mockResolvedValue(taskOf(['A', 'B', 'C']))
    api.getFiles.mockResolvedValue([serverRow('A', 'A.xlsx')])
    const incomplete = mountCard()
    await flushPromises()
    expect(globalError(incomplete)).toContain('B')
    expect(globalError(incomplete)).toContain('C')
    expect(globalError(incomplete)).not.toContain('A')
    incomplete.unmount()

    api.getTask.mockResolvedValue(taskOf(['CURRENCY', 'COUNTRY']))
    api.getFiles.mockResolvedValue(uploadFiles(['CURRENCY', 'COUNTRY']))
    const complete = mountCard()
    await flushPromises()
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

  it('缺失配置项在存在待上传文件（retryable）时保持既有允许提交路径与载荷不变', async () => {
    const uploaded: TaskFile[] = [serverRow('CURRENCY', 'CURRENCY.xlsx')]
    api.getTask.mockResolvedValue(taskOf(['CURRENCY', 'COUNTRY']))
    api.uploadFile.mockImplementation(async (_taskId: string, file: File) => {
      const result = successResult(file)
      const matched = result.matchedFiles[0]
      uploaded.push(serverRow(matched!.defCode, file.name))
      return result
    })
    api.getFiles.mockImplementation(async () => [...uploaded])
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    expect(globalError(wrapper)).toContain('COUNTRY')
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeDefined()

    await pickFiles(wrapper, [new File(['x'], 'COUNTRY.xlsx')])
    expect(wrapper.find('[data-testid="import-prepare-error"]').exists()).toBe(false)
    expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeUndefined()

    await clickSubmit(wrapper)
    await flushPromises()
    expect(submitHandler).toHaveBeenCalledTimes(1)
    expect(submitHandler).toHaveBeenCalledWith({
      mode: 'EXCEL',
      defCodes: ['CURRENCY', 'COUNTRY'],
      files: [
        {
          uploadFileId: 'upload-COUNTRY',
          fileName: 'COUNTRY.xlsx',
          size: 1,
          type: 'xlsx',
          coveredDefCodes: ['COUNTRY']
        },
        {
          uploadFileId: 'upload-CURRENCY',
          fileName: 'CURRENCY.xlsx',
          type: 'xlsx',
          coveredDefCodes: ['CURRENCY']
        }
      ],
      serverFiles: [
        { defCode: 'CURRENCY', fileName: 'CURRENCY.xlsx', fileType: 'UPLOAD', storageKey: 'storage-CURRENCY' },
        { defCode: 'COUNTRY', fileName: 'COUNTRY.xlsx', fileType: 'UPLOAD', storageKey: 'storage-COUNTRY' }
      ]
    })
    wrapper.unmount()
  })

  it('缺 uploadFileId 的 UPLOAD 行：不构造候选，提交失败关闭且不调用 submitHandler', async () => {
    api.getTask.mockResolvedValue(taskOf(['COUNTRY']))
    api.getFiles.mockResolvedValue([serverRow('COUNTRY', 'COUNTRY.xlsx', '')])
    const submitHandler = rejectPrecheckExpected()
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    await pickMode(wrapper, 'ZIP')
    expect(fileCards(wrapper)).toHaveLength(1)
    await clickSubmit(wrapper)
    await flushPromises()
    expect(submitHandler).not.toHaveBeenCalled()
    expect(globalError(wrapper)).toBe('预检启动失败，请重试。')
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

  it('多配置双 deferred：上传中与 UPLOADED 对账窗口均不误报缺失，busy 释放后仍缺项才恢复显示且禁用提交', async () => {
    api.getTask.mockResolvedValue(taskOf(['CURRENCY', 'COUNTRY']))
    const uploadPending = deferred<ReturnType<typeof successResult>>()
    const reconcilePending = deferred<TaskFile[]>()
    let getFilesCalls = 0
    api.getFiles.mockImplementation(async () => {
      getFilesCalls += 1
      if (getFilesCalls === 1) {
        return [serverRow('CURRENCY', 'CURRENCY.xlsx')]
      }
      if (getFilesCalls === 2) {
        return reconcilePending.promise
      }
      return [serverRow('CURRENCY', 'CURRENCY.xlsx')]
    })
    api.uploadFile.mockReturnValueOnce(uploadPending.promise)
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler })
    let observed: ReturnType<typeof observeMissingAlerts> | null = null
    try {
      await flushPromises()

      const file = new File(['x'], 'COUNTRY.xlsx')
      await pickFiles(wrapper, [file])
      observed = observeMissingAlerts(wrapper)

      await clickSubmit(wrapper)
      expect(statusOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('上传中…')
      expect(wrapper.find('[data-testid="import-prepare-error"]').exists()).toBe(false)
      expect(wrapper.text()).not.toContain('以下配置项尚未上传文件')
      expect(observed?.seen ?? []).toEqual([])
      expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeDefined()
      expect(submitHandler).not.toHaveBeenCalled()

      uploadPending.resolve(successResult(file))
      await flushPromises()
      await flushPromises()

      expect(statusOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('已上传')
      expect(wrapper.find('[data-testid="import-prepare-reconciling"]').exists()).toBe(true)
      expect(wrapper.text()).not.toContain('以下配置项尚未上传文件')
      expect(observed?.seen ?? []).toEqual([])
      expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeDefined()
      expect(submitHandler).not.toHaveBeenCalled()

      reconcilePending.resolve([serverRow('CURRENCY', 'CURRENCY.xlsx')])
      await flushPromises()
      await flushPromises()

      expect(globalError(wrapper)).toContain('COUNTRY')
      expect(globalError(wrapper)).not.toContain('CURRENCY')
      expect(cardTestId(wrapper, 'import-prepare-submit').attributes('disabled')).toBeDefined()
      expect(submitHandler).not.toHaveBeenCalled()
    } finally {
      observed?.stop()
      wrapper.unmount()
    }
  })

  it('真实 400 失败：上传中不显示伪缺失，失败后保留真实上传错误与文件错误', async () => {
    api.getTask.mockResolvedValue(taskOf(['CURRENCY', 'COUNTRY']))
    const uploadPending = deferred<never>()
    api.getFiles.mockResolvedValue([serverRow('CURRENCY', 'CURRENCY.xlsx')])
    api.uploadFile.mockReturnValueOnce(uploadPending.promise)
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
    expect(api.uploadFile).not.toHaveBeenCalled()
    expect(submitHandler).not.toHaveBeenCalled()
    expect(cardNames(wrapper)).toEqual(['COUNTRY.xlsx', 'CURRENCY.xlsx'])
    expect(statusOf(fileCard(wrapper, 'COUNTRY.xlsx'))).toBe('待上传')
    expect(cardTestId(wrapper, 'import-prepare-count').text()).toBe('2/2')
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
    api.getFiles.mockResolvedValue(uploadFiles(['COUNTRY']))
    const pendingSubmit = deferred<void>()
    const submitHandler = vi.fn(async () => pendingSubmit.promise)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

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

  it('上传后对账中整卡锁定：取消禁用且点击零事件，核对完成后按权威结果继续提交', async () => {
    const file = new File(['x'], 'COUNTRY.xlsx')
    const pendingFiles = deferred<TaskFile[]>()
    const uploaded: TaskFile[] = []
    api.getFiles
      .mockResolvedValueOnce([])
      .mockReturnValueOnce(pendingFiles.promise)
    api.uploadFile.mockImplementation(async () => {
      uploaded.push(serverRow('COUNTRY', file.name))
      return successResult(file)
    })
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    await pickFiles(wrapper, [file])
    await clickSubmit(wrapper)
    await flushPromises()
    expect(wrapper.find('[data-testid="import-prepare-reconciling"]').exists()).toBe(true)
    expect(cardTestId(wrapper, 'import-prepare-cancel').attributes('disabled')).toBeDefined()
    expect(cardTestId(wrapper, 'import-prepare-template').attributes('disabled')).toBeDefined()
    await cardTestId(wrapper, 'import-prepare-cancel').trigger('click')
    await flushPromises()
    expect(wrapper.emitted('cancel')).toBeUndefined()

    pendingFiles.resolve(uploaded)
    await flushPromises()
    await flushPromises()
    expect(wrapper.find('[data-testid="import-prepare-reconciling"]').exists()).toBe(false)
    expect(submitHandler).toHaveBeenCalledTimes(1)
    wrapper.unmount()
  })
})

/**
 * `ImportPrepareCard.vue`：宿主待决 `start_precheck` 的专用卡面（PLAN §4.4 / §三.2）。
 *
 * 锁住：模板单配置 xlsx / 多配置 zip；单配置也可选 EXCEL/ZIP；EXCEL 多配置 multiple、单配置 single；ZIP 始终 single；
 * 两段上传后每批 getFiles 对账；缺失/失败/未知真实展示；上传中禁止重复与提交；
 * operation 代次在切任务/卸载/换模式后作废迟到回包；提交走宿主同一个 toolCallId。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { ApiError } from '@/api/http'
import ImportPrepareCard from '@/components/AiPanel/ImportPrepareCard.vue'
import { useWorkspaceStore } from '@/stores/workspace'
import { UPLOAD_MAX_BYTES } from '@/constants/upload'
import type { Task, TaskFile } from '@/types/task'

const api = vi.hoisted(() => ({
  getTask: vi.fn(),
  getFiles: vi.fn(),
  uploadFile: vi.fn(),
  downloadTemplates: vi.fn(),
  listDefinitions: vi.fn()
}))
const downloadBlob = vi.hoisted(() => vi.fn())

vi.mock('@/api/tasks', () => ({ tasksApi: api }))
vi.mock('@/api/definitions', () => ({ definitionsApi: api }))
vi.mock('@/utils/excel', () => ({
  downloadBlob,
  xlsxFileName: (defCode: string) => `${defCode}.xlsx`
}))
vi.mock('@/utils/log-caught-error', () => ({ logCaughtError: vi.fn() }))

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

function uploadFiles(defCodes: string[]): TaskFile[] {
  return defCodes.map((defCode) => ({
    id: defCode.length,
    taskId: 7,
    defCode,
    fileType: 'UPLOAD',
    fileName: `${defCode}.xlsx`
  }))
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

function mountCard(props: Record<string, unknown> = {}) {
  return mount(ImportPrepareCard, {
    props: {
      taskId: '7',
      toolCallId: 'call-precheck',
      submitHandler: vi.fn(async () => undefined),
      ...props
    }
  })
}

async function pickFiles(wrapper: ReturnType<typeof mountCard>, files: File[]): Promise<void> {
  const input = wrapper.get('[data-testid="import-prepare-file"]')
  Object.defineProperty(input.element, 'files', { value: files, configurable: true })
  await input.trigger('change')
  await flushPromises()
}

beforeEach(() => {
  setActivePinia(createPinia())
  vi.clearAllMocks()
  useWorkspaceStore().enterPage({ pageId: 'import', page: 'import', taskType: 'IMPORT', step: 'UPLOAD', taskId: '7' })
  api.listDefinitions.mockResolvedValue([])
  api.downloadTemplates.mockResolvedValue(new Blob(['tpl']))
  api.getTask.mockResolvedValue(taskOf(['COUNTRY']))
  api.getFiles.mockResolvedValue([])
  api.uploadFile.mockResolvedValue({ matchedFiles: [], unmatchedFiles: [], count: 0 })
})

describe('ImportPrepareCard：配置、模板与文件约束', () => {
  it('单配置：可选择 EXCEL/ZIP；默认 single .xlsx，切 ZIP 后 single .zip；缺 UPLOAD 时禁止提交', async () => {
    const wrapper = mountCard()
    await flushPromises()

    expect(wrapper.get('[data-testid="import-prepare-defs"]').text()).toContain('COUNTRY')
    expect(wrapper.find('[data-testid="import-prepare-modes"]').exists()).toBe(true)
    const input = wrapper.get('[data-testid="import-prepare-file"]').element as HTMLInputElement
    expect(input.accept).toBe('.xlsx')
    expect(input.multiple).toBe(false)
    expect(wrapper.get('[data-testid="import-prepare-missing"]').text()).toContain('COUNTRY')
    expect(wrapper.get('[data-testid="import-prepare-submit"]').attributes('disabled')).toBeDefined()

    await wrapper.get('[data-testid="import-prepare-mode-ZIP"]').trigger('click')
    const zipInput = wrapper.get('[data-testid="import-prepare-file"]').element as HTMLInputElement
    expect(zipInput.accept).toBe('.zip')
    expect(zipInput.multiple).toBe(false)
    wrapper.unmount()
  })

  it('多配置：默认 EXCEL multiple；切 ZIP 后 single 且只收 .zip；模板按配置数命名', async () => {
    api.getTask.mockResolvedValue(taskOf(['CURRENCY', 'COUNTRY']))
    const wrapper = mountCard()
    await flushPromises()

    expect(wrapper.find('[data-testid="import-prepare-modes"]').exists()).toBe(true)
    const input = wrapper.get('[data-testid="import-prepare-file"]').element as HTMLInputElement
    expect(input.accept).toBe('.xlsx')
    expect(input.multiple).toBe(true)

    await wrapper.get('[data-testid="import-prepare-template"]').trigger('click')
    await flushPromises()
    expect(api.downloadTemplates).toHaveBeenCalledWith('7', ['CURRENCY', 'COUNTRY'])
    expect(downloadBlob).toHaveBeenCalledWith(expect.any(Blob), 'templates-7.zip')

    await wrapper.get('[data-testid="import-prepare-mode-ZIP"]').trigger('click')
    const zipInput = wrapper.get('[data-testid="import-prepare-file"]').element as HTMLInputElement
    expect(zipInput.accept).toBe('.zip')
    expect(zipInput.multiple).toBe(false)
    wrapper.unmount()
  })

  it('只读且配置不可知：显示“配置项以任务记录为准”，不显示“尚未选择配置项”，不加载当前任务', async () => {
    const wrapper = mountCard({readonly: true})
    await flushPromises()

    expect(api.getTask).not.toHaveBeenCalled()
    expect(api.getFiles).not.toHaveBeenCalled()
    const text = wrapper.get('[data-testid="import-prepare-readonly"]').text()
    expect(text).toContain('配置项以任务记录为准')
    expect(text).not.toContain('尚未选择配置项')
    wrapper.unmount()
  })

  it('单配置模板下载：按配置编码保存 xlsx', async () => {
    const wrapper = mountCard()
    await flushPromises()
    await wrapper.get('[data-testid="import-prepare-template"]').trigger('click')
    await flushPromises()
    expect(api.downloadTemplates).toHaveBeenCalledWith('7', ['COUNTRY'])
    expect(downloadBlob).toHaveBeenCalledWith(expect.any(Blob), 'COUNTRY.xlsx')
    wrapper.unmount()
  })

  it('切换 EXCEL/ZIP 模式清空本批未匹配文件与错误反馈', async () => {
    api.getTask.mockResolvedValue(taskOf(['CURRENCY', 'COUNTRY']))
    const wrapper = mountCard()
    await flushPromises()
    api.uploadFile.mockResolvedValueOnce({
      matchedFiles: [],
      unmatchedFiles: ['ghost.xlsx'],
      count: 0
    })
    await pickFiles(wrapper, [new File(['x'], 'ghost.xlsx')])
    expect(wrapper.get('[data-testid="import-prepare-unmatched"]').text()).toContain('ghost.xlsx')

    api.downloadTemplates.mockRejectedValueOnce(new Error('模板下载失败'))
    await wrapper.get('[data-testid="import-prepare-template"]').trigger('click')
    await flushPromises()
    expect(wrapper.get('[data-testid="import-prepare-error"]').text()).toContain('模板下载失败')

    await wrapper.get('[data-testid="import-prepare-mode-ZIP"]').trigger('click')
    await flushPromises()

    expect(wrapper.find('[data-testid="import-prepare-unmatched"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="import-prepare-error"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('单配置 ZIP 模式：只上传单个压缩包并携带已选 defCodes', async () => {
    const uploaded: TaskFile[] = []
    api.uploadFile.mockImplementationOnce(async () => {
      uploaded.push({id: 1, taskId: 7, defCode: 'COUNTRY', fileType: 'UPLOAD', fileName: 'COUNTRY.xlsx'})
      return {matchedFiles: [{defCode: 'COUNTRY', fileName: 'COUNTRY.xlsx'}], count: 1}
    })
    api.getFiles.mockImplementation(async () => [...uploaded])
    const wrapper = mountCard()
    await flushPromises()
    await wrapper.get('[data-testid="import-prepare-mode-ZIP"]').trigger('click')

    const zip = new File(['z'], 'bundle.zip')
    await pickFiles(wrapper, [zip])

    expect(api.uploadFile).toHaveBeenCalledTimes(1)
    expect(api.uploadFile).toHaveBeenCalledWith('7', zip, ['COUNTRY'], {useTestIdentity: true})
    expect(wrapper.get('[data-testid="import-prepare-submit"]').attributes('disabled')).toBeUndefined()
    wrapper.unmount()
  })

  it('单配置 ZIP 模式多选：只上传首个压缩包，其余文件给出明确错误提示且不上传', async () => {
    const wrapper = mountCard()
    await flushPromises()
    await wrapper.get('[data-testid="import-prepare-mode-ZIP"]').trigger('click')

    await pickFiles(wrapper, [new File(['a'], 'first.zip'), new File(['b'], 'second.zip')])

    expect(api.uploadFile).toHaveBeenCalledTimes(1)
    expect((api.uploadFile.mock.calls[0]?.[1] as File).name).toBe('first.zip')
    const errors = wrapper.findAll('[data-testid="import-prepare-file-error"]')
    expect(errors.map((item) => item.text()).join('；')).toContain('second.zip')
    wrapper.unmount()
  })

  it('单配置多选：只上传首个文件，其余文件给出明确错误提示且不上传', async () => {
    const wrapper = mountCard()
    await flushPromises()

    await pickFiles(wrapper, [new File(['a'], 'COUNTRY.xlsx'), new File(['b'], 'EXTRA.xlsx')])

    expect(api.uploadFile).toHaveBeenCalledTimes(1)
    expect((api.uploadFile.mock.calls[0]?.[1] as File).name).toBe('COUNTRY.xlsx')
    const errors = wrapper.findAll('[data-testid="import-prepare-file-error"]')
    expect(errors.length).toBeGreaterThan(0)
    expect(errors.map((item) => item.text()).join('；')).toContain('EXTRA.xlsx')
    wrapper.unmount()
  })

  it('ZIP 模式多选：只上传首个压缩包，其余文件给出明确错误提示且不上传', async () => {
    api.getTask.mockResolvedValue(taskOf(['CURRENCY', 'COUNTRY']))
    const wrapper = mountCard()
    await flushPromises()
    await wrapper.get('[data-testid="import-prepare-mode-ZIP"]').trigger('click')

    await pickFiles(wrapper, [new File(['a'], 'first.zip'), new File(['b'], 'second.zip')])

    expect(api.uploadFile).toHaveBeenCalledTimes(1)
    expect((api.uploadFile.mock.calls[0]?.[1] as File).name).toBe('first.zip')
    const errors = wrapper.findAll('[data-testid="import-prepare-file-error"]')
    expect(errors.map((item) => item.text()).join('；')).toContain('second.zip')
    wrapper.unmount()
  })

  it('类型不符（EXCEL 模式选 zip / 选 txt）⇒ 不发上传，显示原因', async () => {
    const wrapper = mountCard()
    await flushPromises()

    await pickFiles(wrapper, [new File(['z'], 'bundle.zip')])
    expect(api.uploadFile).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="import-prepare-file-error"]').exists()).toBe(true)

    await pickFiles(wrapper, [new File(['t'], 'notes.txt')])
    expect(api.uploadFile).not.toHaveBeenCalled()
    wrapper.unmount()
  })
})

describe('ImportPrepareCard：上传、对账与提交', () => {
  it('上传调用显式携带测试身份配置（uploadFile 收到 config.useTestIdentity=true）', async () => {
    const wrapper = mountCard()
    await flushPromises()
    const file = new File(['x'], 'COUNTRY.xlsx')

    await pickFiles(wrapper, [file])
    await flushPromises()

    expect(api.uploadFile).toHaveBeenCalledTimes(1)
    const config = api.uploadFile.mock.calls[0]?.[3] as {useTestIdentity?: boolean} | undefined
    expect(config?.useTestIdentity).toBe(true)
    wrapper.unmount()
  })

  it('上传后 getFiles 对账补齐缺失 ⇒ 提交启用，唯一出口是宿主 submitHandler（无 confirmed 回退事件）', async () => {
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({ submitHandler })
    await flushPromises()

    api.getFiles.mockResolvedValue(uploadFiles(['COUNTRY']))
    const file = new File(['x'], 'COUNTRY.xlsx')
    await pickFiles(wrapper, [file])

    expect(api.uploadFile).toHaveBeenCalledWith('7', file, ['COUNTRY'], {useTestIdentity: true})
    expect(api.getFiles).toHaveBeenCalled()
    expect(wrapper.find('[data-testid="import-prepare-missing"]').exists()).toBe(false)
    const submit = wrapper.get('[data-testid="import-prepare-submit"]')
    expect(submit.attributes('disabled')).toBeUndefined()

    await submit.trigger('click')
    await flushPromises()
    expect(submitHandler).toHaveBeenCalledTimes(1)
    expect(wrapper.emitted('confirmed')).toBeUndefined()
    wrapper.unmount()
  })

  it('上传中：禁止提交，且再次选择文件被忽略（不重复上传）', async () => {
    const wrapper = mountCard()
    await flushPromises()

    const pending = deferred<{ matchedFiles: []; unmatchedFiles: []; count: number }>()
    api.uploadFile.mockReturnValueOnce(pending.promise)
    const first = new File(['x'], 'COUNTRY.xlsx')
    const input = wrapper.get('[data-testid="import-prepare-file"]')
    Object.defineProperty(input.element, 'files', { value: [first], configurable: true })
    await input.trigger('change')
    await flushPromises()

    expect(wrapper.find('[data-testid="import-prepare-uploading"]').exists()).toBe(true)
    expect(wrapper.get('[data-testid="import-prepare-submit"]').attributes('disabled')).toBeDefined()

    await pickFiles(wrapper, [new File(['y'], 'COUNTRY-2.xlsx')])
    expect(api.uploadFile).toHaveBeenCalledTimes(1)

    pending.resolve({ matchedFiles: [], unmatchedFiles: [], count: 0 })
    await flushPromises()
    wrapper.unmount()
  })

  it('上传失败（4xx）真实展示；对账仍缺 ⇒ 不能提交', async () => {
    const wrapper = mountCard()
    await flushPromises()
    api.uploadFile.mockRejectedValueOnce(new ApiError('文件不合法', 400, 'BAD_REQUEST', null))
    api.getFiles.mockResolvedValue([])

    await pickFiles(wrapper, [new File(['x'], 'COUNTRY.xlsx')])
    await flushPromises()

    expect(wrapper.get('[data-testid="import-prepare-upload-failure"]').text()).toContain('COUNTRY.xlsx')
    expect(wrapper.get('[data-testid="import-prepare-missing"]').text()).toContain('COUNTRY')
    expect(wrapper.get('[data-testid="import-prepare-submit"]').attributes('disabled')).toBeDefined()
    wrapper.unmount()
  })

  it('未匹配文件真实展示（unmatchedFiles），不写成成功', async () => {
    const wrapper = mountCard()
    await flushPromises()
    api.uploadFile.mockResolvedValueOnce({matchedFiles: [], unmatchedFiles: ['ghost.xlsx'], count: 0})
    api.getFiles.mockResolvedValue([])

    await pickFiles(wrapper, [new File(['x'], 'COUNTRY.xlsx')])
    await flushPromises()

    expect(wrapper.get('[data-testid="import-prepare-unmatched"]').text()).toContain('ghost.xlsx')
    expect(wrapper.find('[data-testid="import-prepare-all-uploaded"]').exists()).toBe(false)
    expect(wrapper.get('[data-testid="import-prepare-submit"]').attributes('disabled')).toBeDefined()
    wrapper.unmount()
  })

  it('超过 5MB 的文件前端拦截：不上传并显示大小原因', async () => {
    const wrapper = mountCard()
    await flushPromises()
    const oversized = new File(['x'], 'COUNTRY.xlsx')
    Object.defineProperty(oversized, 'size', {value: UPLOAD_MAX_BYTES + 1, configurable: true})

    await pickFiles(wrapper, [oversized])

    expect(api.uploadFile).not.toHaveBeenCalled()
    expect(wrapper.get('[data-testid="import-prepare-file-error"]').text()).toContain('5MB')
    wrapper.unmount()
  })

  it('同批多文件部分失败：成功文件真实保留，失败文件展示原因并对账，仍缺项则不能提交', async () => {
    api.getTask.mockResolvedValue(taskOf(['CURRENCY', 'COUNTRY']))
    const uploaded: TaskFile[] = []
    api.uploadFile.mockImplementation(async (
        _taskId: string,
        file: File
    ): Promise<{matchedFiles: Array<{defCode: string; fileName: string}>; unmatchedFiles?: string[]; count: number}> => {
      if (file.name === 'COUNTRY.xlsx') {
        throw new ApiError('文件不合法', 400, 'BAD_REQUEST', null)
      }
      uploaded.push({id: 1, taskId: 7, defCode: 'CURRENCY', fileType: 'UPLOAD', fileName: file.name})
      return {matchedFiles: [{defCode: 'CURRENCY', fileName: file.name}], count: 1}
    })
    api.getFiles.mockImplementation(async () => [...uploaded])
    const wrapper = mountCard()
    await flushPromises()

    await pickFiles(wrapper, [new File(['a'], 'CURRENCY.xlsx'), new File(['b'], 'COUNTRY.xlsx')])
    await flushPromises()

    expect(api.uploadFile).toHaveBeenCalledTimes(2)
    expect(api.getFiles.mock.calls.length).toBeGreaterThanOrEqual(2)
    expect(wrapper.get('[data-testid="import-prepare-upload-failure"]').text()).toContain('COUNTRY.xlsx')
    expect(wrapper.get('[data-testid="import-prepare-files"]').text()).toContain('CURRENCY')
    expect(wrapper.get('[data-testid="import-prepare-missing"]').text()).toContain('COUNTRY')
    expect(wrapper.get('[data-testid="import-prepare-submit"]').attributes('disabled')).toBeDefined()
    wrapper.unmount()
  })

  it('ZIP 模式：上传的是单个 zip 文件与已选 defCodes，随后 getFiles 对账补齐并允许提交', async () => {
    api.getTask.mockResolvedValue(taskOf(['CURRENCY', 'COUNTRY']))
    const uploaded: TaskFile[] = []
    api.uploadFile.mockImplementationOnce(async () => {
      uploaded.push(
        {id: 1, taskId: 7, defCode: 'CURRENCY', fileType: 'UPLOAD', fileName: 'CURRENCY.xlsx'},
        {id: 2, taskId: 7, defCode: 'COUNTRY', fileType: 'UPLOAD', fileName: 'COUNTRY.xlsx'}
      )
      return {
        matchedFiles: [{defCode: 'CURRENCY', fileName: 'CURRENCY.xlsx'}, {defCode: 'COUNTRY', fileName: 'COUNTRY.xlsx'}],
        count: 2
      }
    })
    api.getFiles.mockImplementation(async () => [...uploaded])
    const wrapper = mountCard()
    await flushPromises()
    await wrapper.get('[data-testid="import-prepare-mode-ZIP"]').trigger('click')

    const zip = new File(['z'], 'bundle.zip')
    await pickFiles(wrapper, [zip])

    expect(api.uploadFile).toHaveBeenCalledTimes(1)
    expect(api.uploadFile).toHaveBeenCalledWith('7', zip, ['CURRENCY', 'COUNTRY'], {useTestIdentity: true})
    expect(api.getFiles.mock.calls.length).toBeGreaterThanOrEqual(2)
    expect(wrapper.find('[data-testid="import-prepare-missing"]').exists()).toBe(false)
    expect(wrapper.get('[data-testid="import-prepare-submit"]').attributes('disabled')).toBeUndefined()
    wrapper.unmount()
  })

  it('取消操作：发出 cancel，不触发上传或提交', async () => {
    const submitHandler = vi.fn(async () => undefined)
    const onCancel = vi.fn()
    const wrapper = mountCard({submitHandler, onCancel})
    await flushPromises()

    await wrapper.get('[data-testid="import-prepare-cancel"]').trigger('click')
    await flushPromises()

    expect(onCancel).toHaveBeenCalledTimes(1)
    expect(api.uploadFile).not.toHaveBeenCalled()
    expect(submitHandler).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('上传后 getFiles 对账失败 ⇒ 保持“结果未知”，不得写成成功或未上传', async () => {
    const wrapper = mountCard()
    await flushPromises()
    api.getFiles.mockRejectedValueOnce(new Error('读取失败'))

    await pickFiles(wrapper, [new File(['x'], 'COUNTRY.xlsx')])
    await flushPromises()

    expect(wrapper.find('[data-testid="import-prepare-unknown"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="import-prepare-all-uploaded"]').exists()).toBe(false)
    // 结果未知时不得渲染“仍缺少已上传文件”（对账失败 ≠ 未上传）
    expect(wrapper.find('[data-testid="import-prepare-missing"]').exists()).toBe(false)
    expect(wrapper.get('[data-testid="import-prepare-submit"]').attributes('disabled')).toBeDefined()
    wrapper.unmount()
  })

  it('上传后 getFiles 对账进行中（loading）⇒ 不显示“仍缺少已上传文件”', async () => {
    const wrapper = mountCard()
    await flushPromises()
    const pendingFiles = deferred<TaskFile[]>()
    api.getFiles.mockReturnValueOnce(pendingFiles.promise)

    await pickFiles(wrapper, [new File(['x'], 'COUNTRY.xlsx')])
    await flushPromises()

    expect(wrapper.find('[data-testid="import-prepare-reconciling"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="import-prepare-missing"]').exists()).toBe(false)
    expect(wrapper.get('[data-testid="import-prepare-submit"]').attributes('disabled')).toBeDefined()

    pendingFiles.resolve([])
    await flushPromises()
    expect(wrapper.find('[data-testid="import-prepare-missing"]').exists()).toBe(true)
    wrapper.unmount()
  })
})

describe('ImportPrepareCard：operation 代次与迟到回包隔离', () => {
  it('工作区切到别的任务后：旧卡清空旧任务/文件并禁止新模板、上传、提交（零 API）', async () => {
    api.getFiles.mockResolvedValue(uploadFiles(['COUNTRY']))
    const submitHandler = vi.fn(async () => undefined)
    const wrapper = mountCard({submitHandler})
    await flushPromises()
    expect(wrapper.get('[data-testid="import-prepare-submit"]').attributes('disabled')).toBeUndefined()

    useWorkspaceStore().enterPage({pageId: 'import', page: 'import', taskType: 'IMPORT', step: 'UPLOAD', taskId: '99'})
    await flushPromises()

    // 清旧任务/文件，并进入不可操作态
    expect(wrapper.find('[data-testid="import-prepare-files"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="import-prepare-stale"]').exists()).toBe(true)
    expect(wrapper.get('[data-testid="import-prepare-template"]').attributes('disabled')).toBeDefined()
    expect(wrapper.get('[data-testid="import-prepare-submit"]').attributes('disabled')).toBeDefined()
    const input = wrapper.get('[data-testid="import-prepare-file"]').element as HTMLInputElement
    expect(input.disabled).toBe(true)

    api.downloadTemplates.mockClear()
    api.uploadFile.mockClear()
    api.getFiles.mockClear()
    await wrapper.get('[data-testid="import-prepare-template"]').trigger('click')
    await pickFiles(wrapper, [new File(['x'], 'COUNTRY.xlsx')])
    await wrapper.get('[data-testid="import-prepare-submit"]').trigger('click')
    await flushPromises()

    expect(api.downloadTemplates).not.toHaveBeenCalled()
    expect(api.uploadFile).not.toHaveBeenCalled()
    expect(api.getFiles).not.toHaveBeenCalled()
    expect(submitHandler).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('切到别的任务后再切回原任务（最小参数）：重新 loadState，加载中禁用提交，完成后按权威结果恢复', async () => {
    // 最小契约参数：只传 taskId（无 defCodes prop），已选配置只能来自 getTask
    const wrapper = mountCard()
    await flushPromises()
    expect(wrapper.get('[data-testid="import-prepare-defs"]').text()).toContain('COUNTRY')

    useWorkspaceStore().enterPage({pageId: 'import', page: 'import', taskType: 'IMPORT', step: 'UPLOAD', taskId: '99'})
    await flushPromises()
    expect(wrapper.find('[data-testid="import-prepare-stale"]').exists()).toBe(true)

    const pendingTask = deferred<Task>()
    const pendingFiles = deferred<TaskFile[]>()
    api.getTask.mockReset()
    api.getTask.mockReturnValueOnce(pendingTask.promise)
    api.getFiles.mockReset()
    api.getFiles.mockReturnValueOnce(pendingFiles.promise)

    // 切回原任务
    useWorkspaceStore().enterPage({pageId: 'import', page: 'import', taskType: 'IMPORT', step: 'UPLOAD', taskId: '7'})
    await flushPromises()

    // watcher 重新发起权威读取，加载期显示真实加载状态、禁用提交
    expect(api.getTask).toHaveBeenCalledTimes(1)
    expect(api.getTask).toHaveBeenCalledWith('7')
    expect(api.getFiles).toHaveBeenCalledTimes(1)
    expect(wrapper.find('[data-testid="import-prepare-reconciling"]').exists()).toBe(true)
    expect(wrapper.get('[data-testid="import-prepare-submit"]').attributes('disabled')).toBeDefined()
    expect(wrapper.find('[data-testid="import-prepare-unknown"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="import-prepare-stale"]').exists()).toBe(false)
    expect(wrapper.get('[data-testid="import-prepare-defs"]').text()).not.toContain('尚未选择配置项')

    pendingTask.resolve(taskOf(['COUNTRY']))
    pendingFiles.resolve(uploadFiles(['COUNTRY']))
    await flushPromises()

    // 完成后按 getTask/getFiles 权威状态恢复：配置/文件可见、可提交、无错误文案
    expect(wrapper.get('[data-testid="import-prepare-defs"]').text()).toContain('COUNTRY')
    expect(wrapper.find('[data-testid="import-prepare-files"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="import-prepare-all-uploaded"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="import-prepare-unknown"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="import-prepare-missing"]').exists()).toBe(false)
    expect(wrapper.get('[data-testid="import-prepare-submit"]').attributes('disabled')).toBeUndefined()
    wrapper.unmount()
  })

  it('旧卡非激活时点取消：不发 cancel（零宿主 API/decide），激活时取消原行为不变', async () => {
    const onCancel = vi.fn()
    const wrapper = mountCard({onCancel})
    await flushPromises()
    useWorkspaceStore().enterPage({pageId: 'import', page: 'import', taskType: 'IMPORT', step: 'UPLOAD', taskId: '99'})
    await flushPromises()

    const cancelButton = wrapper.get('[data-testid="import-prepare-cancel"]')
    expect(cancelButton.attributes('disabled')).toBeDefined()
    await cancelButton.trigger('click')
    await flushPromises()
    expect(onCancel).not.toHaveBeenCalled()

    // 切回原任务后取消恢复原行为
    useWorkspaceStore().enterPage({pageId: 'import', page: 'import', taskType: 'IMPORT', step: 'UPLOAD', taskId: '7'})
    await flushPromises()
    await wrapper.get('[data-testid="import-prepare-cancel"]').trigger('click')
    await flushPromises()
    expect(onCancel).toHaveBeenCalledTimes(1)
    wrapper.unmount()
  })

  it('非激活挂载（workspace.taskId=null）：不调用 getTask/getFiles/listDefinitions，不显示全上传文案或旧文件', async () => {
    useWorkspaceStore().enterPage({pageId: 'import', page: 'import', taskType: null, step: null, taskId: null})
    api.getTask.mockResolvedValue(taskOf(['COUNTRY']))
    api.getFiles.mockResolvedValue(uploadFiles(['COUNTRY']))
    api.listDefinitions.mockResolvedValue([{code: 'COUNTRY', name: '国家'}])
    const submitHandler = vi.fn(async () => undefined)

    const wrapper = mountCard({submitHandler})
    await flushPromises()

    expect(api.getTask).not.toHaveBeenCalled()
    expect(api.getFiles).not.toHaveBeenCalled()
    expect(api.listDefinitions).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="import-prepare-all-uploaded"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="import-prepare-files"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="import-prepare-unknown"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="import-prepare-stale"]').exists()).toBe(true)
    expect(wrapper.get('[data-testid="import-prepare-submit"]').attributes('disabled')).toBeDefined()
    wrapper.unmount()
  })

  it('上传在途切任务（workspace.taskId 变化）⇒ 迟到回包不更新当前卡片', async () => {
    const wrapper = mountCard()
    await flushPromises()
    const pending = deferred<{ matchedFiles: Array<{ defCode: string; fileName: string }>; unmatchedFiles: string[]; count: number }>()
    api.uploadFile.mockReturnValueOnce(pending.promise)

    const input = wrapper.get('[data-testid="import-prepare-file"]')
    Object.defineProperty(input.element, 'files', { value: [new File(['x'], 'COUNTRY.xlsx')], configurable: true })
    await input.trigger('change')
    await flushPromises()

    // 切到别的任务：旧代次作废
    useWorkspaceStore().enterPage({ pageId: 'import', page: 'import', taskType: 'IMPORT', step: 'UPLOAD', taskId: '99' })
    await flushPromises()
    api.getFiles.mockClear()

    pending.resolve({
      matchedFiles: [{ defCode: 'COUNTRY', fileName: 'COUNTRY.xlsx' }],
      unmatchedFiles: ['ghost.xlsx'],
      count: 1
    })
    await flushPromises()

    expect(api.getFiles).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="import-prepare-unmatched"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="import-prepare-uploading"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('上传在途卸载组件 ⇒ 迟到回包不写状态、不发起对账', async () => {
    const wrapper = mountCard()
    await flushPromises()
    const pending = deferred<{ matchedFiles: []; unmatchedFiles: string[]; count: number }>()
    api.uploadFile.mockReturnValueOnce(pending.promise)
    const input = wrapper.get('[data-testid="import-prepare-file"]')
    Object.defineProperty(input.element, 'files', { value: [new File(['x'], 'COUNTRY.xlsx')], configurable: true })
    await input.trigger('change')
    await flushPromises()

    api.getFiles.mockClear()
    wrapper.unmount()
    pending.resolve({ matchedFiles: [], unmatchedFiles: ['late.xlsx'], count: 0 })
    await flushPromises()

    expect(api.getFiles).not.toHaveBeenCalled()
  })
})

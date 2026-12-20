/**
 * `api/tasks.ts#uploadFile` 的**两段上传**契约（PLAN §4.2 / §4.4）：
 * 1. `POST /api/files`（multipart 单文件）→ 取不透明字符串 `fileId`；
 * 2. `POST /api/tasks/{taskId}/files/upload`（JSON `kind + fileIds + defCodes`）→ 写 TaskFile。
 *
 * 不保留 multipart 直达 `/tasks/{id}/files/upload` 的旧路径。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'

const httpUpload = vi.hoisted(() => vi.fn())
const httpPost = vi.hoisted(() => vi.fn())
const httpGetBlob = vi.hoisted(() => vi.fn())

vi.mock('@/api/http', async (importOriginal) => ({
  ...(await importOriginal<object>()) as object,
  upload: httpUpload,
  post: httpPost,
  getBlob: httpGetBlob
}))

import { downloadTemplates, uploadFile } from '@/api/tasks'
import { withTestIdentity } from '@/utils/test-identity'

beforeEach(() => {
  vi.clearAllMocks()
  httpUpload.mockResolvedValue('file-uuid-0001')
  httpPost.mockResolvedValue({ matchedFiles: [], unmatchedFiles: [], count: 0 })
})

function uploadedForm(call: unknown[]): FormData {
  const form = call[1]
  expect(form).toBeInstanceOf(FormData)
  return form as FormData
}

describe('tasksApi.uploadFile · 两段上传（先取 fileId，再 JSON 上传）', () => {
  it('单配置 xlsx：先 POST /files 取 fileId，再 JSON 传 EXCEL + fileIds + defCodes', async () => {
    const file = new File(['x'], 'COUNTRY.xlsx')
    httpPost.mockResolvedValue({ defCode: 'COUNTRY', fileName: 'COUNTRY.xlsx', matchedFiles: [{ defCode: 'COUNTRY', fileName: 'COUNTRY.xlsx' }], count: 1 })

    const result = await uploadFile(5, file, ['COUNTRY'])

    expect(httpUpload).toHaveBeenCalledTimes(1)
    const [uploadUrl] = httpUpload.mock.calls[0] ?? []
    expect(uploadUrl).toBe('/files')
    const form = uploadedForm(httpUpload.mock.calls[0] ?? [])
    expect(form.get('file')).toBe(file)

    expect(httpPost).toHaveBeenCalledTimes(1)
    const [postUrl, postBody] = httpPost.mock.calls[0] ?? []
    expect(postUrl).toBe('/tasks/5/files/upload')
    expect(postBody).toEqual({ kind: 'EXCEL', fileIds: ['file-uuid-0001'], defCodes: ['COUNTRY'] })
    expect(result.matchedFiles).toEqual([{ defCode: 'COUNTRY', fileName: 'COUNTRY.xlsx' }])
  })

  it('两段上传共享调用方传入的测试身份配置（POST /files 与 JSON 配置上传同一 config）', async () => {
    const file = new File(['x'], 'COUNTRY.xlsx')
    const config = withTestIdentity()

    await uploadFile(5, file, ['COUNTRY'], config)

    expect(httpUpload).toHaveBeenCalledTimes(1)
    expect(httpUpload.mock.calls[0]?.[2]).toBe(config)
    expect((httpUpload.mock.calls[0]?.[2] as {useTestIdentity?: boolean}).useTestIdentity).toBe(true)
    expect(httpPost).toHaveBeenCalledTimes(1)
    expect(httpPost.mock.calls[0]?.[2]).toBe(config)
    expect((httpPost.mock.calls[0]?.[2] as {useTestIdentity?: boolean}).useTestIdentity).toBe(true)
  })

  it('多配置 xlsx：kind=EXCEL，defCodes 按原顺序传给配置上传', async () => {
    const file = new File(['x'], 'multi.xlsx')
    httpUpload.mockResolvedValue('file-uuid-0002')

    await uploadFile(6, file, ['CURRENCY', 'COUNTRY'])

    expect(httpPost).toHaveBeenCalledWith(
      '/tasks/6/files/upload',
      { kind: 'EXCEL', fileIds: ['file-uuid-0002'], defCodes: ['CURRENCY', 'COUNTRY'] },
      {}
    )
  })

  it('zip：kind=ZIP（扩展名大小写不敏感），fileIds 只含本段取得的 fileId', async () => {
    const file = new File(['z'], 'BUNDLE.ZIP')
    httpUpload.mockResolvedValue('file-uuid-0003')

    await uploadFile(7, file, ['CURRENCY', 'COUNTRY'])

    expect(httpPost).toHaveBeenCalledWith(
      '/tasks/7/files/upload',
      { kind: 'ZIP', fileIds: ['file-uuid-0003'], defCodes: ['CURRENCY', 'COUNTRY'] },
      {}
    )
  })

  it('第一段失败 ⇒ 不发第二段（不产生半截配置上传）', async () => {
    const file = new File(['x'], 'COUNTRY.xlsx')
    httpUpload.mockRejectedValueOnce(new Error('上传失败'))

    await expect(uploadFile(8, file, ['COUNTRY'])).rejects.toThrow('上传失败')

    expect(httpPost).not.toHaveBeenCalled()
  })

  it('第一段返回空 fileId ⇒ 以稳定英文技术消息直接拒绝，不发第二段', async () => {
    const file = new File(['x'], 'COUNTRY.xlsx')
    httpUpload.mockResolvedValueOnce('')

    await expect(uploadFile(9, file, ['COUNTRY'])).rejects.toThrow('Upload service returned no file id')
    expect(httpPost).not.toHaveBeenCalled()
  })
})

describe('tasksApi.downloadTemplates · codes 空值不带 params', () => {
  it('缺省与空数组都传 undefined，非空数组原身份放进 params', async () => {
    httpGetBlob.mockResolvedValue(new Blob(['tpl']))

    await downloadTemplates(7)
    expect(httpGetBlob).toHaveBeenLastCalledWith('/tasks/7/files/templates', undefined)

    await downloadTemplates(7, [])
    expect(httpGetBlob).toHaveBeenLastCalledWith('/tasks/7/files/templates', undefined)

    const codes = ['CURRENCY']
    await downloadTemplates(7, codes)
    const call = httpGetBlob.mock.calls.at(-1) ?? []
    expect(call[0]).toBe('/tasks/7/files/templates')
    expect(call[1]).toEqual({ params: { codes } })
    // 非空数组按原身份传递，不做拷贝或再包装。
    expect((call[1] as { params: { codes: string[] } }).params.codes).toBe(codes)
  })
})

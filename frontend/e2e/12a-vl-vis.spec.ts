/**
 * 真机 E2E · 上传交接入参校验 —— 12a（原 V 域仅保留 `ui_request_upload` 相关面）
 *
 * 六个通用界面原语（快照 / 点击 / 填写 / 选择 / 滚动 / 高亮）已删除；
 * 本文件只保留仍然有效的上传交接参数面：路径/选择器类键永久拒收、accept 只能收窄到 xlsx/zip、
 * 文件名回显只留 basename 且 ≤64 字符。上传卡片的完整链路（披露 → 挂起 → 回灌）在 17-unlock 的
 * A 域与 `scripts/verify-e2e.ps1` 的 W-07/W-15/W-16 覆盖。
 *
 * 端口/DB：本域独占 18930 / 18999 / 19001 + Redis DB 12（`support/helpers-vl.ts`）。
 */
import { expect, test } from '@playwright/test'
import { createImportTaskAtUpload } from './support/helpers'
import { ensureVlStack, stopVlStack, vlOpenApp, vlWaitRegions } from './support/helpers-vl'

const IMPORT_UPLOAD = (taskId: number): string => `/import?taskId=${taskId}`

async function openImportUpload(page: import('@playwright/test').Page, taskId: number): Promise<void> {
  await vlOpenApp(page, IMPORT_UPLOAD(taskId))
  await vlWaitRegions(page, 'import.upload')
  await vlWaitRegions(page, 'import.selectDefs')
}

test.describe('@stub V 上传交接入参（12a）', () => {
  test.beforeAll(async () => {
    await ensureVlStack()
  })

  test.afterAll(async () => {
    await stopVlStack()
  })

  test('E2E-V07 ui_request_upload 入参校验：永不经手路径、accept 只收 xlsx/zip', async ({ page, request }) => {
    const taskId = await createImportTaskAtUpload(request)
    await openImportUpload(page, taskId)

    // 参数面（真模块的唯一校验造口 validateUploadArgs）
    const params = await page.evaluate(async () => {
      const host = window as unknown as { __vlImport?: (path: string) => Promise<unknown> }
      const load = async (path: string) => host.__vlImport ? host.__vlImport(path) : import(path)
      const dom = await load('/src/utils/ai-dom-tools.ts') as {
        validateUploadArgs: (args: Record<string, unknown>) => { ok: boolean; outcome?: { result?: string } }
        uploadFileNameOf: (file: { name: string }) => string
      }
      const withPath = dom.validateUploadArgs({ ref: 'import.upload.choose', path: '/tmp/a.xlsx' })
      const badAccept = dom.validateUploadArgs({ ref: 'import.upload.choose', accept: ['exe'] })
      const upperAccept = dom.validateUploadArgs({ ref: 'import.upload.choose', accept: ['.XLSX', 'zip'] })
      const longName = dom.uploadFileNameOf({ name: `${'x'.repeat(80)}.xlsx` })
      return {
        withPath: { ok: withPath.ok, result: withPath.outcome?.result ?? '' },
        badAccept: { ok: badAccept.ok, result: badAccept.outcome?.result ?? '' },
        upperAccept: { ok: upperAccept.ok },
        longName
      }
    })
    expect(params.withPath.ok).toBe(false)
    expect(params.withPath.result).toContain('永不经手文件路径')
    expect(params.badAccept.ok).toBe(false)
    expect(params.badAccept.result).toContain('只能收窄到 xlsx / zip')
    expect(params.upperAccept.ok).toBe(true)
    // 文件名预算 64：超长只回 basename 的截断形态（保留扩展名），不是"照搬全名"
    expect(params.longName.length).toBeLessThanOrEqual(64)
    expect(params.longName.endsWith('.xlsx')).toBe(true)
  })
})

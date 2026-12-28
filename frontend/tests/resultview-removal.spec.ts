import {describe, expect, it} from 'vitest'
import {existsSync} from 'node:fs'
import {dirname, resolve} from 'node:path'
import {fileURLToPath} from 'node:url'

const frontendRoot = resolve(dirname(fileURLToPath(import.meta.url)), '..')

describe('ResultView 空壳协议已整域删除', () => {
  it('renderer 目录、结果视图类型与工具函数都不存在', () => {
    expect(existsSync(resolve(frontendRoot, 'src/components/AiPanel/resultview'))).toBe(false)
    expect(existsSync(resolve(frontendRoot, 'src/types/resultview.ts'))).toBe(false)
    expect(existsSync(resolve(frontendRoot, 'src/utils/resultview.ts'))).toBe(false)
  })
})

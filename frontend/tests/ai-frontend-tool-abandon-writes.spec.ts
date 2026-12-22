/**
 * 前端工具「作废后零写」回归锁（2026-10-29）。
 *
 * `UiEventLifetime.abandoned` 原先只在契约层 `dispatchUiEvent` 内被读到：页面能力 handler
 * （路由 2 / 4：selectDefs / nextStep / filterLaunch …）与登记执行器（路由 1）**收不到**
 * 这个标记。于是预算到点（回灌已发"超时"）或用户点了停止之后，被抛弃的续体仍会在下一次
 * await 之后写工作区 / 步骤 / 选中集 —— 面板出现"已超时又报同步"，下一轮上下文带着一条
 * 模型并未确认的动作。
 *
 * 本文件锁三件事：
 * 1. 页面 handler 收到 lifetime（第二参数），超时后续体不再写工作区；
 * 2. 登记执行器同样收到 lifetime；
 * 3. 停止（`stop()`）让**在途**工具立即作废（不是只停"后续界面动词"）；
 * 并保留两条对照：未作废时照常写；直调（无 lifetime）行为不变。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { useAiStore } from '@/stores/ai'
import { registerPageHandler, unregisterPageHandler, useWorkspaceStore } from '@/stores/workspace'
import {
  executeFrontendTool,
  registerFrontendToolExecutor,
  unregisterFrontendToolExecutor
} from '@/utils/frontend-tools'
import { leaveExcelEditor, registerExcelAiTools, type ExcelAiHost } from '@/utils/excel-ai-tools'
import type { ActiveSheetRef } from '@/types/excel-ai'
import type { FixtureSheet } from './excel-remediation-fixtures'
import { buildStructure, readTableRange, sheetColCount } from './excel-remediation-fixtures'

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

let release: () => void
let gate: Promise<void>
let entered: () => void
let enterGate: Promise<void>

beforeEach(() => {
  sessionStorage.clear()
  setActivePinia(createPinia())
  useWorkspaceStore().enterPage({ pageId: 'export', page: 'export', taskType: 'EXPORT', step: 'EXPORT', taskId: 7 })
  gate = new Promise<void>((resolve) => {
    release = resolve
  })
  enterGate = new Promise<void>((resolve) => {
    entered = resolve
  })
  api.cancel.mockResolvedValue({})
})

afterEach(() => {
  vi.useRealTimers()
  unregisterPageHandler('probe.write-after-await')
  unregisterFrontendToolExecutor('download_export_files')
})

describe('R1 页面 handler：预算到点后的续体不得再写工作区', () => {
  it('超时已回灌后，handler 在下一次 await 之后写入被 lifetime 拦下（工作区零变）', async () => {
    vi.useFakeTimers()
    registerPageHandler('probe.write-after-await', async (_payload, lifetime) => {
      entered()
      await gate
      if (lifetime?.abandoned === true) {
        return { ok: false, reason: '前端工具预算已到点：本次未写入工作区' }
      }
      useWorkspaceStore().setSelectedDefs(['LEAK'])
      return '写入完成'
    })

    const pending = executeFrontendTool({ name: 'probe.write-after-await', args: {}, budgetMs: 10 })
    await enterGate
    await vi.advanceTimersByTimeAsync(20)
    const execution = await pending
    expect(execution.outcome).toBe('timeout')

    release()
    await vi.advanceTimersByTimeAsync(0)

    const workspace = useWorkspaceStore()
    expect(workspace.selectedDefs).toEqual([])
    expect(workspace.recentActions.some((action) => action.summary.includes('LEAK'))).toBe(false)
  })

  it('对照：未作废时同一 handler 照常写入（不是把写入口整体关掉）', async () => {
    registerPageHandler('probe.write-after-await', async (_payload, lifetime) => {
      entered()
      await gate
      if (lifetime?.abandoned === true) {
        return { ok: false, reason: '前端工具预算已到点：本次未写入工作区' }
      }
      useWorkspaceStore().setSelectedDefs(['OK'])
      return '写入完成'
    })

    const pending = executeFrontendTool({ name: 'probe.write-after-await', args: {}, budgetMs: 5_000 })
    await enterGate
    release()
    const execution = await pending

    expect(execution.outcome).toBe('ok')
    expect(useWorkspaceStore().selectedDefs).toEqual(['OK'])
  })

  it('反向：page handler 直调（无 lifetime）行为不变', async () => {
    registerPageHandler('probe.write-after-await', async (payload, lifetime) => {
      expect(payload.defCode).toBe('DEMO')
      expect(lifetime).toBeUndefined()
      useWorkspaceStore().setSelectedDefs(['DIRECT'])
      return '直调完成'
    })

    const { getPageHandler } = await import('@/stores/workspace')
    const reply = await getPageHandler('probe.write-after-await')?.({ defCode: 'DEMO' })

    expect(reply).toBe('直调完成')
    expect(useWorkspaceStore().selectedDefs).toEqual(['DIRECT'])
  })
})

describe('R2 登记执行器：同样收到 lifetime', () => {
  it('执行器 await 期间预算到点 ⇒ 续体不再写工作区', async () => {
    vi.useFakeTimers()
    registerFrontendToolExecutor('download_export_files', async (_call, lifetime) => {
      entered()
      await gate
      if (lifetime?.abandoned === true) {
        return { ok: false, outcome: 'failed', availability: 'degraded', result: '已作废' }
      }
      useWorkspaceStore().setImportMode('MERGE')
      return '执行器写入完成'
    })

    const pending = executeFrontendTool({
      name: 'download_export_files',
      args: { taskId: 7, defCodes: ['DEMO'] },
      budgetMs: 10
    })
    await enterGate
    await vi.advanceTimersByTimeAsync(20)
    const execution = await pending
    // 下载类超时按既有口径落 `unknown`（副作用可能已发生）；本用例只关心"续体零写"
    expect(execution.outcome).toBe('unknown')

    release()
    await vi.advanceTimersByTimeAsync(0)

    expect(useWorkspaceStore().importMode).toBeNull()
  })
})

describe('R3 停止：在途工具立即作废（不是只停后续动作）', () => {
  it('stop() 后在途 handler 恢复执行也不写工作区/选中集', async () => {
    registerPageHandler('probe.write-after-await', async (_payload, lifetime) => {
      entered()
      await gate
      if (lifetime?.abandoned === true) {
        return { ok: false, reason: '前端工具预算已到点：本次未写入工作区' }
      }
      useWorkspaceStore().setSelectedDefs(['AFTER-STOP'])
      return '写入完成'
    })

    const store = useAiStore()
    store.$patch({ loading: true, activeRunId: 'run-1' })
    const pending = executeFrontendTool({ name: 'probe.write-after-await', args: {}, budgetMs: 5_000 })
    await enterGate

    await store.stop()
    release()
    await pending

    expect(useWorkspaceStore().selectedDefs).toEqual([])
  })
})

function makeExcelHost(hooks: {
  onContentVersion?: (calls: number) => void
  onWrite?: (calls: number) => void
} = {}) {
  const table: FixtureSheet = {sheetName: 'Sheet1', sheetIndex: 0, headers: ['name', 'code'], rows: [['Alpha', 'A-1'], ['Beta', 'B-1']]}
  const state = {
    table,
    active: { sheetName: 'Sheet1', sheetIndex: 0 } as ActiveSheetRef,
    version: 1,
    writes: [] as Array<{ row: number; col: number; value: unknown }>
  }
  let versionReads = 0
  let writeCalls = 0
  const host: ExcelAiHost = {
    workbooks: () => [{ workbookId: '7:DEMO', defCode: 'DEMO', name: '演示配置' }],
    currentWorkbookId: () => '7:DEMO',
    workbookName: () => '演示配置',
    workbookInstanceId: () => 'wb-1',
    loadGeneration: () => 1,
    contentVersion: () => {
      versionReads += 1
      hooks.onContentVersion?.(versionReads)
      return state.version
    },
    activeSheet: () => state.active,
    structure: () => buildStructure([state.table], 0),
    readRange: (sheetRef, range, target) => {
      if (sheetRef.sheetIndex !== 0 || sheetRef.sheetName !== state.table.sheetName) {
        return null
      }
      if (range.row < 0 || range.col < 0 || range.rowCount < 1 || range.colCount < 1
        || range.row + range.rowCount > state.table.rows.length
        || range.col + range.colCount > sheetColCount(state.table)) {
        return null
      }
      return readTableRange(state.table, range, target)
    },
    navigateToWorkbook: async () => undefined,
    selectSheet: async (ref) => {
      state.active = {...ref}
      return true
    },
    selectRange: () => true,
    writeCells: (updates) => {
      writeCalls += 1
      state.writes.push(...updates.map((update) => ({ ...update })))
      const applied: typeof updates = []
      for (const update of updates) {
        const row = state.table.rows[update.row] ?? []
        row[update.col] = String(update.value)
        state.table.rows[update.row] = row
        applied.push(update)
      }
      if (applied.length > 0) {
        state.version += 1
      }
      hooks.onWrite?.(writeCalls)
      return { applied }
    }
  }
  return { host, state }
}

const REPLACE_ARGS = { workbookId: '7:DEMO', searchString: 'Alpha', replacement: 'Gamma' }
const CLEAN_LEAVE = {
  uploading: false,
  locked: false,
  dirty: false,
  busy: false,
  save: async () => true
}

describe('R4 Excel 写入工具：批准交接后的停止/离页/超时/迟到续体', () => {
  beforeEach(() => {
    useWorkspaceStore().enterPage({ pageId: 'excel-editor', page: 'excel-editor', taskId: 7 })
  })

  it('批准交接后在途停止：续体不再写单元格（executor 零写、无 plan）', async () => {
    const store = useAiStore()
    store.$patch({ loading: true, activeRunId: 'run-1' })
    let stopPromise: Promise<void> | null = null
    const { host, state } = makeExcelHost({
      onContentVersion: (calls) => {
        if (calls === 1) {
          stopPromise = store.stop()
        }
      }
    })
    const session = registerExcelAiTools(host)
    try {
      const execution = await executeFrontendTool({ name: 'excel_replace', args: REPLACE_ARGS, budgetMs: 5_000 })
      const parsed = JSON.parse(execution.result) as Record<string, unknown>

      expect(parsed.status).toBe('rejected')
      expect(state.writes).toEqual([])
      expect(state.table.rows[0][0]).toBe('Alpha')
      expect(session.store.canUndo()).toBe(false)
      expect(store.lastRoundOutcome).toBe('cancelled')
      await stopPromise
    } finally {
      session.dispose()
    }
  })

  it('离页（leaveExcelEditor → dispose）后迟到请求不写；执行中离页也零写', async () => {
    const { host: lateHost, state: lateState } = makeExcelHost()
    const lateSession = registerExcelAiTools(lateHost)
    expect(await leaveExcelEditor(CLEAN_LEAVE, lateSession.dispose)).toBe(true)
    const late = await executeFrontendTool({ name: 'excel_replace', args: REPLACE_ARGS, budgetMs: 5_000 })
    expect(late.outcome).toBe('failed')
    expect(late.availability).toBe('degraded')
    expect(late.result).toContain('当前不可用')
    expect(lateState.writes).toEqual([])
    expect(lateState.table.rows[0][0]).toBe('Alpha')

    let session: ReturnType<typeof registerExcelAiTools> | null = null
    const { host, state } = makeExcelHost({
      onContentVersion: (calls) => {
        if (calls === 1) {
          void leaveExcelEditor(CLEAN_LEAVE, () => session?.dispose())
        }
      }
    })
    session = registerExcelAiTools(host)
    try {
      const mid = await executeFrontendTool({ name: 'excel_replace', args: REPLACE_ARGS, budgetMs: 5_000 })
      const parsed = JSON.parse(mid.result) as Record<string, unknown>
      expect(parsed.status).toBe('rejected')
      expect(state.writes).toEqual([])
      expect(state.table.rows[0][0]).toBe('Alpha')
    } finally {
      session?.dispose()
    }
  })

  it('交接帧已过期（执行期限已到）：timeout 且零写、不启动执行器', async () => {
    const { host, state } = makeExcelHost()
    const session = registerExcelAiTools(host)
    try {
      const execution = await executeFrontendTool({
        name: 'excel_replace',
        args: REPLACE_ARGS,
        budgetMs: 5_000,
        expiresAt: Date.now() - 1_000
      })

      expect(execution.outcome).toBe('timeout')
      expect(execution.code).toBe('UI_BUDGET_EXHAUSTED')
      expect(execution.result).toContain('执行期限已到，本次未启动执行器')
      expect(state.writes).toEqual([])
      expect(state.table.rows[0][0]).toBe('Alpha')
      expect(session.store.canUndo()).toBe(false)
    } finally {
      session.dispose()
    }
  })

  it('迟到续体：撤销多步时停止，已执行步骤保留、后续计划步骤不再落笔', async () => {
    const store = useAiStore()
    let armed = false
    let stopPromise: Promise<void> | null = null
    const { host, state } = makeExcelHost({
      onWrite: (calls) => {
        if (armed && calls === 3) {
          stopPromise = store.stop()
        }
      }
    })
    const session = registerExcelAiTools(host)
    try {
      const first = await executeFrontendTool({ name: 'excel_replace', args: REPLACE_ARGS, budgetMs: 5_000 })
      const second = await executeFrontendTool({
        name: 'excel_replace',
        args: { workbookId: '7:DEMO', searchString: 'Beta', replacement: 'Delta' },
        budgetMs: 5_000
      })
      expect(JSON.parse(first.result).status).toBe('succeeded')
      expect(JSON.parse(second.result).status).toBe('succeeded')
      expect(state.table.rows).toEqual([['Gamma', 'A-1'], ['Delta', 'B-1']])
      expect(state.writes).toHaveLength(2)

      store.$patch({ loading: true, activeRunId: 'run-1' })
      armed = true
      const undo = await executeFrontendTool({
        name: 'excel_history',
        args: { action: 'UNDO', steps: 2 },
        budgetMs: 5_000
      })
      const parsed = JSON.parse(undo.result) as Record<string, unknown>

      expect(parsed.status).toBe('rejected')
      expect(parsed.appliedSteps).toBe(1)
      expect(state.table.rows).toEqual([['Gamma', 'A-1'], ['Beta', 'B-1']])
      expect(state.writes).toHaveLength(3)
      expect(session.store.canUndo()).toBe(true)
      await stopPromise
    } finally {
      session.dispose()
    }
  })
})

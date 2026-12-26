/**
 * Overdesign removal（Task 2）删除契约：无生产消费者的建议规则、测试独占快照面、
 * 死发布 watcher、不可达工作区动作尾支与无 P 类工具的 AI 勾选门必须保持不存在，
 * 同时活跃入口不得被误删。
 */
import { describe, expect, it } from 'vitest'
import { existsSync, readFileSync, readdirSync, statSync } from 'node:fs'
import { join, relative } from 'node:path'
import { createPinia, setActivePinia } from 'pinia'
import * as aiDomTools from '@/utils/ai-dom-tools'
import * as aiRegions from '@/utils/ai-regions'
import { useAiStore } from '@/stores/ai'
import { useTaskStore } from '@/stores/task'
import zhCN from '@/locales/zh-CN.json'
import enUS from '@/locales/en-US.json'

const SRC_ROOT = join(process.cwd(), 'src')

function walk(dir: string): string[] {
  const out: string[] = []
  for (const name of readdirSync(dir)) {
    const full = join(dir, name)
    if (statSync(full).isDirectory()) {
      out.push(...walk(full))
    } else if (name.endsWith('.vue') || name.endsWith('.ts')) {
      out.push(full)
    }
  }
  return out
}

function readSrc(path: string): string {
  return readFileSync(join(SRC_ROOT, path), 'utf8')
}

const SOURCES = walk(SRC_ROOT).map((path) => ({
  path: relative(SRC_ROOT, path).split('\\').join('/'),
  text: readFileSync(path, 'utf8')
}))

function sourcesContaining(marker: string): string[] {
  return SOURCES.filter((file) => file.text.includes(marker)).map((file) => file.path)
}

describe('Overdesign removal · 死模块与状态不再存在于生产源码', () => {
  it('ai-suggestions 模块已删除，buildFollowups 与 followupReady 无生产引用', () => {
    expect(existsSync(join(SRC_ROOT, 'utils/ai-suggestions.ts'))).toBe(false)
    expect(sourcesContaining('buildFollowups')).toEqual([])
    expect(sourcesContaining('followupReady')).toEqual([])
    expect(sourcesContaining('ai-suggestions')).toEqual([])
  })

  it('ai-dom-tools 不再暴露测试独占快照/裁剪/文本/可见性/快照闸面', () => {
    const text = readSrc('utils/ai-dom-tools.ts')
    expect(text).not.toMatch(/export\s+(?:function|interface|const)\s+(?:aiSnapshot|capUiSnapshot|collectRegionText|isElementVisibleForAi|isRefSnapshotted|UiTextSection|UI_SNAPSHOT_)/)
    expect(text).not.toContain('snapshotCache')
    expect(text).not.toContain('snapshotRefs')
    expect('aiSnapshot' in aiDomTools).toBe(false)
    expect('capUiSnapshot' in aiDomTools).toBe(false)
    expect('collectRegionText' in aiDomTools).toBe(false)
    expect('isElementVisibleForAi' in aiDomTools).toBe(false)
    expect('isRefSnapshotted' in aiDomTools).toBe(false)
  })

  it('ai-regions 不再保留测试独占 ref 审计面，活跃区域注册子集保留', () => {
    const text = readSrc('utils/ai-regions.ts')
    expect(text).not.toContain('auditAiRegions')
    expect(text).not.toContain('warnAiRegionAudit')
    expect(text).not.toContain('AiRegionAudit')
    expect(text).not.toContain('warnedAuditKeys')
    expect(typeof aiRegions.registerAiRegion).toBe('function')
    expect(typeof aiRegions.listAiRegions).toBe('function')
    expect(typeof aiRegions.currentAiEpoch).toBe('function')
    expect(typeof aiRegions.resolveAiRef).toBe('function')
  })

  it('上传高亮与交接所需的 DOM 子集保留', () => {
    const text = readSrc('utils/ai-dom-tools.ts')
    expect(text).toContain('export function currentUiDomVersion')
    expect(text).toContain('export function currentUiContext')
    expect(text).toContain('function checkFences')
    expect(text).toContain('export function aiHighlight')
    expect(text).toContain('export function clearUiHighlights')
    expect(text).toContain('export function validateUploadArgs')
    expect(text).toContain('export function requestFilePicker')
    expect(text).toContain('export function uploadFileNameOf')
    expect(text).toContain('export function canUseFilePicker')
    expect(text).toContain('export function beginUiTurn')
    expect(text).toContain('export function abortUiOperations')
  })

  it('stores/task.ts 不再保留死发布 watcher，共享 watchJob 不在 store 内', () => {
    const text = readSrc('stores/task.ts')
    expect(text).not.toContain('watchPublishOutcome')
    expect(text).not.toContain('applyPublishOutcome')
    expect(text).not.toContain('PUBLISH_WATCH_WALL_CLOCK_MS')
    expect(text).not.toContain('formatPublishConflictSummary')
    expect(text).not.toContain('publishWatchers')
    expect(text).not.toContain("from '@/utils/job-watch'")
  })

  it('frontend-tools 仅保留唯一的 navigate_to 动作定义，不再有不可达通用尾支', () => {
    const text = readSrc('utils/frontend-tools.ts')
    expect(text).not.toContain('workspaceActionGate')
    expect(text).not.toContain('stepMismatchHint')
    expect(text).not.toContain('handlerNames')
    expect(text).not.toContain('toUiEvent?:')
    expect(text).not.toContain('action.toUiEvent')
    expect(text).not.toContain('allowPages')
    expect(text).not.toContain('allowSteps')
    expect(text).toContain('function toUiEvent')
    expect(text).toContain('WORKSPACE_ACTION_REQUIRED_ARGS')
    expect(text).toContain('function runNavigateTo')
    expect(text).toContain('WORKSPACE_ACTIONS')
  })

  it('A9 irreversible 透传面与 AI gateAcks 勾选门全链移除', () => {
    for (const path of ['types/sse.ts', 'types/ai.ts', 'utils/parts.ts', 'stores/ai.ts', 'components/AiPanel/AiPanel.vue']) {
      expect(readSrc(path), path).not.toContain('irreversible')
    }
    const store = readSrc('stores/ai.ts')
    expect(store).not.toContain('gateAck')
    expect(store).not.toContain('gateAcks')
    expect(store).not.toContain('ai.notice.ackRequired')
    const panel = readSrc('components/AiPanel/AiPanel.vue')
    expect(panel).not.toContain('gateAck')
    expect(panel).not.toContain('gate-ack')
    expect(panel).not.toContain('ai.hitl.ackHint')
    expect(panel).not.toContain('ai.hitl.irreversible')
    expect(panel).not.toContain('ai.hitl.action')
  })

  it('人工不可逆确认链 confirm-irreversible.ts 保留', () => {
    expect(existsSync(join(SRC_ROOT, 'utils/confirm-irreversible.ts'))).toBe(true)
  })
})

describe('Overdesign removal · 状态与文案契约', () => {
  it('AI store 不再有 followupReady/gateAcks 状态，task store 不再有死发布 watcher 动作', () => {
    setActivePinia(createPinia())
    const aiStore = useAiStore()
    const taskStore = useTaskStore()
    expect('followupReady' in aiStore.$state).toBe(false)
    expect('gateAcks' in aiStore.$state).toBe(false)
    expect('watchPublishOutcome' in taskStore).toBe(false)
    expect('applyPublishOutcome' in taskStore).toBe(false)
  })

  it('中英文 dead 文案已清理，活跃空态 chips 与人工确认文案保留', () => {
    for (const locale of [zhCN, enUS] as Array<Record<string, any>>) {
      const ai = locale.ai
      expect(ai.notice.ackRequired).toBeUndefined()
      expect(ai.hitl.ackHint).toBeUndefined()
      expect(ai.hitl.irreversible).toBeUndefined()
      expect(ai.hitl.action).toBeUndefined()
      expect(ai.hitl.createTaskConsequence).toBeTruthy()
      expect(ai.suggestions.ariaLabel).toBeUndefined()
      expect(ai.suggestions.sendAria).toBeUndefined()
      expect(ai.suggestions.listDefs).toBeUndefined()
      expect(ai.suggestions.workspaceState).toBeUndefined()
      expect(ai.suggestions.taskProgress).toBeUndefined()
      expect(ai.suggestions.startExport).toBeUndefined()
      expect(ai.suggestions.newExportTask).toBeUndefined()
      for (const key of [
        'fillAria', 'fillNote',
        'listDefsTitle', 'listDefsPrompt', 'listDefsHint',
        'createTaskTitle', 'createTaskPrompt', 'createTaskHint',
        'createImportTaskTitle', 'createImportTaskPrompt', 'createImportTaskHint',
        'knowledgeQaTitle', 'knowledgeQaPrompt', 'knowledgeQaHint'
      ]) {
        expect(ai.suggestions[key], key).toBeTruthy()
      }
    }
  })

  it('导入快捷项中英文六项文案精确等于定稿', () => {
    const zh = (zhCN as Record<string, any>).ai.suggestions
    const en = (enUS as Record<string, any>).ai.suggestions
    expect(zh.createImportTaskTitle).toBe('导入任务创建')
    expect(zh.createImportTaskPrompt).toBe('创建导入配置任务')
    expect(zh.createImportTaskHint).toBe('确认创建后，再选择配置并上传文件')
    expect(en.createImportTaskTitle).toBe('Import task creation')
    expect(en.createImportTaskPrompt).toBe('Create an import configuration task')
    expect(en.createImportTaskHint).toBe('Confirm creation, then choose configurations and upload a file')
  })
})

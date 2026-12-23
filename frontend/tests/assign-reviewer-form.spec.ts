import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import FormRenderer from '@/components/AiPanel/FormRenderer.vue'
import {
  ASSIGN_REVIEWER_FORM_PURPOSE,
  parseFormSchema,
  type FormSpec
} from '@/types/form-schema'
import { useAiStore } from '@/stores/ai'
import { ApiError } from '@/api/http'
import { formDraftKey } from '@/utils/form-draft'
import type { AiRunCurrent, AiRunCurrentEntry, ToolPart } from '@/types/ai'
import { installIdentityFixture } from './ai-identity-fixture'

const api = vi.hoisted(() => ({
  health: vi.fn(),
  history: vi.fn(),
  runsCurrent: vi.fn(),
  getContext: vi.fn(),
  reattachRun: vi.fn(),
  frontendToolResult: vi.fn(),
  chat: vi.fn(),
  confirm: vi.fn(),
  cancel: vi.fn(),
  deleteHistory: vi.fn()
}))
vi.mock('@/api/ai', () => ({aiApi: api}))

const SESSION = 'sess-assign-reviewer'

const ENRICHED = {
  reviewerId: '102',
  reviewerName: '复核人02',
  currentStep: 'REVIEW',
  reviewStatus: 'PENDING_REVIEW'
}

function assignArgs(options = '[{"value":"102","label":"复核人02"},{"value":"103","label":"复核人03"}]'): string {
  return JSON.stringify({
    form: {
      purpose: ASSIGN_REVIEWER_FORM_PURPOSE,
      title: '提交复核',
      fields: [{
        key: 'reviewerId',
        label: '审核人',
        type: 'single_select',
        required: true,
        options: JSON.parse(options)
      }]
    }
  })
}

function assignSchema(options = [{value: '102', label: '复核人02'}, {value: '103', label: '复核人03'}]): FormSpec {
  return {
    purpose: ASSIGN_REVIEWER_FORM_PURPOSE,
    title: '提交复核',
    fields: [{
      key: 'reviewerId',
      label: '审核人',
      type: 'single_select',
      required: true,
      options
    }]
  }
}

function rejectionStorageKey(toolCallId: string): string {
  return `${formDraftKey(toolCallId)}.rejected`
}

function businessRejection(): ApiError {
  return new ApiError('Submitter must not assign themselves', 400, 'REVIEWER_SELF_NOT_ALLOWED', {
    code: 'REVIEWER_SELF_NOT_ALLOWED',
    message: 'Submitter must not assign themselves as reviewer',
    reasons: ['Submitter must not assign themselves as reviewer'],
    issues: [
      {key: 'reviewerId', code: 'REVIEWER_SELF_NOT_ALLOWED',
        message: 'Submitter must not assign themselves as reviewer'},
      {key: '', code: 'REVIEWER_SELF_NOT_ALLOWED',
        message: 'Submitter must not assign themselves as reviewer'}
    ],
    retryable: false,
    status: 'PENDING',
    accepted: false
  })
}

function findPart(store: ReturnType<typeof useAiStore>, toolCallId: string): ToolPart | null {
  const hit = store.messages
      .flatMap((message) => message.parts)
      .find((part): part is ToolPart => part.kind === 'tool' && part.toolCallId === toolCallId)
  return hit ?? null
}

function armAssignForm(store: ReturnType<typeof useAiStore>, toolCallId = 'gf-review-1', args = assignArgs()): void {
  store.sessionId = SESSION
  store.handleFrame({type: 'start', runId: 'run-1', sessionId: SESSION, seq: '1'})
  store.appendAssistantMessage()
  store.handleFrame({
    type: 'frontend_tool_request',
    toolCallId,
    name: 'generative_form',
    args,
    timeoutSeconds: 120,
    runId: 'run-1',
    seq: '2'
  })
}

describe('ASSIGN_REVIEWER schema', () => {
  it('parses single reviewerId single_select required form with optional empty options', () => {
    const spec = parseFormSchema(JSON.parse(assignArgs()).form)
    expect(spec).not.toBeNull()
    expect(spec?.purpose).toBe('ASSIGN_REVIEWER')
    expect(spec?.fields).toHaveLength(1)
    expect(spec?.fields[0]).toMatchObject({key: 'reviewerId', type: 'single_select', required: true})
    expect(spec?.fields[0]?.options?.map((option) => option.value)).toEqual(['102', '103'])

    const empty = parseFormSchema(JSON.parse(assignArgs('[]')).form)
    expect(empty?.fields[0]?.options).toEqual([])
  })

  it('rejects extra fields, wrong type, defaultValue, display snapshot and other purposes', () => {
    const base = JSON.parse(assignArgs()).form
    expect(parseFormSchema({...base, fields: [{...base.fields[0], defaultValue: '102'}]})).toBeNull()
    expect(parseFormSchema({...base, fields: [{...base.fields[0], type: 'multi_select'}]})).toBeNull()
    expect(parseFormSchema({...base, fields: [{...base.fields[0], required: false}]})).toBeNull()
    expect(parseFormSchema({...base, fields: [base.fields[0], {...base.fields[0], key: 'other'}]})).toBeNull()
    expect(parseFormSchema({...base, definitionDisplaySnapshot: []})).toBeNull()
    expect(parseFormSchema({...base, purpose: 'SELECT_DEFINITIONS'})).toBeNull()
  })
})

describe('FormRenderer ASSIGN_REVIEWER 单选', () => {
  it('renders single select options and submits only reviewerId', async () => {
    const wrapper = mount(FormRenderer, {
      props: {
        schema: assignSchema(),
        submitting: false,
        error: null,
        toolCallId: 'gf-review-1'
      },
      global: {plugins: [ElementPlus]}
    })
    const select = wrapper.get('[data-testid="gf-field-gf-review-1-reviewerId"]')
    expect((select.element as HTMLSelectElement).disabled).toBe(false)
    await select.setValue('102')
    await wrapper.get('[data-testid="gf-submit"]').trigger('click')
    expect(wrapper.emitted('submit')).toEqual([[{reviewerId: '102'}]])
  })

  it('empty candidates show hint, disable submit/select while cancel remains available', async () => {
    const wrapper = mount(FormRenderer, {
      props: {
        schema: assignSchema([]),
        submitting: false,
        error: null,
        toolCallId: 'gf-review-empty'
      },
      global: {plugins: [ElementPlus]}
    })
    expect(wrapper.get('[data-testid="gf-reviewer-empty"]').text()).toContain('暂无可选复核人')
    expect((wrapper.get('[data-testid="gf-field-gf-review-empty-reviewerId"]').element as HTMLSelectElement).disabled).toBe(true)
    expect((wrapper.get('[data-testid="gf-submit"]').element as HTMLButtonElement).disabled).toBe(true)
    const cancel = wrapper.get('[data-testid="gf-cancel"]')
    expect((cancel.element as HTMLButtonElement).disabled).toBe(false)
    await cancel.trigger('click')
    expect(wrapper.emitted('cancel')).toHaveLength(1)
    expect(wrapper.emitted('submit')).toBeUndefined()
  })

  it('readonly history restores submitted reviewerId, reviewerName, currentStep and reviewStatus', async () => {
    const wrapper = mount(FormRenderer, {
      props: {
        schema: assignSchema(),
        readonly: true,
        submitting: false,
        error: null,
        initialValues: ENRICHED,
        toolCallId: 'gf-review-readonly'
      },
      global: {plugins: [ElementPlus]}
    })
    await flushPromises()
    const select = wrapper.get('[data-testid="gf-field-gf-review-readonly-reviewerId"]').element as HTMLSelectElement
    expect(select.value).toBe('102')
    expect(wrapper.get('[data-testid="gf-review-fact-reviewerName"]').text()).toBe('复核人02')
    expect(wrapper.get('[data-testid="gf-review-fact-currentStep"]').text()).toBe('复核确认')
    expect(wrapper.get('[data-testid="gf-review-fact-reviewStatus"]').text()).toBe('待复核')
    expect(wrapper.find('[data-testid="gf-submit"]').exists()).toBe(false)
  })

  it('rejected status hides submit and keeps cancel available even without field errors', async () => {
    const wrapper = mount(FormRenderer, {
      props: {
        schema: assignSchema(),
        submitting: false,
        error: '复核请求已被拒绝',
        fieldErrors: [],
        rejected: true,
        toolCallId: 'gf-review-rejected'
      },
      global: {plugins: [ElementPlus]}
    })
    expect(wrapper.find('[data-testid="gf-submit"]').exists()).toBe(false)
    expect(wrapper.text()).toContain('该表单已无法继续提交')
    const cancel = wrapper.get('[data-testid="gf-cancel"]')
    expect((cancel.element as HTMLButtonElement).disabled).toBe(false)
  })
})

describe('AI store ASSIGN_REVIEWER pending/提交中/submitted/刷新恢复', () => {
  beforeEach(() => {
    sessionStorage.clear()
    setActivePinia(createPinia())
    for (const fn of Object.values(api)) {
      fn.mockReset()
    }
    api.health.mockResolvedValue({available: true, code: 'AI_AVAILABLE', model: 'm', baseUrl: 'b'})
    api.history.mockResolvedValue({sessionId: SESSION, count: 0, messages: []})
    api.runsCurrent.mockResolvedValue({
      found: false,
      runId: null,
      snapshotStatus: null,
      pendingEntries: [],
      unresolvedExternal: [],
      awaitingExternal: false,
      archiveMaxSeq: '0'
    } as AiRunCurrent)
    api.reattachRun.mockImplementation(() => new Promise(() => {}))
    api.getContext.mockResolvedValue({
      sessionId: SESSION,
      model: 'm',
      turnNo: 0,
      measuredAtMs: null,
      limitTokens: 128000,
      usedTokens: 0,
      percent: null,
      source: 'none',
      estimated: false,
      breakdown: [],
      compaction: {level: 'none', compactedTurns: 0, lostTokens: 0, lastAtMs: null, reason: null, circuit: 'closed', fuseFails: 0}
    })
    api.frontendToolResult.mockResolvedValue({accepted: true})
    installIdentityFixture()
  })

  afterEach(() => {
    sessionStorage.clear()
  })

  it('pending assignment form restores from pending snapshot as reviewer single select', () => {
    const store = useAiStore()
    store.sessionId = SESSION
    const entry: AiRunCurrentEntry = {
      toolCallId: 'gf-review-restore',
      entryStatus: 'PENDING',
      kind: 'FRONTEND',
      name: 'generative_form',
      arguments: assignArgs(),
      req: true,
      batchIndex: 0
    }
    store.rebuildPendingCard(entry, 'run-1')

    expect(store.activeForm?.toolCallId).toBe('gf-review-restore')
    expect(store.activeForm?.form.purpose).toBe(ASSIGN_REVIEWER_FORM_PURPOSE)
    expect(store.activeForm?.form.fields[0]?.type).toBe('single_select')
    expect(store.activeForm?.form.fields[0]?.options?.map((option) => option.value)).toEqual(['102', '103'])
    expect(findPart(store, 'gf-review-restore')?.requiresAction).toBe(true)
  })

  it('submit writes enriched submittedValues with reviewerName, currentStep and reviewStatus', async () => {
    const store = useAiStore()
    armAssignForm(store)
    expect(store.activeForm?.status).toBe('filling')

    await store.submitGenerativeForm({reviewerId: '102'})

    expect(api.frontendToolResult).toHaveBeenCalledWith(
        expect.objectContaining({toolCallId: 'gf-review-1', result: '{"reviewerId":"102"}', outcome: 'ok'}),
        expect.any(Object))
    expect(store.activeForm?.status).toBe('submitted')
    expect(findPart(store, 'gf-review-1')?.submittedValues).toEqual(ENRICHED)
  })

  it('business rejection marks form rejected with real error and does not write submittedValues', async () => {
    const store = useAiStore()
    armAssignForm(store)
    api.frontendToolResult.mockRejectedValue(businessRejection())

    await store.submitGenerativeForm({reviewerId: '102'})

    expect(store.activeForm?.status).toBe('rejected')
    expect(store.activeForm?.fieldErrors).toEqual([
      expect.objectContaining({key: 'reviewerId', code: 'REVIEWER_SELF_NOT_ALLOWED'})
    ])
    expect(store.activeForm?.error).toContain('must not assign themselves')
    expect(findPart(store, 'gf-review-1')?.submittedValues).toBeUndefined()
  })

  it('business rejection survives refresh without restoring submit and cancel remains available', async () => {
    const store = useAiStore()
    armAssignForm(store)
    store.updateFormDraft({reviewerId: '102'})
    api.frontendToolResult.mockRejectedValue(businessRejection())

    await store.submitGenerativeForm({reviewerId: '102'})

    expect(store.activeForm?.status).toBe('rejected')
    expect(sessionStorage.getItem(rejectionStorageKey('gf-review-1'))).not.toBeNull()
    expect(sessionStorage.getItem(formDraftKey('gf-review-1'))).toContain('102')

    setActivePinia(createPinia())
    const refreshed = useAiStore()
    refreshed.sessionId = SESSION
    refreshed.rebuildPendingCard({
      toolCallId: 'gf-review-1',
      entryStatus: 'PENDING',
      kind: 'FRONTEND',
      name: 'generative_form',
      arguments: assignArgs(),
      req: true,
      batchIndex: 0
    } as AiRunCurrentEntry, 'run-1')

    expect(refreshed.activeForm?.status).toBe('rejected')
    expect(refreshed.activeForm?.fieldErrors).toEqual([
      expect.objectContaining({key: 'reviewerId', code: 'REVIEWER_SELF_NOT_ALLOWED'})
    ])
    expect(refreshed.activeForm?.error).toContain('must not assign themselves')
    expect(refreshed.activeForm?.values).toEqual({reviewerId: '102'})

    const wrapper = mount(FormRenderer, {
      props: {
        schema: refreshed.activeForm!.form,
        submitting: false,
        error: refreshed.activeForm!.error,
        fieldErrors: refreshed.activeForm!.fieldErrors,
        rejected: refreshed.activeForm!.status === 'rejected',
        initialValues: refreshed.activeForm!.values,
        toolCallId: 'gf-review-1'
      },
      global: {plugins: [ElementPlus]}
    })
    expect(wrapper.find('[data-testid="gf-submit"]').exists()).toBe(false)
    expect(wrapper.text()).toContain('该表单已无法继续提交')
    const cancel = wrapper.get('[data-testid="gf-cancel"]')
    expect((cancel.element as HTMLButtonElement).disabled).toBe(false)
  })

  it('reconcile unconfirmed keeps rejected state instead of resetting to filling', async () => {
    const store = useAiStore()
    armAssignForm(store)
    store.updateFormDraft({reviewerId: '102'})
    api.frontendToolResult.mockRejectedValue(businessRejection())

    await store.submitGenerativeForm({reviewerId: '102'})
    expect(store.activeForm?.status).toBe('rejected')

    store.reconcileUnconfirmedGenerativeForm('gf-review-1')

    expect(store.activeForm?.status).toBe('rejected')
    expect(store.activeForm?.fieldErrors).toEqual([
      expect.objectContaining({key: 'reviewerId', code: 'REVIEWER_SELF_NOT_ALLOWED'})
    ])
    expect(store.activeForm?.error).toContain('must not assign themselves')
  })

  it('cancel from rejected state clears rejection marker and draft', async () => {
    const store = useAiStore()
    armAssignForm(store)
    store.updateFormDraft({reviewerId: '102'})
    api.frontendToolResult.mockRejectedValue(businessRejection())

    await store.submitGenerativeForm({reviewerId: '102'})
    expect(store.activeForm?.status).toBe('rejected')
    expect(sessionStorage.getItem(rejectionStorageKey('gf-review-1'))).not.toBeNull()

    api.frontendToolResult.mockResolvedValueOnce({accepted: true})
    await store.cancelGenerativeForm()

    expect(store.activeForm).toBeNull()
    expect(sessionStorage.getItem(rejectionStorageKey('gf-review-1'))).toBeNull()
  })

  it('successful submit clears any local rejection marker', async () => {
    const store = useAiStore()
    armAssignForm(store)
    store.updateFormDraft({reviewerId: '102'})
    sessionStorage.setItem(rejectionStorageKey('gf-review-1'), JSON.stringify({
      fieldErrors: [],
      error: 'stale rejection'
    }))
    api.frontendToolResult.mockResolvedValue({accepted: true})

    await store.submitGenerativeForm({reviewerId: '102'})

    expect(store.activeForm?.status).toBe('submitted')
    expect(sessionStorage.getItem(rejectionStorageKey('gf-review-1'))).toBeNull()
    expect(findPart(store, 'gf-review-1')?.submittedValues).toEqual(ENRICHED)
  })

  it('expiry clears rejection marker while keeping draft for read-only display', async () => {
    const store = useAiStore()
    armAssignForm(store)
    store.updateFormDraft({reviewerId: '102'})
    api.frontendToolResult.mockRejectedValue(businessRejection())

    await store.submitGenerativeForm({reviewerId: '102'})
    expect(store.activeForm?.status).toBe('rejected')
    expect(sessionStorage.getItem(rejectionStorageKey('gf-review-1'))).not.toBeNull()

    store.expireGenerativeFormCard('gf-review-1')

    expect(store.activeForm).toBeNull()
    expect(sessionStorage.getItem(rejectionStorageKey('gf-review-1'))).toBeNull()
    expect(store.unsubmittedFormValues['gf-review-1']).toEqual({reviewerId: '102'})
    expect(sessionStorage.getItem(formDraftKey('gf-review-1'))).toContain('102')
  })

  it('history refresh restores submitted review facts and does not revive cancelled form', async () => {
    const store = useAiStore()
    store.sessionId = SESSION
    const messages = store.buildHistoryMessages([{
      type: 'ASSISTANT',
      text: '已提交复核。',
      runId: 'run-1',
      entryId: 'entry-review-1',
      segments: [{kind: 'tool', toolCallId: 'gf-review-done', seq: '1'}],
      toolCalls: [{id: 'gf-review-done', type: 'function', name: 'generative_form', arguments: assignArgs()}],
      toolCallStates: {
        'gf-review-done': {status: 'EXECUTED', kind: 'FRONTEND', outcome: 'ok',
          submittedValues: JSON.stringify(ENRICHED)}
      }
    }] as never)
    const part = messages
        .flatMap((message) => message.parts)
        .find((candidate): candidate is ToolPart => candidate.kind === 'tool'
            && candidate.toolCallId === 'gf-review-done')
    expect(part?.submittedValues).toEqual(ENRICHED)
    expect(part?.requiresAction).toBe(false)
    expect(store.activeForm).toBeNull()
  })

  it('cancelled review form history stays read-only and does not revive active form', async () => {
    const store = useAiStore()
    store.sessionId = SESSION
    const messages = store.buildHistoryMessages([{
      type: 'ASSISTANT',
      text: '已取消。',
      runId: 'run-1',
      entryId: 'entry-review-cancelled',
      segments: [{kind: 'tool', toolCallId: 'gf-review-cancelled', seq: '1'}],
      toolCalls: [{id: 'gf-review-cancelled', type: 'function', name: 'generative_form', arguments: assignArgs()}],
      toolCallStates: {
        'gf-review-cancelled': {status: 'FRONTEND_CANCELLED', kind: 'FRONTEND', outcome: 'cancelled'}
      }
    }] as never)
    const part = messages
        .flatMap((message) => message.parts)
        .find((candidate): candidate is ToolPart => candidate.kind === 'tool'
            && candidate.toolCallId === 'gf-review-cancelled')
    expect(store.activeForm).toBeNull()
    expect(part?.requiresAction).toBe(false)
  })
})

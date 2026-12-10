/**
 * 已决/只读选择卡（FormRenderer + 真实 DefSelector）：表头全选与所有行复选框必须真实 disabled。
 * 覆盖 definitionDisplaySnapshot 只读表格链路，不依赖 DefSelector 桩。
 */
import { describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import FormRenderer from '@/components/AiPanel/FormRenderer.vue'
import type { FormSpec } from '@/types/form-schema'
import zhCN from '@/locales/zh-CN.json'
import enUS from '@/locales/en-US.json'

const api = vi.hoisted(() => ({listDefinitions: vi.fn()}))
vi.mock('@/api/definitions', () => ({definitionsApi: api}))
vi.mock('@/utils/log-caught-error', () => ({logCaughtError: vi.fn()}))

function selectionSchema(): FormSpec {
  return {
    purpose: 'SELECT_DEFINITIONS',
    fields: [
      {
        key: 'defCodes',
        label: '配置项',
        type: 'multi_select',
        required: true,
        options: [
          {value: 'A', label: '甲'},
          {value: 'B', label: '乙'}
        ],
        defaultValue: ['A']
      }
    ]
  }
}

describe('FormRenderer 只读选择卡', () => {
  it('只读快照表格的表头全选与所有行复选框真实 disabled，点击不提交', async () => {
    api.listDefinitions.mockRejectedValue(new Error('must not refetch definitions'))
    const wrapper = mount(FormRenderer, {
      attachTo: document.body,
      props: {
        schema: selectionSchema(),
        readonly: true,
        submitting: false,
        error: null,
        initialValues: {
          defCodes: ['A'],
          definitionDisplaySnapshot: [
            {code: 'A', name: '甲', level: 'GLOBAL', description: '甲说明', selected: true},
            {code: 'B', name: '乙', level: 'TAX_UNIT', description: '乙说明', selected: false}
          ]
        }
      },
      global: {plugins: [ElementPlus]}
    })
    await flushPromises()

    const header = wrapper.get('.el-table__header input[type="checkbox"]').element as HTMLInputElement
    expect(header.disabled).toBe(true)

    const rows = wrapper.findAll('.el-table__body input[type="checkbox"]')
        .map((item) => item.element as HTMLInputElement)
    expect(rows).toHaveLength(2)
    expect(rows.every((item) => item.disabled)).toBe(true)
    expect(rows.filter((item) => item.checked)).toHaveLength(1)

    header.closest('label')?.click()
    await flushPromises()
    expect(wrapper.emitted('submit')).toBeUndefined()
    expect(api.listDefinitions).not.toHaveBeenCalled()
  })

  it('普通只读负例：未传 allowCancelWhenReadonly 时操作行与取消/提交都不渲染', async () => {
    const wrapper = mount(FormRenderer, {
      props: {
        schema: { title: '备注', fields: [{ key: 'note', label: '备注', type: 'text' }] },
        readonly: true,
        submitting: false,
        error: null,
        initialValues: { note: '原值' },
        readOnlyReason: '只读原因'
      },
      global: { plugins: [ElementPlus] }
    })
    await flushPromises()

    expect(wrapper.find('[data-testid="gf-readonly-reason"]').text()).toBe('只读原因')
    // 只读控件回填已选值（原生禁用而非隐藏），普通只读表单的值展示不变
    const note = wrapper.find('input[type="text"]')
    expect(note.attributes('disabled')).toBeDefined()
    expect((note.element as HTMLInputElement).value).toBe('原值')
    expect(wrapper.find('[data-testid="gf-cancel"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="gf-submit"]').exists()).toBe(false)
  })

  it('allowCancelWhenReadonly：只读保留取消、提交不可用且不追加 not-retryable 提示', async () => {
    const wrapper = mount(FormRenderer, {
      props: {
        schema: { title: '备注', fields: [{ key: 'note', label: '备注', type: 'text' }] },
        readonly: true,
        submitting: false,
        error: null,
        initialValues: { note: '原值' },
        readOnlyReason: '会话已过期，提交已停用',
        allowCancelWhenReadonly: true,
        fieldErrors: [{ key: 'note', code: 'FORM_SCHEMA_REJECTED', message: '不可重试' }]
      },
      global: { plugins: [ElementPlus] }
    })
    await flushPromises()

    expect(wrapper.find('[data-testid="gf-cancel"]').attributes('disabled')).toBeUndefined()
    // 不可重试 ⇒ 现有 canRetry 条件使提交不渲染；操作行也不得再追加泛化提示
    expect(wrapper.find('[data-testid="gf-submit"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain(zhCN.ai.gf.notRetryable)
    expect(wrapper.text()).not.toContain(enUS.ai.gf.notRetryable)
  })
})

/**
 * 已决/只读选择卡（FormRenderer + 真实 DefSelector）：表头全选与所有行复选框必须真实 disabled。
 * 覆盖 definitionDisplaySnapshot 只读表格链路，不依赖 DefSelector 桩。
 */
import { describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import FormRenderer from '@/components/AiPanel/FormRenderer.vue'
import type { FormSpec } from '@/types/form-schema'

const api = vi.hoisted(() => ({listDefinitions: vi.fn()}))
vi.mock('@/api/definitions', () => ({definitionsApi: api}))
vi.mock('@/api/ai', () => ({
  formOptionSource: vi.fn(async () => []),
  uploadFormAttachment: vi.fn()
}))
vi.mock('@/utils/log-caught-error', () => ({logCaughtError: vi.fn()}))

function selectionSchema(): FormSpec {
  return {
    scenario: 'CLARIFY',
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
})

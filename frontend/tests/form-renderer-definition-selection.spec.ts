/**
 * #9：AI 选择卡在 FormRenderer 内复用 DefSelector；提交时冻结展示快照。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import FormRenderer from '@/components/AiPanel/FormRenderer.vue'
import type { FormSpec } from '@/types/form-schema'

const api = vi.hoisted(() => ({listDefinitions: vi.fn()}))
vi.mock('@/api/definitions', () => ({definitionsApi: api}))
vi.mock('@/api/ai', () => ({
  formOptionSource: vi.fn(async () => []),
  uploadFormAttachment: vi.fn()
}))
vi.mock('@/utils/log-caught-error', () => ({logCaughtError: vi.fn()}))
vi.mock('@/components/wizard/DefSelector.vue', async () => {
  const {defineComponent, h} = await import('vue')
  return {
    default: defineComponent({
      name: 'DefSelector',
      props: {
        defs: {type: Array, default: () => []},
        modelValue: {type: Array, default: () => []},
        loading: {type: Boolean, default: false},
        disabled: {type: Boolean, default: false},
        showMeta: {type: Boolean, default: true},
        showIndex: {type: Boolean, default: false}
      },
      emits: ['update:modelValue'],
      setup: (props) => () => h('div', {class: 'def-selector-stub'}, JSON.stringify({
        defs: (props.defs as Array<{code: string}>).map((def) => def.code),
        names: (props.defs as Array<{name: string}>).map((def) => def.name),
        value: props.modelValue,
        loading: props.loading,
        disabled: props.disabled,
        showMeta: props.showMeta,
        showIndex: props.showIndex
      }))
    })
  }
})

const DEFS = [
  {code: 'A', name: '甲', level: 'GLOBAL', description: '甲说明', sortOrder: 1, fields: []},
  {code: 'B', name: '乙', level: 'TAX_UNIT', description: '乙说明', sortOrder: 2, fields: []}
]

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

function renderedStub(wrapper: ReturnType<typeof mount>): Record<string, unknown> {
  return JSON.parse(wrapper.get('.def-selector-stub').text()) as Record<string, unknown>
}

// 每个用例自行设置返回/拒绝；这里只清空调用记录与实现，避免前序交互用例的调用累积到只读用例。
beforeEach(() => {
  api.listDefinitions.mockReset()
})

describe('选择用途复用 DefSelector', () => {
  it('按表单 options 加载同源定义并使用 AI 列集', async () => {
    api.listDefinitions.mockResolvedValue(DEFS)
    const wrapper = mount(FormRenderer, {
      props: {schema: selectionSchema(), submitting: false, error: null}
    })
    await flushPromises()

    const rendered = renderedStub(wrapper)
    expect(rendered.defs).toEqual(['A', 'B'])
    expect(rendered.value).toEqual(['A'])
    expect(rendered.showMeta).toBe(false)
    expect(rendered.showIndex).toBe(true)
    expect(wrapper.get('[data-testid="gf-fields"]').classes()).not.toContain('max-h-[min(320px,45vh)]')
    expect(wrapper.get('[data-testid="gf-fields"]').classes()).not.toContain('overflow-y-auto')
  })

  it('显式空 defaultValue 保持空集，不自动全选', async () => {
    api.listDefinitions.mockResolvedValue(DEFS)
    const schema = selectionSchema()
    schema.fields[0]!.defaultValue = []
    const wrapper = mount(FormRenderer, {
      props: {schema, submitting: false, error: null}
    })
    await flushPromises()

    expect(renderedStub(wrapper).value).toEqual([])
  })

  it('定义加载失败显示错误、禁用提交并可重试', async () => {
    api.listDefinitions.mockRejectedValueOnce(new Error('definitions down'))
    const wrapper = mount(FormRenderer, {
      props: {schema: selectionSchema(), submitting: false, error: null}
    })
    await flushPromises()

    expect(wrapper.get('[data-testid="gf-selection-error"]').text()).toContain('重试')
    expect(wrapper.get('[data-testid="gf-submit"]').attributes('disabled')).toBeDefined()

    api.listDefinitions.mockResolvedValue(DEFS)
    await wrapper.get('[data-testid="gf-selection-retry"]').trigger('click')
    await flushPromises()

    expect(wrapper.find('[data-testid="gf-selection-error"]').exists()).toBe(false)
    expect(wrapper.get('[data-testid="gf-submit"]').attributes('disabled')).toBeUndefined()
  })

  it('定义集合不覆盖表单 options 时显示错误并禁用提交', async () => {
    api.listDefinitions.mockResolvedValue([DEFS[0]])
    const wrapper = mount(FormRenderer, {
      props: {schema: selectionSchema(), submitting: false, error: null}
    })
    await flushPromises()

    expect(wrapper.find('[data-testid="gf-selection-error"]').exists()).toBe(true)
    expect(wrapper.get('[data-testid="gf-submit"]').attributes('disabled')).toBeDefined()
  })

  it('提交按 defCodes 顺序冻结展示快照', async () => {
    api.listDefinitions.mockResolvedValue(DEFS)
    const wrapper = mount(FormRenderer, {
      props: {schema: selectionSchema(), submitting: false, error: null}
    })
    await flushPromises()

    wrapper.findComponent({name: 'DefSelector'}).vm.$emit('update:modelValue', ['B', 'A'])
    await wrapper.vm.$nextTick()
    await wrapper.get('[data-testid="gf-submit"]').trigger('click')

    const submitted = wrapper.emitted('submit')?.[0]?.[0] as Record<string, unknown>
    expect(submitted.defCodes).toEqual(['B', 'A'])
    expect(submitted.definitionDisplaySnapshot).toEqual([
      {code: 'B', name: '乙', level: 'TAX_UNIT', description: '乙说明'},
      {code: 'A', name: '甲', level: 'GLOBAL', description: '甲说明'}
    ])
  })

  it('已决只读卡只读提交快照，不实时反查定义', async () => {
    api.listDefinitions.mockRejectedValue(new Error('must not refetch definitions'))
    const wrapper = mount(FormRenderer, {
      props: {
        schema: selectionSchema(),
        readonly: true,
        submitting: false,
        error: null,
        initialValues: {
          defCodes: ['A'],
          definitionDisplaySnapshot: [
            {code: 'A', name: '旧名称', level: 'GLOBAL', description: '旧描述'}
          ]
        }
      }
    })
    await flushPromises()

    const rendered = renderedStub(wrapper)
    expect(rendered.defs).toEqual(['A'])
    expect(rendered.names).toEqual(['旧名称'])
    expect(rendered.disabled).toBe(true)
    expect(api.listDefinitions).not.toHaveBeenCalled()
  })

  it('已决只读卡缺快照时按现状回退且不反查定义', async () => {
    api.listDefinitions.mockRejectedValue(new Error('must not refetch definitions'))
    const wrapper = mount(FormRenderer, {
      props: {
        schema: selectionSchema(),
        readonly: true,
        submitting: false,
        error: null,
        initialValues: {defCodes: ['A']}
      }
    })
    await flushPromises()

    expect(wrapper.find('.def-selector-stub').exists()).toBe(false)
    expect(wrapper.text()).toContain('甲')
    expect(api.listDefinitions).not.toHaveBeenCalled()
  })
})

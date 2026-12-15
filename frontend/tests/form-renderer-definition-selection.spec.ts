/**
 * #9：AI 选择卡在 FormRenderer 内复用 DefSelector；提交时冻结展示快照。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import FormRenderer from '@/components/AiPanel/FormRenderer.vue'
import type { FormSpec } from '@/types/form-schema'

const api = vi.hoisted(() => ({listDefinitions: vi.fn()}))
vi.mock('@/api/definitions', () => ({definitionsApi: api}))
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
        showIndex: {type: Boolean, default: false},
        showFilters: {type: Boolean, default: true}
      },
      emits: ['update:modelValue'],
      setup: (props) => () => h('div', {class: 'def-selector-stub'}, JSON.stringify({
        defs: (props.defs as Array<{code: string}>).map((def) => def.code),
        names: (props.defs as Array<{name: string}>).map((def) => def.name),
        value: props.modelValue,
        loading: props.loading,
        disabled: props.disabled,
        showMeta: props.showMeta,
        showIndex: props.showIndex,
        showFilters: props.showFilters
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

function selectionSchemaWith(defaultValue?: unknown): FormSpec {
  const schema = selectionSchema()
  const field = schema.fields[0]!
  if (defaultValue === undefined) {
    delete field.defaultValue
  } else {
    field.defaultValue = defaultValue
  }
  return schema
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

  it('选择用途隐藏 DefSelector 的层级与搜索工具条', async () => {
    api.listDefinitions.mockResolvedValue(DEFS)
    const wrapper = mount(FormRenderer, {
      props: {schema: selectionSchema(), submitting: false, error: null}
    })
    await flushPromises()

    expect(renderedStub(wrapper).showFilters).toBe(false)
  })

  it('选择字段原始 key 标签按 i18n 业务名渲染', async () => {
    api.listDefinitions.mockResolvedValue(DEFS)
    const schema = selectionSchema()
    schema.fields[0]!.label = 'codes'
    const wrapper = mount(FormRenderer, {
      props: {schema, submitting: false, error: null}
    })
    await flushPromises()

    const selection = wrapper.get('[data-testid="gf-selection-defCodes"]')
    expect(selection.find('legend').exists()).toBe(false)
    expect(selection.attributes('aria-label')).toBe('配置项')
    expect(selection.attributes('aria-label')).not.toContain('codes')
    expect(selection.find('.def-selector-stub').exists()).toBe(true)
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

  it('提交冻结全部展示行与选择状态，defCodes 仍是实际选中值', async () => {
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
      {code: 'A', name: '甲', level: 'GLOBAL', description: '甲说明', selected: true},
      {code: 'B', name: '乙', level: 'TAX_UNIT', description: '乙说明', selected: true}
    ])
  })

  it('只选 1 项时快照仍含未选行，选中状态与 defCodes 一致', async () => {
    api.listDefinitions.mockResolvedValue(DEFS)
    const wrapper = mount(FormRenderer, {
      props: {schema: selectionSchema(), submitting: false, error: null}
    })
    await flushPromises()

    wrapper.findComponent({name: 'DefSelector'}).vm.$emit('update:modelValue', ['A'])
    await wrapper.vm.$nextTick()
    await wrapper.get('[data-testid="gf-submit"]').trigger('click')

    const submitted = wrapper.emitted('submit')?.[0]?.[0] as Record<string, unknown>
    expect(submitted.defCodes).toEqual(['A'])
    expect(submitted.definitionDisplaySnapshot).toEqual([
      {code: 'A', name: '甲', level: 'GLOBAL', description: '甲说明', selected: true},
      {code: 'B', name: '乙', level: 'TAX_UNIT', description: '乙说明', selected: false}
    ])
  })

  it('选择表格/草稿/队列/取消/只读快照保留', async () => {
    api.listDefinitions.mockResolvedValue(DEFS)
    const wrapper = mount(FormRenderer, {
      props: {schema: selectionSchema(), submitting: false, error: null, toolCallId: 'call-keep'}
    })
    await flushPromises()

    expect(wrapper.find('.def-selector-stub').exists()).toBe(true)
    wrapper.findComponent({name: 'DefSelector'}).vm.$emit('update:modelValue', ['B'])
    await wrapper.vm.$nextTick()
    expect(wrapper.emitted('draft')?.at(-1)?.[0]).toEqual({defCodes: ['B']})

    await wrapper.get('[data-testid="gf-cancel"]').trigger('click')
    expect(wrapper.emitted('cancel')).toHaveLength(1)

    api.listDefinitions.mockClear()
    const readonlyWrapper = mount(FormRenderer, {
      props: {
        schema: selectionSchema(),
        readonly: true,
        submitting: false,
        error: null,
        initialValues: {
          defCodes: ['A'],
          definitionDisplaySnapshot: [
            {code: 'A', name: '甲', level: 'GLOBAL', description: '', selected: true},
            {code: 'B', name: '乙', level: 'TAX_UNIT', description: '', selected: false}
          ]
        }
      }
    })
    await flushPromises()
    expect(renderedStub(readonlyWrapper).defs).toEqual(['A', 'B'])
    expect(api.listDefinitions).not.toHaveBeenCalled()
  })

  it('已决只读卡展示提交时全部行，未选行保留且勾选只读', async () => {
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
            {code: 'A', name: '旧名称', level: 'GLOBAL', description: '旧描述', selected: true},
            {code: 'B', name: '旧乙', level: 'TAX_UNIT', description: '旧乙描述', selected: false}
          ]
        }
      }
    })
    await flushPromises()

    const rendered = renderedStub(wrapper)
    expect(rendered.defs).toEqual(['A', 'B'])
    expect(rendered.names).toEqual(['旧名称', '旧乙'])
    expect(rendered.value).toEqual(['A'])
    expect(rendered.disabled).toBe(true)
    expect(api.listDefinitions).not.toHaveBeenCalled()
  })

  it('已决只读卡缺快照时仍用表格并由 options 派生且不反查定义', async () => {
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

    expect(renderedStub(wrapper)).toMatchObject({defs: ['A', 'B'], names: ['甲', '乙'], value: ['A'], disabled: true})
    expect(wrapper.text()).toContain('甲')
    expect(api.listDefinitions).not.toHaveBeenCalled()
  })
})

describe('完整目录与冻结快照', () => {
  const many = Array.from({length: 51}, (_, index) => ({
    code: `D${index}`,
    name: `定义${index}`,
    level: 'GLOBAL' as const,
    description: `说明${index}`,
    sortOrder: index,
    fields: []
  }))

  function manySchema(): FormSpec {
    return {
      purpose: 'SELECT_DEFINITIONS',
      fields: [{
        key: 'defCodes',
        label: '配置项',
        type: 'multi_select',
        required: true,
        options: many.map((definition) => ({value: definition.code, label: definition.name})),
        defaultValue: ['D0']
      }]
    }
  }

  it('51 行快照含未选行：提交全量行，只读恢复仍保留 51 行', async () => {
    api.listDefinitions.mockResolvedValue(many)
    const wrapper = mount(FormRenderer, {
      props: {schema: manySchema(), submitting: false, error: null}
    })
    await flushPromises()

    wrapper.findComponent({name: 'DefSelector'}).vm.$emit('update:modelValue', ['D7'])
    await wrapper.vm.$nextTick()
    await wrapper.get('[data-testid="gf-submit"]').trigger('click')

    const submitted = wrapper.emitted('submit')?.[0]?.[0] as Record<string, unknown>
    const snapshot = submitted.definitionDisplaySnapshot as Array<Record<string, unknown>>
    expect(submitted.defCodes).toEqual(['D7'])
    expect(snapshot).toHaveLength(51)
    expect(snapshot.find((row) => row.code === 'D7')?.selected).toBe(true)
    expect(snapshot.find((row) => row.code === 'D8')?.selected).toBe(false)

    api.listDefinitions.mockClear()
    api.listDefinitions.mockRejectedValue(new Error('must not refetch definitions'))
    const readonlyWrapper = mount(FormRenderer, {
      props: {
        schema: manySchema(),
        readonly: true,
        submitting: false,
        error: null,
        initialValues: {defCodes: ['D7'], definitionDisplaySnapshot: snapshot}
      }
    })
    await flushPromises()

    const rendered = renderedStub(readonlyWrapper)
    expect(rendered.defs).toHaveLength(51)
    expect(rendered.value).toEqual(['D7'])
    expect(rendered.disabled).toBe(true)
    expect(api.listDefinitions).not.toHaveBeenCalled()
  })

  it('定义变化不改写已冻结快照', async () => {
    const frozen = many.slice(0, 2).map((definition, index) => ({
      code: definition.code,
      name: `冻结名称${index}`,
      level: definition.level,
      description: `冻结描述${index}`,
      selected: index === 0
    }))
    const changed = many.slice(0, 2).map((definition, index) => ({
      ...definition,
      name: `新名称${index}`,
      description: `新描述${index}`
    }))
    api.listDefinitions.mockResolvedValue(changed)
    const wrapper = mount(FormRenderer, {
      props: {
        schema: manySchema(),
        readonly: true,
        submitting: false,
        error: null,
        initialValues: {defCodes: ['D0'], definitionDisplaySnapshot: frozen}
      }
    })
    await flushPromises()

    const rendered = renderedStub(wrapper)
    expect(rendered.names).toEqual(['冻结名称0', '冻结名称1'])
    expect(rendered.defs).toEqual(['D0', 'D1'])
    expect(rendered.value).toEqual(['D0'])
    expect(api.listDefinitions).not.toHaveBeenCalled()
  })
})

describe('只读回放的动态选项', () => {
  it('不反查 optionsFrom 数据源，按提交快照展示已选值', async () => {
    const loader = vi.fn(async () => [{value: 'TU9', label: '重新拉取的选项'}])
    const schema: FormSpec = {
      fields: [
        {
          key: 'currency', label: '币种', type: 'enum', required: false, defaultValue: '',
          optionsFrom: {sourceId: 'demo-source'}
        },
        {
          key: 'units', label: '计税单元', type: 'multi_select', required: false, defaultValue: [],
          optionsFrom: {sourceId: 'demo-source'}
        }
      ]
    }
    const wrapper = mount(FormRenderer, {
      props: {
        schema,
        readonly: true,
        submitting: false,
        error: null,
        initialValues: {currency: 'USD', units: ['TU1', 'TU2']},
        optionLoader: loader
      }
    })
    await flushPromises()

    expect(loader).not.toHaveBeenCalled()
    expect((wrapper.find('select').element as HTMLSelectElement).value).toBe('USD')
    expect(wrapper.text()).toContain('TU1')
    expect(wrapper.text()).toContain('TU2')
    expect(wrapper.text()).not.toContain('重新拉取的选项')
  })
})

describe('选择卡默认值、草稿与增量基准', () => {
  function mountSelection(schema: FormSpec, initialValues?: Record<string, unknown>) {
    return mount(FormRenderer, {
      props: {schema, submitting: false, error: null, ...(initialValues === undefined ? {} : {initialValues})}
    })
  }

  it('无草稿默认全选：宿主下发的全量默认值全部勾选', async () => {
    api.listDefinitions.mockResolvedValue(DEFS)
    const wrapper = mountSelection(selectionSchemaWith(['A', 'B']))
    await flushPromises()

    expect(renderedStub(wrapper).value).toEqual(['A', 'B'])
    expect(wrapper.emitted('draft')).toBeUndefined()
  })

  it('指定配置时按下发子集预选，不擅自补齐', async () => {
    api.listDefinitions.mockResolvedValue(DEFS)
    const wrapper = mountSelection(selectionSchemaWith(['B']))
    await flushPromises()

    expect(renderedStub(wrapper).value).toEqual(['B'])
  })

  it('草稿优先：同 id 的未提交草稿覆盖默认预选', async () => {
    api.listDefinitions.mockResolvedValue(DEFS)
    const wrapper = mountSelection(selectionSchemaWith(['A']), {defCodes: ['B']})
    await flushPromises()

    expect(renderedStub(wrapper).value).toEqual(['B'])
  })

  it('REPLACE：草稿整体替换默认选择集', async () => {
    api.listDefinitions.mockResolvedValue(DEFS)
    const wrapper = mountSelection(selectionSchemaWith(['A', 'B']), {defCodes: ['B']})
    await flushPromises()

    expect(renderedStub(wrapper).value).toEqual(['B'])
  })

  it('ADD：在最新勾选上追加，不回到默认集', async () => {
    api.listDefinitions.mockResolvedValue(DEFS)
    const wrapper = mountSelection(selectionSchemaWith(['B']))
    await flushPromises()

    wrapper.findComponent({name: 'DefSelector'}).vm.$emit('update:modelValue', ['B', 'A'])
    await flushPromises()

    expect(renderedStub(wrapper).value).toEqual(['B', 'A'])
  })

  it('REMOVE：从最新勾选移除后保留剩余项', async () => {
    api.listDefinitions.mockResolvedValue(DEFS)
    const wrapper = mountSelection(selectionSchemaWith(['A', 'B']))
    await flushPromises()

    wrapper.findComponent({name: 'DefSelector'}).vm.$emit('update:modelValue', ['B'])
    await flushPromises()

    expect(renderedStub(wrapper).value).toEqual(['B'])
  })

  it('新默认值不覆盖同 toolCallId 未提交卡的最新勾选', async () => {
    api.listDefinitions.mockResolvedValue(DEFS)
    const wrapper = mount(FormRenderer, {
      props: {
        schema: selectionSchemaWith(['A']),
        submitting: false,
        error: null,
        toolCallId: 'gf-1'
      }
    })
    await flushPromises()
    wrapper.findComponent({name: 'DefSelector'}).vm.$emit('update:modelValue', ['B'])
    await flushPromises()

    await wrapper.setProps({schema: selectionSchemaWith(['A', 'B'])})
    await flushPromises()

    expect(renderedStub(wrapper).value).toEqual(['B'])
  })

  it('无 fullTitle 的选择卡仍独立显示数量', async () => {
    api.listDefinitions.mockResolvedValue(DEFS)
    const wrapper = mount(FormRenderer, {
      props: {schema: selectionSchemaWith(['A', 'B']), submitting: false, error: null}
    })
    await flushPromises()

    expect(wrapper.find('[data-testid="gf-full-title"]').exists()).toBe(false)
    expect(wrapper.get('[data-testid="gf-selection-count"]').text()).toBe('已选 2/2 项配置')
  })

  it('部分定义集合：数量按实际表格行计算，不出现 2/1', async () => {
    api.listDefinitions.mockResolvedValue(DEFS.slice(0, 1))
    const wrapper = mount(FormRenderer, {
      props: {
        schema: selectionSchemaWith(['A', 'B']),
        submitting: false,
        error: null,
        fullTitle: '选择要导出的配置项'
      }
    })
    await flushPromises()

    expect(wrapper.find('[data-testid="gf-selection-error"]').exists()).toBe(true)
    expect(wrapper.get('[data-testid="gf-selection-count"]').text()).toBe('已选 1/1 项配置')
  })

  it('选择数量：默认全选、部分勾选与只读提交值实时一致', async () => {
    api.listDefinitions.mockResolvedValue(DEFS)
    const fullTitle = '选择要导出的配置项'
    const editable = mount(FormRenderer, {
      props: {schema: selectionSchemaWith(['A', 'B']), submitting: false, error: null, fullTitle}
    })
    await flushPromises()

    expect(editable.get('[data-testid="gf-selection-count"]').text()).toBe('已选 2/2 项配置')
    expect(editable.get('[data-testid="gf-full-title"]').element.parentElement)
      .toBe(editable.get('[data-testid="gf-selection-count"]').element.parentElement)

    editable.findComponent({name: 'DefSelector'}).vm.$emit('update:modelValue', ['A'])
    await flushPromises()
    expect(editable.get('[data-testid="gf-selection-count"]').text()).toBe('已选 1/2 项配置')

    editable.findComponent({name: 'DefSelector'}).vm.$emit('update:modelValue', ['A', 'B'])
    await flushPromises()
    expect(editable.get('[data-testid="gf-selection-count"]').text()).toBe('已选 2/2 项配置')

    editable.findComponent({name: 'DefSelector'}).vm.$emit('update:modelValue', [])
    await flushPromises()
    expect(editable.get('[data-testid="gf-selection-count"]').text()).toBe('已选 0/2 项配置')

    const draft = mount(FormRenderer, {
      props: {
        schema: selectionSchemaWith(['A', 'B']),
        submitting: false,
        error: null,
        fullTitle,
        initialValues: {defCodes: ['B']}
      }
    })
    await flushPromises()
    expect(draft.get('[data-testid="gf-selection-count"]').text()).toBe('已选 1/2 项配置')

    const readonly = mount(FormRenderer, {
      props: {
        schema: selectionSchemaWith(['A', 'B']),
        readonly: true,
        submitting: false,
        error: null,
        fullTitle,
        initialValues: {
          defCodes: ['A'],
          definitionDisplaySnapshot: [
            {code: 'A', name: '甲', level: 'GLOBAL', description: '甲说明', selected: true},
            {code: 'B', name: '乙', level: 'TAX_UNIT', description: '乙说明', selected: false}
          ]
        }
      }
    })
    await flushPromises()

    expect(readonly.get('[data-testid="gf-selection-count"]').text()).toBe('已选 1/2 项配置')
  })

  it('卡内清空到 0 项：不回落默认全选，且禁止提交', async () => {
    api.listDefinitions.mockResolvedValue(DEFS)
    const wrapper = mountSelection(selectionSchemaWith(['A']))
    await flushPromises()

    wrapper.findComponent({name: 'DefSelector'}).vm.$emit('update:modelValue', [])
    await flushPromises()

    expect(wrapper.get('[data-testid="gf-submit"]').attributes('disabled')).toBeDefined()
    await wrapper.get('[data-testid="gf-submit"]').trigger('click')
    await flushPromises()

    expect(renderedStub(wrapper).value).toEqual([])
    expect(wrapper.emitted('submit')).toBeUndefined()
  })
})

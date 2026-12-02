import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { ElOption, ElSelect } from 'element-plus'
import TaxUnitMultiSelect from '@/components/export/TaxUnitMultiSelect.vue'
import FormRenderer from '@/components/AiPanel/FormRenderer.vue'
import type { ExportFilterOption } from '@/types/export-filter'

const options: ExportFilterOption[] = [
  { value: 'TU0001', label: 'TU0001 · Synthetic Tax Unit 0001 · 示例计税单元0001 · CN' },
  { value: 'TU0002', label: 'TU0002 · Synthetic Tax Unit 0002 · 示例计税单元0002 · HK' },
  { value: 'TU0499', label: 'TU0499 · Synthetic Tax Unit 0499 · 示例计税单元0499 · AE' }
]

beforeEach(() => {
  setActivePinia(createPinia())
})

describe('TaxUnitMultiSelect', () => {
  it('filters code English name and Chinese alias locally and emits unique codes', async () => {
    const wrapper = mount(TaxUnitMultiSelect, {
      props: { id: 'tax-unit-filter', modelValue: ['TU0001'], options }
    })
    const select = wrapper.findComponent(ElSelect)
    const filter = select.props('filterMethod') as (query: string) => void

    await filter('TU0002')
    await wrapper.vm.$nextTick()
    expect(wrapper.findAllComponents(ElOption).map((option) => option.props('value'))).toEqual(['TU0001', 'TU0002'])
    await filter('Synthetic Tax Unit 049')
    await wrapper.vm.$nextTick()
    expect(wrapper.findAllComponents(ElOption).map((option) => option.props('value'))).toEqual(['TU0001', 'TU0499'])
    await filter('示例计税单元0001')
    await wrapper.vm.$nextTick()
    expect(wrapper.findAllComponents(ElOption).map((option) => option.props('value'))).toEqual(['TU0001'])

    select.vm.$emit('update:modelValue', ['TU0001', 'TU0002', 'TU0001'])
    await wrapper.vm.$nextTick()
    expect(wrapper.emitted('update:modelValue')?.at(-1)).toEqual([['TU0001', 'TU0002']])
  })

  it('keeps initial selections visible before and after asynchronous catalog loads', async () => {
    const wrapper = mount(TaxUnitMultiSelect, {
      props: { id: 'tax-unit-filter', modelValue: [], options: [] }
    })
    const selectedText = () => wrapper.findAll('.el-select__tags-text').map((tag) => tag.text()).join(' ')

    await wrapper.setProps({ modelValue: ['TU0001', 'TU0002'] })
    await wrapper.vm.$nextTick()
    expect(selectedText()).toContain('TU0001')
    expect(selectedText()).toContain('TU0002')
    expect(wrapper.findAllComponents(ElOption).map((option) => option.props('value')))
      .toEqual(expect.arrayContaining(['TU0001', 'TU0002']))
    expect(wrapper.emitted('update:modelValue')).toBeUndefined()

    await wrapper.setProps({ options })
    await wrapper.vm.$nextTick()
    expect(selectedText()).toContain('Synthetic Tax Unit 0001')
    expect(selectedText()).toContain('示例计税单元0002')

    await wrapper.setProps({ modelValue: ['TU0001'] })
    await wrapper.vm.$nextTick()
    expect(selectedText()).toContain('TU0001')
    expect(selectedText()).not.toContain('TU0002')

    await wrapper.setProps({ options: [] })
    await wrapper.vm.$nextTick()
    expect(selectedText()).toContain('TU0001')
    expect(wrapper.emitted('update:modelValue')).toBeUndefined()
  })

  it('uses the local select in FormRenderer and loads the catalog only once', async () => {
    const optionLoader = vi.fn().mockResolvedValue(options)
    const wrapper = mount(FormRenderer, {
      props: {
        schema: {
          scenario: 'FILTER',
          fields: [{
            key: 'common_tax_unit',
            label: '计税单元',
            type: 'multi_select',
            required: false,
            optionsFrom: { dependsOn: '', sourceId: 'tax-units' }
          }]
        },
        optionLoader,
        submitting: false,
        error: null
      }
    })
    await flushPromises()

    expect(optionLoader).toHaveBeenCalledTimes(1)
    expect(optionLoader).toHaveBeenCalledWith('tax-units')
    expect(wrapper.get('label[for="gf-field-common_tax_unit"]').text()).toContain('计税单元')
    const select = wrapper.findComponent(TaxUnitMultiSelect)
    expect(select.exists()).toBe(true)
    const filter = select.findComponent(ElSelect).props('filterMethod') as (query: string) => void
    await filter('TU0002')
    await filter('示例计税单元0001')
    expect(optionLoader).toHaveBeenCalledTimes(1)
  })
})

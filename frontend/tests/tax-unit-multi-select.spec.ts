import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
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

afterEach(() => {
  document.querySelector('#export-filter-popper')?.remove()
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
    expect(wrapper.findAllComponents(ElOption).map((option) => option.props('value'))).toEqual(['TU0002'])
    await filter('Synthetic Tax Unit 049')
    await wrapper.vm.$nextTick()
    expect(wrapper.findAllComponents(ElOption).map((option) => option.props('value'))).toEqual(['TU0499'])
    await filter('示例计税单元0001')
    await wrapper.vm.$nextTick()
    expect(wrapper.findAllComponents(ElOption).map((option) => option.props('value'))).toEqual(['TU0001'])

    select.vm.$emit('update:modelValue', ['TU0001', 'TU0002', 'TU0001'])
    await wrapper.vm.$nextTick()
    expect(wrapper.emitted('update:modelValue')?.at(-1)).toEqual([['TU0001', 'TU0002']])
  })

  it('keeps option order determined only by props.options across selection changes', async () => {
    const wrapper = mount(TaxUnitMultiSelect, {
      props: { id: 'tax-unit-order', modelValue: [], options }
    })
    const optionValues = () => wrapper.findAllComponents(ElOption).map((option) => option.props('value'))
    expect(optionValues()).toEqual(['TU0001', 'TU0002', 'TU0499'])

    const select = wrapper.findComponent(ElSelect)
    select.vm.$emit('update:modelValue', ['TU0002'])
    await wrapper.setProps({ modelValue: ['TU0002'] })
    await wrapper.vm.$nextTick()
    expect(optionValues()).toEqual(['TU0001', 'TU0002', 'TU0499'])

    select.vm.$emit('update:modelValue', ['TU0499', 'TU0001'])
    await wrapper.setProps({ modelValue: ['TU0499', 'TU0001'] })
    await wrapper.vm.$nextTick()
    expect(optionValues()).toEqual(['TU0001', 'TU0002', 'TU0499'])

    select.vm.$emit('update:modelValue', [])
    await wrapper.setProps({ modelValue: [] })
    await wrapper.vm.$nextTick()
    expect(optionValues()).toEqual(['TU0001', 'TU0002', 'TU0499'])
  })

  it('does not pin selected values into search results', async () => {
    const wrapper = mount(TaxUnitMultiSelect, {
      props: { id: 'tax-unit-search-order', modelValue: ['TU0001', 'TU0002'], options }
    })
    const filter = wrapper.findComponent(ElSelect).props('filterMethod') as (query: string) => void
    const optionValues = () => wrapper.findAllComponents(ElOption).map((option) => option.props('value'))

    await filter('TU0499')
    await wrapper.vm.$nextTick()
    expect(optionValues()).toEqual(['TU0499'])
    await filter('0002')
    await wrapper.vm.$nextTick()
    expect(optionValues()).toEqual(['TU0002'])
    await filter('')
    await wrapper.vm.$nextTick()
    expect(optionValues()).toEqual(['TU0001', 'TU0002', 'TU0499'])
  })

  it('appends missing selected values at the end without disturbing catalog or search order', async () => {
    const wrapper = mount(TaxUnitMultiSelect, {
      props: { id: 'tax-unit-async-order', modelValue: ['TU0002', 'TU9999'], options: [] }
    })
    const optionValues = () => wrapper.findAllComponents(ElOption).map((option) => option.props('value'))
    expect(optionValues()).toEqual(['TU0002', 'TU9999'])

    await wrapper.setProps({ options: [options[2]] })
    await wrapper.vm.$nextTick()
    expect(optionValues()).toEqual(['TU0499', 'TU0002', 'TU9999'])

    const filter = wrapper.findComponent(ElSelect).props('filterMethod') as (query: string) => void
    await filter('0499')
    await wrapper.vm.$nextTick()
    expect(optionValues()).toEqual(['TU0499'])
    await filter('')
    await wrapper.vm.$nextTick()
    expect(optionValues()).toEqual(['TU0499', 'TU0002', 'TU9999'])

    await wrapper.setProps({ options })
    await wrapper.vm.$nextTick()
    expect(optionValues()).toEqual(['TU0001', 'TU0002', 'TU0499', 'TU9999'])
  })

  it('keeps initial selections visible before and after asynchronous catalog loads', async () => {
    const wrapper = mount(TaxUnitMultiSelect, {
      props: { id: 'tax-unit-filter', modelValue: [], options: [] }
    })
    const selectedText = () => wrapper.findAll('.el-select__tags-text').map((tag) => tag.text()).join(' ')
    const select = wrapper.findComponent(ElSelect)

    await wrapper.setProps({ modelValue: ['TU0001', 'TU0002'] })
    await wrapper.vm.$nextTick()
    expect(selectedText()).toContain('TU0001')
    expect(selectedText()).toContain('+ 1')
    expect(select.props('modelValue')).toEqual(['TU0001', 'TU0002'])
    expect(wrapper.findAllComponents(ElOption).map((option) => option.props('value')))
      .toEqual(expect.arrayContaining(['TU0001', 'TU0002']))
    expect(wrapper.emitted('update:modelValue')).toBeUndefined()

    await wrapper.setProps({ options })
    await wrapper.vm.$nextTick()
    expect(selectedText()).toContain('Synthetic Tax Unit 0001')
    expect(selectedText()).toContain('+ 1')
    expect(wrapper.findAllComponents(ElOption).find((option) => option.props('value') === 'TU0002')?.props('label'))
      .toContain('示例计税单元0002')

    await wrapper.setProps({ modelValue: ['TU0001'] })
    await wrapper.vm.$nextTick()
    expect(selectedText()).toContain('TU0001')
    expect(selectedText()).not.toContain('TU0002')

    await wrapper.setProps({ options: [] })
    await wrapper.vm.$nextTick()
    expect(selectedText()).toContain('TU0001')
    expect(wrapper.emitted('update:modelValue')).toBeUndefined()
  })

  it('keeps a fixed single-row control with collapsed tags and an accessible overflow tooltip', async () => {
    const wrapper = mount(TaxUnitMultiSelect, {
      props: { id: 'tax-unit-fixed', modelValue: ['TU0001', 'TU0002', 'TU0499'], options },
      attrs: { 'aria-invalid': 'true', style: 'width: 144px' }
    })
    await wrapper.vm.$nextTick()
    const select = wrapper.findComponent(ElSelect)
    expect(select.props('collapseTags')).toBe(true)
    expect(select.props('maxCollapseTags')).toBe(1)
    expect(select.props('collapseTagsTooltip')).toBe(true)
    expect(select.props('tagTooltip')).toMatchObject({ teleported: true })
    expect(select.props('popperClass')).toBe('tax-unit-select__dropdown')
    expect(select.props('teleported')).toBe(true)
    expect(wrapper.classes()).toEqual(expect.arrayContaining(['tax-unit-select', 'rounded-[6px]', 'text-[13px]']))
    expect(wrapper.classes()).not.toContain('overflow-hidden')
    expect(wrapper.classes()).not.toContain('h-[32px]')
    expect(wrapper.classes()).not.toContain('max-h-[32px]')
    const control = wrapper.find('.el-select__wrapper')
    expect(control.exists()).toBe(true)
    expect(wrapper.find('.el-select__selection').exists()).toBe(true)
    expect(wrapper.find('.el-select__collapse-item').exists()).toBe(true)
    expect(wrapper.attributes('aria-invalid')).toBe('true')
    expect(wrapper.attributes('style')).toContain('width: 144px')

    await wrapper.findComponent(ElSelect).trigger('click')
    await flushPromises()
    expect(wrapper.findAllComponents(ElOption)).toHaveLength(options.length)

    await wrapper.setProps({ disabled: true, modelValue: ['TU0001', 'TU0002'] })
    expect(select.props('disabled')).toBe(true)
    expect(select.props('modelValue')).toEqual(['TU0001', 'TU0002'])
  })

  it('appends the dropdown and its tag tooltip to the configured target with a viewport-bounded fixed popper', async () => {
    const defaultWrapper = mount(TaxUnitMultiSelect, {
      props: { id: 'tax-unit-default', modelValue: [], options }
    })
    const defaultSelect = defaultWrapper.findComponent(ElSelect)
    expect(defaultSelect.props('teleported')).toBe(true)
    expect(defaultSelect.props('appendTo')).toBe('body')
    expect(defaultSelect.props('tagTooltip')).toMatchObject({ teleported: true, appendTo: 'body' })
    const popperOptions = defaultSelect.props('popperOptions') as {
      strategy?: string
      modifiers?: Array<{ name: string, options?: Record<string, unknown> }>
    }
    expect(popperOptions.strategy).toBe('fixed')
    expect(popperOptions.modifiers?.some((modifier) => modifier.name === 'flip')).toBe(true)
    const preventOverflow = popperOptions.modifiers?.find((modifier) => modifier.name === 'preventOverflow')
    expect(preventOverflow?.options).toMatchObject({ boundary: 'viewport', padding: 8 })

    const popper = document.createElement('div')
    popper.id = 'export-filter-popper'
    document.body.appendChild(popper)
    const customWrapper = mount(TaxUnitMultiSelect, {
      props: { id: 'tax-unit-custom', modelValue: [], options, appendTo: '#export-filter-popper' }
    })
    const customSelect = customWrapper.findComponent(ElSelect)
    expect(customSelect.props('appendTo')).toBe('#export-filter-popper')
    expect(customSelect.props('tagTooltip')).toMatchObject({
      teleported: true,
      appendTo: '#export-filter-popper'
    })
  })

  it('uses the local select in FormRenderer and loads the catalog only once', async () => {
    const optionLoader = vi.fn().mockResolvedValue(options)
    const wrapper = mount(FormRenderer, {
      props: {
        schema: {
          fields: [{
            key: 'common_tax_unit',
            label: '计税单元',
            type: 'multi_select',
            required: false,
            optionsFrom: { sourceId: 'tax-units' }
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

/**
 * 只读选择卡：DefSelector 的表头全选、全选控制与所有行复选框必须真实 disabled。
 * 正常编辑态的表头半选/全选保持不变。
 */
import { describe, expect, it } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { nextTick } from 'vue'
import ElementPlus from 'element-plus'
import DefSelector from '@/components/wizard/DefSelector.vue'
import type { ConfigDefinition } from '@/types/definition'

const DEFS: ConfigDefinition[] = [
  {
    code: 'CURRENCY',
    name: '币种',
    level: 'GLOBAL',
    description: '币种字典',
    sortOrder: 1,
    fields: []
  },
  {
    code: 'REGION',
    name: '地区',
    level: 'COUNTRY',
    description: '地区字典',
    sortOrder: 2,
    fields: []
  }
]

async function mountSelector(extraProps: Record<string, unknown> = {}) {
  const wrapper = mount(DefSelector, {
    attachTo: document.body,
    props: {defs: DEFS, modelValue: [], ...extraProps},
    global: {plugins: [ElementPlus]}
  })
  await flushPromises()
  await nextTick()
  await flushPromises()
  return wrapper
}

function headerCheckbox(wrapper: ReturnType<typeof mount>): HTMLInputElement {
  return wrapper.get('.el-table__header input[type="checkbox"]').element as HTMLInputElement
}

function rowCheckboxes(wrapper: ReturnType<typeof mount>): HTMLInputElement[] {
  return wrapper.findAll('.el-table__body input[type="checkbox"]').map((item) => item.element as HTMLInputElement)
}

describe('DefSelector 只读态', () => {
  it('只读时表头全选与所有行复选框真实 disabled，点击不改选', async () => {
    const wrapper = await mountSelector({disabled: true, modelValue: ['CURRENCY']})

    const header = headerCheckbox(wrapper)
    expect(header.disabled).toBe(true)

    const rows = rowCheckboxes(wrapper)
    expect(rows).toHaveLength(DEFS.length)
    expect(rows.every((item) => item.disabled)).toBe(true)

    header.closest('label')?.click()
    await flushPromises()
    expect(wrapper.emitted('update:modelValue')).toBeUndefined()
  })

  it('只读时层级单选与搜索框同样可编辑性由 disabled 真实关闭', async () => {
    const wrapper = await mountSelector({disabled: true})

    const radios = wrapper.findAll('.el-radio-group input').map((item) => item.element as HTMLInputElement)
    expect(radios.length).toBeGreaterThan(0)
    expect(radios.every((item) => item.disabled)).toBe(true)

    const search = wrapper.get('input[placeholder]').element as HTMLInputElement
    expect(search.disabled).toBe(true)
  })

  it('可编辑时行复选框仍可切换', async () => {
    const wrapper = await mountSelector({modelValue: []})
    const region = wrapper.findAll('.el-table__body input[type="checkbox"]')[1]
        .element as HTMLInputElement
    expect(region.disabled).toBe(false)

    region.click()
    await flushPromises()
    expect(wrapper.emitted('update:modelValue')?.at(-1)?.[0]).toEqual(['REGION'])
  })

  it('可编辑时表头半选与全选正常', async () => {
    const partial = await mountSelector()
    await partial.setProps({modelValue: ['CURRENCY']})
    await flushPromises()
    await nextTick()
    await flushPromises()
    const partialHeader = headerCheckbox(partial)
    expect(partialHeader.disabled).toBe(false)
    expect(partialHeader.indeterminate).toBe(true)

    partialHeader.click()
    await flushPromises()
    await nextTick()
    await new Promise((resolve) => setTimeout(resolve, 20))
    await flushPromises()
    expect(partial.emitted('update:modelValue')?.at(-1)?.[0]).toEqual(['CURRENCY', 'REGION'])

    const all = await mountSelector()
    await all.setProps({modelValue: ['CURRENCY', 'REGION']})
    await flushPromises()
    await nextTick()
    await flushPromises()
    const allHeader = headerCheckbox(all)
    expect(allHeader.disabled).toBe(false)
    expect(allHeader.checked).toBe(true)

    allHeader.click()
    await flushPromises()
    await nextTick()
    await new Promise((resolve) => setTimeout(resolve, 20))
    await flushPromises()
    expect(all.emitted('update:modelValue')?.at(-1)?.[0]).toEqual([])
  })
})

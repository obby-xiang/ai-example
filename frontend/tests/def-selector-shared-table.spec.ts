import { describe, expect, it } from 'vitest'
import { nextTick } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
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

async function mountSelector(extraProps: Record<string, unknown> = {}, slots: Record<string, string> = {}) {
  const wrapper = mount(DefSelector, {
    attachTo: document.body,
    props: {defs: DEFS, modelValue: [], ...extraProps},
    slots,
    global: {plugins: [ElementPlus]}
  })
  await flushPromises()
  await nextTick()
  await flushPromises()
  return wrapper
}

describe('DefSelector 共享表格扩展：状态列 / 展开列 / 选择与编辑分权', () => {
  it('默认不渲染状态列与展开列（导出/AI 使用方零变化）', async () => {
    const wrapper = await mountSelector()

    expect(wrapper.get('.el-table__header').text()).not.toContain('状态')
    expect(wrapper.find('.el-table__expand-icon').exists()).toBe(false)
    expect(wrapper.findAll('.def-edit-action')).toHaveLength(0)
  })

  it('showStatus 渲染状态列并使用作用域插槽内容', async () => {
    const wrapper = await mountSelector(
        {showStatus: true, statusLabel: '状态'},
        {status: '<template #status="{ row }"><span class="status-slot" :data-code="row.code">状态-{{ row.code }}</span></template>'}
    )

    expect(wrapper.get('.el-table__header').text()).toContain('状态')
    const cells = wrapper.findAll('.status-slot')
    expect(cells.map((cell) => cell.text())).toEqual(['状态-CURRENCY', '状态-REGION'])
  })

  it('showExpand 渲染展开列，点击展开图标向父组件发出 expand-change(row, boolean)', async () => {
    const wrapper = await mountSelector(
        {showExpand: true},
        {expand: '<template #expand="{ row }"><span class="expand-slot">明细-{{ row.code }}</span></template>'}
    )

    const icons = wrapper.findAll('.el-table__body-wrapper .el-table__expand-icon')
    expect(icons).toHaveLength(2)
    await icons[0]!.trigger('click')
    await flushPromises()
    const emitted = wrapper.emitted('expand-change') as Array<[Record<string, unknown>, boolean]>
    expect(emitted).toHaveLength(1)
    expect(emitted[0]![0]).toMatchObject({code: 'CURRENCY'})
    expect(emitted[0]![1]).toBe(true)

    await icons[0]!.trigger('click')
    await flushPromises()
    const afterCollapse = wrapper.emitted('expand-change') as Array<[Record<string, unknown>, boolean]>
    expect(afterCollapse.at(-1)?.[1]).toBe(false)
  })

  it('selectionDisabled 只禁筛选与勾选，不禁止已选行的编辑按钮', async () => {
    const wrapper = await mountSelector({
      showEditAction: true,
      modelValue: ['CURRENCY'],
      selectionDisabled: true
    })

    const checkboxes = wrapper.findAll('input[type="checkbox"]').map((item) => item.element as HTMLInputElement)
    expect(checkboxes.length).toBeGreaterThan(0)
    expect(checkboxes.every((item) => item.disabled)).toBe(true)
    const search = wrapper.get('input[placeholder]').element as HTMLInputElement
    expect(search.disabled).toBe(true)

    await wrapper.findAllComponents({name: 'ElCheckbox'})[1]!.vm.$emit('change', false)
    expect(wrapper.emitted('update:modelValue')).toBeUndefined()

    const currency = wrapper.findAll('.def-edit-action')
        .find((item) => item.attributes('data-def-code') === 'CURRENCY')!
    expect(currency.attributes('disabled')).toBeUndefined()
    await currency.trigger('click')
    expect(wrapper.emitted('edit')).toEqual([['CURRENCY']])
  })

  it('editDisabled 只禁编辑按钮，勾选仍可切换', async () => {
    const wrapper = await mountSelector({
      showEditAction: true,
      modelValue: ['CURRENCY'],
      editDisabled: true
    })

    const editButtons = wrapper.findAll('.def-edit-action')
    expect(editButtons.every((item) => item.attributes('disabled') !== undefined)).toBe(true)
    await editButtons[0]!.trigger('click')
    expect(wrapper.emitted('edit')).toBeUndefined()

    const region = wrapper.findAll('.el-table__body input[type="checkbox"]')[1]!
        .element as HTMLInputElement
    expect(region.disabled).toBe(false)
    region.click()
    await flushPromises()
    expect(wrapper.emitted('update:modelValue')?.at(-1)?.[0]).toEqual(['CURRENCY', 'REGION'])
  })
})

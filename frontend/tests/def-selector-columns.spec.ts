/**
 * #10：DefSelector 只靠 showMeta / showIndex 两个布尔 prop 控制列集。
 * - 导入（默认）：字段数 + 依赖，无序号；
 * - AI 选择卡：序号，无字段数/依赖；
 * - 人工导出：无字段数/依赖，无序号。
 */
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
    fields: [
      {defCode: 'CURRENCY', code: 'code', label: '编码', fieldType: 'STRING', required: true, key: true, sortOrder: 1}
    ]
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
  return wrapper
}

describe('DefSelector 列集开关', () => {
  it('默认（导入）保留字段数与依赖，且不显示序号', async () => {
    const wrapper = await mountSelector()

    expect(wrapper.text()).toContain('字段数')
    expect(wrapper.text()).toContain('依赖')
    expect(wrapper.text()).not.toContain('序号')
  })

  it('showMeta=false 隐藏字段数与依赖', async () => {
    const wrapper = await mountSelector({showMeta: false})

    expect(wrapper.text()).not.toContain('字段数')
    expect(wrapper.text()).not.toContain('依赖')
  })

  it('showIndex=true 显示序号列', async () => {
    const wrapper = await mountSelector({showIndex: true, showMeta: false})

    expect(wrapper.text()).toContain('序号')
  })

  it('showFilters=false 时 DOM 移除层级与搜索工具条，表格与已选保持', async () => {
    const manual = await mountSelector()
    expect(manual.find('.el-radio-group').exists()).toBe(true)
    expect(manual.find('input[placeholder]').exists()).toBe(true)

    const ai = await mountSelector({showFilters: false, showMeta: false, showIndex: true, modelValue: ['CURRENCY']})
    expect(ai.find('.el-radio-group').exists()).toBe(false)
    expect(ai.find('input[placeholder]').exists()).toBe(false)
    expect(ai.find('.el-table').exists()).toBe(true)
    expect(ai.findAll('.el-table__row')).toHaveLength(DEFS.length)
    expect(ai.get('.el-table__header').text()).toContain('序号')
    expect(ai.get('.el-table__header').text()).toContain('编码')
    expect(ai.get('.el-table__header').text()).toContain('名称')
    expect(ai.get('.el-table__header').text()).toContain('层级')
    expect(ai.get('.el-table__header').text()).toContain('描述')
    expect(ai.find('.el-table__header input[type="checkbox"]').exists()).toBe(true)
    expect(ai.find('.el-checkbox.is-checked').exists()).toBe(true)
  })

  it('同一 tick 内连续取消勾选按最新集合累积（不回弹）', async () => {
    const wrapper = await mountSelector({modelValue: ['CURRENCY', 'REGION']})
    const boxes = wrapper.findAllComponents({name: 'ElCheckbox'})
    // [0]=表头全选，[1]=CURRENCY，[2]=REGION；不 await，模拟同一渲染周期内的多次 change
    boxes[1]!.vm.$emit('change', false)
    boxes[2]!.vm.$emit('change', false)

    const emitted = wrapper.emitted('update:modelValue') as string[][][]
    expect(emitted.at(-1)![0]).toEqual([])
  })

  it('父级不采纳 update:modelValue 时下一渲染周期回滚到 props', async () => {
    const wrapper = await mountSelector({modelValue: ['CURRENCY']})
    const boxes = wrapper.findAllComponents({name: 'ElCheckbox'})
    boxes[1]!.vm.$emit('change', false)

    const emitted = wrapper.emitted('update:modelValue') as string[][][]
    expect(emitted.at(-1)![0]).toEqual([])
    await nextTick()
    await flushPromises()
    expect(wrapper.props('modelValue')).toEqual(['CURRENCY'])
    expect(wrapper.find('.el-checkbox.is-checked').exists()).toBe(true)
  })
})

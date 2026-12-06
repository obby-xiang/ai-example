/**
 * #10：DefSelector 只靠 showMeta / showIndex 两个布尔 prop 控制列集。
 * - 导入（默认）：字段数 + 依赖，无序号；
 * - AI 选择卡：序号，无字段数/依赖；
 * - 人工导出：无字段数/依赖，无序号。
 */
import { describe, expect, it } from 'vitest'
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
})

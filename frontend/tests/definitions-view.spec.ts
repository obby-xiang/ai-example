/**
 * P11 · 定义页的依赖列与字段类型标签（lodash 化后的展示口径锁）。
 *
 * 现场：`dependenciesOf` 原实现用 `Set` 拼「定义自身 deps + REFERENCE 字段的 refDefCode」，
 * K3 批准换成 `uniq([...(def.deps ? [def.deps] : []), ...fieldCodes])`。两种写法都能去重，
 * 但**顺序**是用户可见面：deps 在前、字段引用按字段顺序，不能因为换集合实现而换一套顺序。
 * `typeLabel` 同批把 `FIELD_TYPES.value.find` 换成 lodash `find`，标签必须仍来自 locale。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { defineComponent } from 'vue'
import type { ConfigDefinition } from '@/types/definition'

const defsApi = vi.hoisted(() => ({ listDefinitions: vi.fn(), updateDefinition: vi.fn() }))

vi.mock('@/api/definitions', () => ({ definitionsApi: defsApi }))
vi.mock('@/utils/excel', () => ({ downloadBlob: vi.fn() }))
vi.mock('@/stores/workspace', () => ({ useWorkspaceStore: () => ({ enterPage: vi.fn() }) }))
vi.mock('vue-router', () => ({ useRouter: () => ({ push: vi.fn() }), useRoute: () => ({ query: {} }) }))
vi.mock('@/router', () => ({
  ROUTE_NAMES: { definitions: 'definitions', dataBrowser: 'data-browser' },
  default: { push: vi.fn() }
}))
vi.mock('element-plus', async (importOriginal) => {
  const actual = await importOriginal<typeof import('element-plus')>()
  return {
    ...actual,
    ElMessage: { success: vi.fn(), warning: vi.fn(), error: vi.fn() }
  }
})

import DefinitionsView from '@/views/DefinitionsView.vue'

const ButtonStub = defineComponent({
  props: { type: { type: String, default: '' }, link: Boolean, circle: Boolean, loading: Boolean },
  template: '<button v-bind="$attrs"><slot /></button>'
})

const TableStub = defineComponent({
  props: { data: { type: Array, default: () => [] } },
  provide() {
    return { elTableRows: () => this.data }
  },
  template: '<div class="table-stub"><slot /><slot v-if="!(data && data.length)" name="empty" /></div>'
})

/**
 * 列 stub：按所属表格的 data 逐行投默认插槽的 `{ row }`。
 * 缺省 stub 不传插槽入参，而本页所有列插槽都是 `#default="{ row }"` ⇒ 解构 undefined 直接崩。
 */
const ColumnStub = defineComponent({
  props: { type: { type: String, default: '' }, label: { type: String, default: '' } },
  inject: { rows: { from: 'elTableRows', default: () => () => [] } },
  template:
    '<span class="col-stub"><template v-for="(row, i) in rows()" :key="i"><slot :row="row" :$index="i" /></template></span>'
})

const InputStub = defineComponent({
  props: { modelValue: { type: [String, Number], default: '' } },
  emits: ['update:modelValue'],
  template:
    '<input :value="modelValue" v-bind="$attrs" @input="$emit(\'update:modelValue\', $event.target.value)">'
})

const stubs = {
  'el-button': ButtonStub,
  'el-drawer': defineComponent({ template: '<div class="drawer-stub"><slot /></div>' }),
  'el-table': TableStub,
  'el-table-column': ColumnStub,
  'el-tag': defineComponent({ template: '<span class="tag-stub"><slot /></span>' }),
  'el-empty': true,
  'el-input': InputStub,
  'el-select': true,
  'el-option': true,
  'el-form': true,
  'el-form-item': true,
  'el-radio-group': true,
  'el-radio-button': true,
  'el-descriptions': true,
  'el-descriptions-item': true,
  'el-divider': true,
  'el-input-number': true,
  'el-switch': true
}

function definitionFixture(): ConfigDefinition {
  return {
    code: 'ORDER',
    name: '订单',
    level: 'GLOBAL',
    sortOrder: 0,
    deps: 'DEPTOP',
    fields: [
      { defCode: 'ORDER', code: 'A', label: '字段A', fieldType: 'REFERENCE', refDefCode: 'BASE', refFieldCode: 'ID', required: false, key: false, sortOrder: 1 },
      { defCode: 'ORDER', code: 'B', label: '字段B', fieldType: 'REFERENCE', refDefCode: 'REF', refFieldCode: 'ID', required: false, key: false, sortOrder: 2 },
      { defCode: 'ORDER', code: 'C', label: '字段C', fieldType: 'REFERENCE', refDefCode: 'BASE', refFieldCode: 'CODE', required: false, key: false, sortOrder: 3 },
      { defCode: 'ORDER', code: 'D', label: '字段D', fieldType: 'STRING', required: false, key: false, sortOrder: 4 }
    ]
  }
}

beforeEach(() => {
  defsApi.listDefinitions.mockReset()
  defsApi.listDefinitions.mockResolvedValue([definitionFixture()])
  defsApi.updateDefinition.mockReset()
  defsApi.updateDefinition.mockResolvedValue(undefined)
  vi.spyOn(console, 'warn').mockImplementation(() => {})
})

describe('P11 定义页依赖列 / 类型标签', () => {
  it('依赖列是 deps 在前的去重保序文本，类型列取 locale 标签', async () => {
    const wrapper = mount(DefinitionsView, { global: { stubs } })
    await flushPromises()

    const columns = wrapper.findAll('.col-stub').map((column) => column.text())

    // deps 在前（DEPTOP），随后按字段顺序 BASE、REF；重复的 BASE（字段C）被去掉。
    expect(columns).toContain('DEPTOP、BASE、REF')
    // 类型标签走 FIELD_TYPES → locale：REFERENCE / STRING 都不是裸码。
    expect(columns).toContain('字段A(引用（跨配置）)、字段B(引用（跨配置）)、字段C(引用（跨配置）)、字段D(文本)')
    expect(wrapper.text()).not.toContain('字段A(REFERENCE)')

    wrapper.unmount()
  })

  it('编辑保存：空 options 写 null，非空按 trim 后的值=标签保序序列化', async () => {
    defsApi.listDefinitions.mockResolvedValue([{
      code: 'ORDER',
      name: '订单',
      level: 'GLOBAL',
      sortOrder: 0,
      fields: [
        { defCode: 'ORDER', code: 'STATUS', label: '状态', fieldType: 'ENUM', optionsJson: '[{"value":"A","label":"甲"}]', required: false, key: false, sortOrder: 1 }
      ]
    }])
    const wrapper = mount(DefinitionsView, { global: { stubs } })
    await flushPromises()

    /** 列表行「编辑字段」把定义灌进编辑器；保存按钮在表单外，stub 也渲染得到。 */
    const openEditor = async (): Promise<void> => {
      const button = wrapper.findAll('button').find((item) => item.text() === '编辑字段')
      expect(button).toBeDefined()
      await button?.trigger('click')
      await flushPromises()
    }
    const save = async (): Promise<void> => {
      const button = wrapper.findAll('button').find((item) => item.text() === '保存配置定义')
      expect(button).toBeDefined()
      await button?.trigger('click')
      await flushPromises()
    }
    const optionsInput = () => {
      const input = wrapper.findAll('input').find((item) => item.attributes('placeholder')?.includes('值=标签'))
      expect(input).toBeDefined()
      return input
    }

    await openEditor()
    // 只有分隔符与空白 ⇒ compact 后为空 ⇒ null（不是 "[]"）
    await optionsInput()?.setValue(' , ， ')
    await save()
    const emptyPayload = defsApi.updateDefinition.mock.calls[0]?.[1] as ConfigDefinition
    expect(emptyPayload.fields[0]?.optionsJson).toBeNull()

    await openEditor()
    // trim、去空段、标签缺省等于值、顺序保持
    await optionsInput()?.setValue(' A , ,B=乙 ')
    await save()
    const filledPayload = defsApi.updateDefinition.mock.calls[1]?.[1] as ConfigDefinition
    expect(filledPayload.fields[0]?.optionsJson).toBe('[{"value":"A","label":"A"},{"value":"B","label":"乙"}]')

    wrapper.unmount()
  })
})

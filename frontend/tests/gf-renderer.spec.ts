/**
 * FormRenderer 通用保护（迁移自旧 GF 渲染测试）：
 * a11y 关联/错误播报/首错聚焦、字段级后端错误与不可重试、草稿事件与回填、
 * 多卡 DOM 作用域与聚焦隔离、中英文 chrome 文案。
 * 夹具使用固定筛选的 text/enum 字段，不再依赖已删除的 GF 通用控件。
 */
import { afterEach, describe, expect, it } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import FormRenderer from '@/components/AiPanel/FormRenderer.vue'
import { applyLocale } from '@/locales'
import type { FormSpec, FormValueIssue } from '@/types/form-schema'

const SCHEMA: FormSpec = {
  fields: [
    {key: 'name', label: '名称', type: 'text', required: true},
    {
      key: 'mode', label: '模式', type: 'enum', required: true,
      options: [{value: 'fast', label: '快速'}, {value: 'safe', label: '安全'}]
    }
  ]
}

function mountForm(props: Record<string, unknown> = {}) {
  return mount(FormRenderer, {
    props: {schema: SCHEMA, submitting: false, error: null, ...props},
    attachTo: document.body
  })
}

afterEach(() => {
  applyLocale('zh-CN')
})

describe('FormRenderer 共用可访问性', () => {
  it('label 用 for 关联控件 id，控件带 aria 描述位', () => {
    const wrapper = mountForm()
    const label = wrapper.get('label[for="gf-field-name"]')
    expect(label.text()).toContain('名称')
    expect(label.text()).toContain('*')
    const input = wrapper.get('#gf-field-name')
    expect(input.attributes('aria-describedby')).toContain('gf-field-name-hint')
    expect(input.attributes('aria-required')).toBe('true')
    wrapper.unmount()
  })

  it('字段错误：aria-invalid=true + describedby 指向错误文案 + live region 存在', () => {
    const fieldErrors: FormValueIssue[] = [
      {key: 'name', code: 'VALUE_TYPE_MISMATCH', message: '原始技术消息'}
    ]
    const wrapper = mountForm({fieldErrors})
    const input = wrapper.get('#gf-field-name')
    expect(input.attributes('aria-invalid')).toBe('true')
    expect(input.attributes('aria-describedby')).toContain('gf-field-name-error')
    expect(wrapper.get('#gf-field-name-error').text()).toContain('取值类型不符')
    expect(wrapper.get('#gf-field-name-error').text()).not.toContain('原始技术消息')
    expect(wrapper.find('[data-testid="gf-live-region"]').exists()).toBe(true)
    wrapper.unmount()
  })

  it('提交失败聚焦首个错误字段', async () => {
    const wrapper = mountForm()
    await wrapper.get('[data-testid="gf-submit"]').trigger('click')
    await flushPromises()
    expect(document.activeElement).toBe(wrapper.get('#gf-field-name').element)
    wrapper.unmount()
  })

  it('字段级后端错误：可重试保留提交，不可重试只留取消', () => {
    const retryable = mountForm({fieldErrors: [{key: 'name', code: 'VALUE_TYPE_MISMATCH', message: 'x'}]})
    expect(retryable.find('[data-testid="gf-submit"]').exists()).toBe(true)
    retryable.unmount()

    const fatal = mountForm({fieldErrors: [{key: 'name', code: 'FORM_SCHEMA_REJECTED', message: 'x'}]})
    expect(fatal.find('[data-testid="gf-submit"]').exists()).toBe(false)
    expect(fatal.text()).toContain('已无法继续提交')
    fatal.unmount()
  })

  it('每次改动 emit draft（含当前全部值），不触发 submit', async () => {
    const wrapper = mountForm()
    await wrapper.get('#gf-field-name').setValue('张三')
    const draft = (wrapper.emitted('draft') ?? []).at(-1)?.[0] as Record<string, unknown>
    expect(draft).toMatchObject({name: '张三', mode: 'fast'})
    expect(wrapper.emitted('submit')).toBeUndefined()
    wrapper.unmount()
  })

  it('文本输入不设 200 maxlength，超过 200 的值原样 emit', async () => {
    const wrapper = mountForm()
    const input = wrapper.get('#gf-field-name')
    expect(input.attributes('maxlength')).toBeUndefined()
    const longText = 'x'.repeat(201)
    await input.setValue(longText)
    const draft = (wrapper.emitted('draft') ?? []).at(-1)?.[0] as Record<string, unknown>
    expect(draft.name).toBe(longText)
    wrapper.unmount()
  })

  it('初始草稿值回填到控件', () => {
    const wrapper = mountForm({initialValues: {name: '已填草稿', mode: 'safe'}})
    expect((wrapper.get('#gf-field-name').element as HTMLInputElement).value).toBe('已填草稿')
    expect((wrapper.get('#gf-field-mode').element as HTMLSelectElement).value).toBe('safe')
    wrapper.unmount()
  })

  it('多卡 DOM 作用域与聚焦隔离', async () => {
    const Parent = {
      components: {FormRenderer},
      template: `
        <div>
          <div ref="first"><FormRenderer :schema="schema" :submitting="false" :error="null" tool-call-id="a" /></div>
          <div ref="second"><FormRenderer :schema="schema" :submitting="false" :error="null" tool-call-id="b" /></div>
        </div>`,
      data: () => ({schema: SCHEMA})
    }
    const wrapper = mount(Parent, {attachTo: document.body})
    expect(wrapper.find('[data-testid="gf-field-a-name"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="gf-field-b-name"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="gf-form-a"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="gf-form-b"]').exists()).toBe(true)

    const first = wrapper.find('[data-testid="gf-form-a"]')
    await first.get('[data-testid="gf-submit"]').trigger('click')
    await flushPromises()
    expect(first.element.contains(document.activeElement)).toBe(true)
    expect(wrapper.find('[data-testid="gf-form-b"]').element.contains(document.activeElement)).toBe(false)
    wrapper.unmount()
  })

  it('切到 en-US 后 chrome 文案为英文', () => {
    applyLocale('en-US')
    const wrapper = mountForm()
    expect(wrapper.get('[data-testid="gf-submit"]').text()).toBe('Submit')
    expect(wrapper.get('[data-testid="gf-cancel"]').text()).toBe('Cancel')
    expect(wrapper.get('#gf-field-name-hint').text()).toContain('required')
    wrapper.unmount()
  })
})

/**
 * L-92 同页两卡：字段作用域（DOM id 不撞车 / 聚焦不串卡）。
 * 真实同页形态 = 上一轮只读历史卡 + 本轮待填编辑卡；只读回放卡之间也必须各占一套 id。
 */
describe('L-92 同页两卡：字段作用域（DOM id 不撞车 / 聚焦不串卡）', () => {
  const ROUND2 = 'call-r2'
  const mounted: Array<() => void> = []

  function mountCard(props: Record<string, unknown>) {
    const wrapper = mountForm(props)
    mounted.push(() => wrapper.unmount())
    return wrapper
  }

  afterEach(() => {
    while (mounted.length > 0) mounted.pop()?.()
  })

  function idsOf(wrapper: ReturnType<typeof mountForm>): string[] {
    return wrapper.findAll('[id]').map((element) => element.attributes('id') ?? '')
  }

  it('「上一轮只读卡 + 本轮待填卡」：DOM id 不撞车、全页交互 #gf-field-name 只有一个', () => {
    const round1 = mountCard({readonly: true, initialValues: {name: '上一轮值', mode: 'safe'}})
    const round2 = mountCard({toolCallId: ROUND2})

    const live = round2.find(`[data-testid="gf-field-${ROUND2}-name"]`)
    expect(live.exists()).toBe(true)
    // 交互卡 id 保持历史形态（既有用例与外部锚点依赖 #gf-field-<key>）
    expect(live.attributes('id')).toBe('gf-field-name')

    const stale = round1.find('[data-testid$="-name"]')
    expect(stale.exists()).toBe(true)
    expect(stale.attributes('id')).not.toBe('gf-field-name')
    expect(stale.attributes('data-testid')).not.toBe(live.attributes('data-testid'))

    // 同页 #gf-field-name / label[for] 各只有一个 ⇒ getElementById 不再取到历史卡
    expect(document.querySelectorAll('[id="gf-field-name"]')).toHaveLength(1)
    expect(document.querySelectorAll('label[for="gf-field-name"]')).toHaveLength(1)

    // 两卡的控件 id 全集无重复
    const ids = [...idsOf(round1), ...idsOf(round2)]
    expect(new Set(ids).size).toBe(ids.length)
  })

  it('只读回放卡之间也各占一套 id（多轮历史卡不撞车）', () => {
    const first = mountCard({readonly: true, initialValues: {name: '旧一'}})
    const second = mountCard({readonly: true, initialValues: {name: '旧二'}})

    const firstId = first.find('[data-testid$="-name"]').attributes('id')
    const secondId = second.find('[data-testid$="-name"]').attributes('id')
    expect(firstId).toBeTruthy()
    expect(secondId).toBeTruthy()
    expect(firstId).not.toBe(secondId)
    // 只读卡不占交互卡的固定 id
    expect(document.querySelectorAll('[id="gf-field-name"]')).toHaveLength(0)

    const ids = [...idsOf(first), ...idsOf(second)]
    expect(new Set(ids).size).toBe(ids.length)
  })

  it('首错聚焦落在本卡内：同页已有同 key 的只读卡时不串卡', async () => {
    const stale = mountCard({readonly: true})
    const live = mountCard({toolCallId: ROUND2})

    await live.find('[data-testid="gf-submit"]').trigger('click')
    await flushPromises()

    expect(document.activeElement?.id).toBe('gf-field-name')
    expect(live.element.contains(document.activeElement)).toBe(true)
    expect(stale.element.contains(document.activeElement)).toBe(false)
  })
})

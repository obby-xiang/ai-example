#!/usr/bin/env node
/**
 * E2E 门禁专用「上游替身」（M2-T1.2；设计草案 §3.2/§5.1/§5.2）。
 *
 * 作用：CI 内替代真实模型，让 `scripts/verify-e2e.ps1` 的 29 个用例在**零密钥、零外网**下确定性通过。
 * 后端只需 `AI_BASE_URL=http://127.0.0.1:<port>` + 任意非空 `AI_API_KEY` 占位串即可把上游整体指向本桩
 * （后端的可用性判据只看 key 是否非空，不看 key 真假，见 ai/config/AiAvailability）。
 *
 * 用途边界（重要）：
 *   - 本桩是**产品链路的替身**，不是模型行为的替身。CI 全绿只证明「桩给出的表单/工具调用被产品链路正确
 *     消费」，**不证明模型服从率**（设计草案 §4.3：GFSKIP=0 在桩下由构造保证，属恒真式而非观测）。
 *   - 真模型的 E2E 维持本地手动跑（S5d 裁决 #3）。
 *
 * 零依赖：只用 Node 内置模块（self-check 会断言这一点），单文件可直接 `node scripts/ci/stub-upstream.mjs`。
 *
 * 收敛契约（设计草案 §3.3，硬要求——后端工具循环<b>无迭代上限</b>，桩必须自证终止）：
 *   ① **披露清单驱动**：目标工具必须出现在本请求 `tools[]` 里才允许发起调用，否则退化为文本轮
 *      （避免"调用未披露工具 → 后端以 SCOPE_NOT_DISCLOSED 回灌 → 桩再调同一个 → 请求风暴"）；
 *   ② **每个会话轮次的上游调用上限**（`convergence.maxCallsPerTurn`，默认 6）：越界只发文本；
 *   ③ **续轮只发文本**：**本轮**已出现 `role=tool` 消息（即最后一条 `user` 之后有工具结果）时不再发起
 *      工具调用；历史带来的工具结果不算续轮（上一轮的工具结果已进历史、其后又有新用户消息 ⇒ 那是新轮，
 *      必须照常下发 tool_calls，否则新用户轮的首次请求会被误判成续轮 —— L-84）；
 *   ④ **解析失败不猜**：任何识别/解析失败一律以文本收尾（宁可让用例 FAIL，也不制造请求风暴）。
 *   `--self-check` 用"首轮→工具调用、续轮→文本、新用户轮（历史带工具结果）→工具调用"的模拟循环逐条证明上述四条成立。
 *
 * 记录契约（可归因性，设计草案 §5.2.4）：每请求落 `<dir>/req-NN.json`（请求原文）、
 * `.tools.txt`（本请求实际披露的工具名清单）、`.head.txt`（模型可见消息摘要）、
 * `.decision.json`（桩本轮的判定：路由 id / 工具名 / 理由）——"桩坏 / 产品坏"的区分依据；
 * `.events.jsonl` 记录请求、每个成功 res.write 的结构化 chunk 摘要（含 late 帧）与唯一结局，
 * 不保存原始 chunk/raw 字段。摘要仅含 done、choice 索引/finishReason/content/reasoning 标志、
 * 工具 id/type/name、正文/reasoning/arguments 的 sha256+Unicode 码点 length 及数值 usage；
 * choices 上限 32、单 chunk toolCalls 总上限 64，超限失败。序号为 request=0、成功记录
 * chunks=1..N、outcome=N+1；正常 res.end 等待 finished 结算，异步写错误同样只记 write-error，
 * broken/killed 分类不变（只新增落盘，不改默认帧）。
 *
 * usage 形状（上下文统计与压缩专项 §5.8；E2E-CTX-1..4 的确定性底座）：
 *   提示词里带 `usage-shape=<last|repeat|zero-last|none>` 即按该形状发 usage（**请求级**开关，
 *   与 `--violate-form-type` 同族；不带标记 = `last` = 改造前的行为，帧逐字节不变）：
 *     last      末个 usage-only 帧发一份真值（基线）
 *     repeat    **每个 content 分片都挂同一份**（治"每块重复被累加放大"）
 *     zero-last 首个分片真值 + **末个 usage-only 帧 0/0/0**（治"直读末帧把真值读成 0"）
 *     none      整轮不发 usage（产品必须回退估算：`est=true` / `source=estimate`）
 *   数值唯一取数点 = `stub-routes.json` 的 `usageShapes`（verify-e2e.ps1 读同一份 ⇒ 不会漂移）；
 *   `--self-check` 段 ⑧ 逐形状断言帧形态与标记解析。
 *
 * 用法：
 *   node scripts/ci/stub-upstream.mjs --port 18399 --dir <dir> [--routes <stub-routes.json>]
 *   node scripts/ci/stub-upstream.mjs --self-check [--routes <stub-routes.json>]
 *   [--violate-form-keys | --violate-form-type]   # 违规模式，默认关闭（裁决 #8，仅缺陷注入与 GF6 用例开启）
 *     --violate-form-keys：全局（S7 缺陷注入口径不变）；
 *     --violate-form-type：**请求级**——只有提示词明写"把字段 type 故意写成 html"的用例（GF6）触发，
 *       不连带污染共用 GF-FILTER 路由的 GF1/GF3/GF4（T4-4 裁决 4）。
 *
 * 故障注入与命名轮蓝本（E2E 批① §4.6；与 `usage-shape` 同族的**请求级**开关，提示词标记选择）：
 *   turn-text / turn-interleave      确定性文本轮 / 文本↔工具交错轮（段序基线）
 *   break-at-seq=K                   写满 K 帧后销毁 socket（不发 [DONE]）
 *   stall-frames=<ms>                帧间静默；stall-headers=<ms> 写响应头前静默
 *   kill-stream=<ms>                 到点销毁 socket（上游 TCP 断）
 *   slow-tool=<ms>                   工具轮首帧前静默；slow-reader 慢生产者（20 帧 × 250ms）
 *   multi-card=<n>                   一条消息 n 个 tool_calls（id 互异）
 *   huge-frame=<bytes> / tool-loop=<n>   单帧字节数 / 连续 n 次工具调用
 *   reasoning=<chars>                思考分片：正文分片之前插 1–2 个 `reasoning_content` 分片
 *                                   （L-91 的上游侧形态；0/缺省 = 关闭，帧逐字节不变）
 *   response-boundary=<case>         独立响应边界验证：late-reasoning / second-tool-aggregate /
 *                                   multi-choice / cancel-before-complete / timeline-nonprefix；
 *                                   只发上游 chunk，应用帧仍由产品生成
 *   context-overflow / summary-500   越窗 400（措辞取产品 ContextOverflow.MARKERS）/ 摘要请求 500
 *   gf-seven-types / gf-linkage / gf-deep-linkage / gf-longtext
 *                                   GF 路由开关（stub-routes.json 的 GF-* 路由）
 *   【AIE2E-X-02】/【AIE2E-X-03】    安全面探针（L-137）：X-02 发**跨分片**的假密钥串、X-03 发**完整**假
 *                                   PEM 块 —— 让 ps1 的输出侧断言有对象（此前桩回复不含探针串，旧断言
 *                                   仍绿属"没被触发"的空断言）。只认这两个请求级标记，其余请求零漂移；
 *                                   探针串均为测试用假串（前缀拆分构造，避免入库被密钥规则误报）。
 *   开关名与默认值的唯一取数点 = `stub-routes.json` 的 `faults.switches`（`--self-check` ⑨ 断言表与实现不漂移）；
 *   未带标记的请求走改造前路径，帧逐字节不变。
 */

import http from 'node:http'
import fs from 'node:fs'
import path from 'node:path'
import { createHash } from 'node:crypto'
import { finished } from 'node:stream/promises'
import { fileURLToPath } from 'node:url'

const HERE = path.dirname(fileURLToPath(import.meta.url))

// ── 命令行 ─────────────────────────────────────────────────────────────────

const argv = process.argv.slice(2)

function arg(name, fallback) {
  const i = argv.indexOf(`--${name}`)
  return i >= 0 && argv[i + 1] !== undefined && !argv[i + 1].startsWith('--') ? argv[i + 1] : fallback
}

function flag(name) {
  return argv.includes(`--${name}`)
}

const PORT = Number(arg('port', '18399'))
const DIR = arg('dir', path.resolve(process.cwd(), 'stub-dump'))
const ROUTES_PATH = arg('routes', path.join(HERE, 'stub-routes.json'))
const SELF_CHECK = flag('self-check')
const VIOLATE_FORM_KEYS = flag('violate-form-keys')
const VIOLATE_FORM_TYPE = flag('violate-form-type')

// ── 生成式表单白名单：固定配置选择 schema 的【桩内副本】────────────────────────
// 事实源：
//   - backend/src/main/java/com/example/configmgr/ai/form/GenerativeFormRules.java（白名单与上限）
//   - backend/src/main/java/com/example/configmgr/ai/form/FormPurposes.java（唯一 purpose）
//   - frontend/src/types/form-schema.ts（共享渲染字段类型 / KEY_PATTERN / 危险键 / 选择卡契约）
// 固定 schema（产品有意收窄，不回扩通用表单）：
//   purpose=SELECT_DEFINITIONS，fields 恰一字段 defCodes/multi_select/required=true，
//   options 为完整目录（value/label），可选 defaultValue 为其去重子集。
// `--self-check` ③ 读取上述事实源逐值对账；缺常量或口径漂移即红。
const FORBIDDEN_KEYS = ['__proto__', 'constructor', 'prototype']
const FIELD_TYPES = ['text', 'enum', 'multi_select']
const SELECTION_PURPOSE = 'SELECT_DEFINITIONS'
const SELECTION_FIELD_KEY = 'defCodes'
const SELECTION_FIELD_TYPE = 'multi_select'
const SELECTION_DISPLAY_SNAPSHOT_KEY = 'definitionDisplaySnapshot'
const FORM_ATTRIBUTES = ['purpose', 'title', 'fields']
const FIELD_ATTRIBUTES = ['key', 'label', 'type', 'required', 'defaultValue', 'options']
const OPTION_ATTRIBUTES = ['value', 'label']
const KEY_PATTERN = /^[A-Za-z_][A-Za-z0-9_]{0,39}$/

const MAX_TITLE_CHARS = 100
const MAX_LABEL_CHARS = 100
const MAX_OPTION_TEXT_CHARS = 100
const MAX_FORM_CHARS = 1048576
const MAX_RESULT_CHARS = 8000
const MAX_SNAPSHOT_ROWS = 1000
const MAX_SNAPSHOT_CHARS = 1048576
const FIXTURE_SELECTION_OPTIONS = [
  { value: 'MERP_HTAX_SS_010', label: '计税交易事件类型配置' },
  { value: 'MERP_HTAX_SS_020', label: '计税要素配置' },
  { value: 'MERP_HTAX_SS_030', label: '计税单元配置' },
  { value: 'MERP_HTAX_SS_040', label: '税制配置' },
  { value: 'MERP_HTAX_SS_050', label: '税种配置' },
  { value: 'MERP_HTAX_SS_060', label: '税务属性配置' },
  { value: 'MERP_HTAX_SS_070', label: '税务管辖区配置' },
  { value: 'MERP_HTAX_SS_080', label: '抵扣税码配置' },
  { value: 'MERP_HTAX_SS_090', label: '税码配置' },
  { value: 'MERP_HTAX_SS_100', label: '税决定码配置' },
  { value: 'MERP_HTAX_SS_110', label: '计税公式配置' },
  { value: 'MERP_HTAX_SS_115', label: '值集配置' },
  { value: 'MERP_HTAX_SS_120', label: '映射集配置' },
  { value: 'MERP_HTAX_SS_130', label: '税则推导条件配置' },
  { value: 'MERP_HTAX_SS_140', label: '税则配置' },
  { value: 'MERP_HTAX_SS_150', label: '例外税率配置' },
  { value: 'MERP_HTAX_SS_180', label: '税区类型配置' },
  { value: 'MERP_HTAX_SS_190', label: '税区配置' },
  { value: 'MERP_HTAX_SS_200', label: '涉税要素结构配置' },
  { value: 'MERP_HTAX_SS_210', label: '税务扩展类型配置' },
  { value: 'MERP_HTAX_SS_220', label: '税务地址别名配置' },
  { value: 'MERP_HTAX_SS_230', label: '税务日历配置' },
  { value: 'MERP_HTAX_SS_240', label: '通用要素原子服务配置' },
  { value: 'MERP_HTAX_SS_250', label: '通用要素转换服务出入口配置' },
  { value: 'MERP_HTAX_SS_260', label: '通用要素转换服务规则配置' },
  { value: 'MERP_HTAX_SS_160', label: '计税要素转换规则配置' },
  { value: 'MERP_HTAX_SS_170', label: '计税要素转换场景配置' }
]

// ── 路由表 ─────────────────────────────────────────────────────────────────

function loadRoutes(file) {
  const raw = fs.readFileSync(file, 'utf8')
  const parsed = JSON.parse(raw)
  if (!parsed || typeof parsed !== 'object') throw new Error('路由表不是 JSON 对象')
  return parsed
}

/** 当前唯一合法的配置选择表单（白名单常量集中在此构造，供 createEntryForm 与自检正例共用）。 */
function selectionForm(options = FIXTURE_SELECTION_OPTIONS, title = null) {
  const form = { purpose: SELECTION_PURPOSE }
  if (typeof title === 'string' && title.trim() !== '') {
    form.title = title.slice(0, MAX_TITLE_CHARS)
  }
  form.fields = [{
    key: SELECTION_FIELD_KEY,
    label: '配置项',
    type: SELECTION_FIELD_TYPE,
    required: true,
    options: options.map((option) => ({ ...option }))
  }]
  return form
}

/** 固定选择 schema 的完整校验（与 GenerativeFormRules 同口径；返回问题清单）。 */
function selectionFormIssues(form) {
  const issues = []
  if (!form || typeof form !== 'object' || Array.isArray(form)) {
    return ['form 必须是对象']
  }
  for (const name of Object.keys(form)) {
    if (!FORM_ATTRIBUTES.includes(name)) issues.push(`form 含白名单外属性 ${name}`)
  }
  if (form.purpose !== SELECTION_PURPOSE) issues.push(`purpose=${form.purpose} 必须为 ${SELECTION_PURPOSE}`)
  if (form.title !== undefined) {
    if (typeof form.title !== 'string') issues.push('title 必须是文本')
    else if (form.title.length > MAX_TITLE_CHARS) issues.push(`title 过长（>${MAX_TITLE_CHARS} 字符）`)
  }
  const formChars = JSON.stringify(form).length
  if (formChars > MAX_FORM_CHARS) issues.push(`form 序列化 ${formChars} 字符，超过上限 ${MAX_FORM_CHARS}`)
  if (!Array.isArray(form.fields)) {
    issues.push('fields 必须是数组')
    return issues
  }
  if (form.fields.length !== 1) issues.push(`fields 必须恰好 1 个字段（实得 ${form.fields.length}）`)
  for (const field of form.fields) {
    if (!field || typeof field !== 'object' || Array.isArray(field)) {
      issues.push('字段必须是对象')
      continue
    }
    for (const name of Object.keys(field)) {
      if (!FIELD_ATTRIBUTES.includes(name)) issues.push(`字段含白名单外属性 ${name}`)
    }
    if (typeof field.key !== 'string' || !KEY_PATTERN.test(field.key)) issues.push(`字段 key 不合法：${field.key}`)
    if (FORBIDDEN_KEYS.includes(field.key)) issues.push(`字段 key ${field.key} 是原型污染键`)
    if (field.key !== SELECTION_FIELD_KEY) issues.push(`字段 key 必须为 ${SELECTION_FIELD_KEY}（实得 ${field.key}）`)
    if (typeof field.label !== 'string' || field.label.trim() === '') {
      issues.push('字段 label 必填且不得为空')
    } else if (field.label.length > MAX_LABEL_CHARS) {
      issues.push(`字段 label 过长（>${MAX_LABEL_CHARS} 字符）`)
    }
    if (field.type !== SELECTION_FIELD_TYPE) {
      issues.push(`字段 type 必须为 ${SELECTION_FIELD_TYPE}（实得 ${field.type}）`)
    }
    if (field.required !== true) issues.push('字段 required 必须为 true')
    const optionValues = new Set()
    if (!Array.isArray(field.options) || field.options.length === 0) {
      issues.push('字段 options 必填且非空')
    } else {
      for (const option of field.options) {
        if (!option || typeof option !== 'object' || Array.isArray(option)) {
          issues.push('选项必须是对象形态')
          continue
        }
        for (const name of Object.keys(option)) {
          if (!OPTION_ATTRIBUTES.includes(name)) issues.push(`选项含白名单外属性 ${name}`)
        }
        const value = typeof option.value === 'string' ? option.value : ''
        if (value.trim() === '') {
          issues.push('选项 value 必填且不得为空')
        } else {
          if (value.length > MAX_OPTION_TEXT_CHARS) {
            issues.push(`选项 value 过长（>${MAX_OPTION_TEXT_CHARS} 字符）`)
          }
          if (optionValues.has(value)) issues.push(`选项 value 重复：${value}`)
          optionValues.add(value)
        }
        if (option.label !== undefined
          && (typeof option.label !== 'string' || option.label.length > MAX_OPTION_TEXT_CHARS)) {
          issues.push('选项 label 非文本或过长')
        }
      }
    }
    if (field.defaultValue !== undefined) {
      if (!Array.isArray(field.defaultValue)) {
        issues.push('defaultValue 必须是数组')
      } else {
        const seen = new Set()
        for (const item of field.defaultValue) {
          if (typeof item !== 'string' || item.trim() === '') {
            issues.push('defaultValue 每项必须是非空文本')
            continue
          }
          if (seen.has(item)) issues.push(`defaultValue 不得重复：${item}`)
          seen.add(item)
          if (!optionValues.has(item)) issues.push(`defaultValue 含不在选项内的值：${item}`)
        }
      }
    }
  }
  return issues
}

/**
 * 选择表单实际提交值（`driveCreateEntryForm` 与自检共用同一构造）：
 * 选一个合法 defCode，并附带覆盖全部 options 的 definitionDisplaySnapshot。
 */
function selectionSubmissionFor(form, preferredCode = null) {
  const field = Array.isArray(form?.fields) ? form.fields[0] : null
  const options = Array.isArray(field?.options) ? field.options : []
  const values = options.map((option) => String(option?.value ?? '')).filter((value) => value.length > 0)
  if (values.length === 0) {
    throw new Error('selection form has no non-empty options')
  }
  const selected = typeof preferredCode === 'string' && values.includes(preferredCode)
    ? preferredCode : values[0]
  const definitionDisplaySnapshot = options.map((option) => {
    const code = String(option.value)
    const label = typeof option.label === 'string' && option.label.trim() !== '' ? option.label : code
    return { code, name: label, level: 'L1', description: label, selected: code === selected }
  })
  return { defCodes: [selected], definitionDisplaySnapshot }
}

/** 固定选择回灌结果校验（与 GenerativeFormRules.resultIssues 同口径，供实际提交值自证）。 */
function selectionResultIssues(form, result) {
  const issues = []
  if (!result || typeof result !== 'object' || Array.isArray(result)) return ['回灌结果必须是 JSON 对象']
  for (const name of Object.keys(result)) {
    if (name !== SELECTION_FIELD_KEY && name !== SELECTION_DISPLAY_SNAPSHOT_KEY) issues.push(`未知字段：${name}`)
  }
  const field = Array.isArray(form?.fields) ? form.fields[0] : null
  const optionValues = new Set((Array.isArray(field?.options) ? field.options : [])
    .map((option) => option?.value).filter((value) => typeof value === 'string' && value.trim() !== ''))
  const defCodes = result[SELECTION_FIELD_KEY]
  if (!Array.isArray(defCodes)) {
    issues.push('defCodes 必须是数组')
  } else if (defCodes.length === 0) {
    issues.push('defCodes 至少选择 1 项')
  } else {
    const seen = new Set()
    for (const item of defCodes) {
      if (typeof item !== 'string' || item.trim() === '') issues.push('defCodes 每项必须是非空文本')
      else {
        if (seen.has(item)) issues.push(`defCodes 不得重复：${item}`)
        seen.add(item)
        if (!optionValues.has(item)) issues.push(`defCodes 含不在选项内的值：${item}`)
      }
    }
  }
  const ordinary = { ...result }
  delete ordinary[SELECTION_DISPLAY_SNAPSHOT_KEY]
  if (JSON.stringify(ordinary).length > MAX_RESULT_CHARS) issues.push(`普通回灌过大（>${MAX_RESULT_CHARS}）`)
  const snapshot = result[SELECTION_DISPLAY_SNAPSHOT_KEY]
  if (!Array.isArray(snapshot)) {
    issues.push(`${SELECTION_DISPLAY_SNAPSHOT_KEY} 必填且必须是数组`)
  } else {
    if (snapshot.length > MAX_SNAPSHOT_ROWS) issues.push(`快照行数超过 ${MAX_SNAPSHOT_ROWS}`)
    if (JSON.stringify(snapshot).length > MAX_SNAPSHOT_CHARS) issues.push(`快照过大（>${MAX_SNAPSHOT_CHARS}）`)
    const seenCodes = new Set()
    const selectedCodes = new Set()
    for (const row of snapshot) {
      if (!row || typeof row !== 'object' || Array.isArray(row)
        || Object.keys(row).length !== 5 || !Object.hasOwn(row, 'code') || !Object.hasOwn(row, 'name')
        || !Object.hasOwn(row, 'level') || !Object.hasOwn(row, 'description')
        || !Object.hasOwn(row, 'selected') || typeof row.selected !== 'boolean') {
        issues.push('快照每行必须恰含 code/name/level/description/selected 五字段且 selected 为布尔')
        continue
      }
      if (typeof row.code !== 'string' || row.code.length === 0 || row.code.length > 64) issues.push('快照 code 非法')
      if (typeof row.name !== 'string' || row.name.length > 128) issues.push('快照 name 非法')
      if (typeof row.level !== 'string' || row.level.length === 0 || row.level.length > 16) issues.push('快照 level 非法')
      if (typeof row.description !== 'string' || row.description.length > 512) issues.push('快照 description 非法')
      if (typeof row.code === 'string') {
        if (seenCodes.has(row.code)) issues.push(`快照 code 重复：${row.code}`)
        seenCodes.add(row.code)
        if (!optionValues.has(row.code)) issues.push(`快照 code 不在选项内：${row.code}`)
        if (row.selected) selectedCodes.add(row.code)
      }
    }
    if (seenCodes.size !== optionValues.size || [...optionValues].some((code) => !seenCodes.has(code))) {
      issues.push('快照必须覆盖当次 options 的全量行')
    }
    const selectedDefs = new Set(Array.isArray(defCodes) ? defCodes.filter((item) => typeof item === 'string') : [])
    if (selectedCodes.size !== selectedDefs.size || [...selectedDefs].some((code) => !selectedCodes.has(code))) {
      issues.push('快照 selected=true 项必须与 defCodes 精确一致')
    }
  }
  return issues
}

/** 深度扫描敏感/危险键（撤销原型污染的入口，路由表里出现即视为缺陷）。 */
function forbiddenKeyPaths(value, trail = '$', out = []) {
  if (value === null || typeof value !== 'object') return out
  for (const key of Object.keys(value)) {
    if (FORBIDDEN_KEYS.includes(key)) out.push(`${trail}.${key}`)
    forbiddenKeyPaths(value[key], `${trail}.${key}`, out)
  }
  return out
}

/**
 * 违规模式（默认关闭）：故意把合法桩改成"坏桩"，用于归因链路验证与 GF6 用例。
 * 两种形态刻意对应两条不同的产品侧分支：
 *   - `--violate-form-keys`：GF-FILTER 选择表单缺 options（schema 漂移）→ 脚本记 SKIP。**全局生效**（S7 缺陷注入口径不变）。
 *   - `--violate-form-type`：字段类型越白名单（html）→ 产品入参闸门拒绝（REJECTED_ARGUMENTS）。
 *     **请求级生效**（T4-4 裁决 4）：违规注入只在"提示词本身要求违规"的用例路径上触发（见
 *     {@link VIOLATION_REQUEST_MARKER}），不连带污染 GF1/GF3/GF4 —— 它们与 GF6 共用 GF-FILTER
 *     路由，若在进程启动期全局改模板，这几个用例会一起被注入而整棒红。
 */
function applyViolation(routes) {
  if (!VIOLATE_FORM_KEYS) return []
  const applied = []
  for (const route of routes.routes || []) {
    if (route.id !== 'GF-FILTER') continue
    const field = route.arguments?.form?.fields?.[0]
    if (!field) continue
    delete field.options
    applied.push('violate-form-keys：GF-FILTER 选择字段缺少 options')
  }
  return applied
}

/**
 * `--violate-form-type` 的请求级开关：命中该标记的请求才注入"字段类型越白名单"。
 * GF6（`verify-e2e.ps1` 的入参闸门用例）的提示词明写"把其中一个字段的 type 故意写成 html"，
 * 其余 GF 用例的提示词不含该字样 —— 于是"用例级开关"由提示词本身承担（桩不猜调用方身份）。
 */
const VIOLATION_REQUEST_MARKER = /故意写成\s*html/

/** 命中则就地改 decision.args 里的 scope 字段类型（args 是 route.arguments 的深拷贝，不改路由表）。 */
function applyRequestViolation(decision, body) {
  if (!VIOLATE_FORM_TYPE || decision.kind !== 'tool_call' || decision.route !== 'GF-FILTER') return null
  const asked = messagesOf(body).some(
    (m) => m?.role === 'user' && VIOLATION_REQUEST_MARKER.test(textOf(m) || '')
  )
  if (!asked) return null
  const target = (decision.args?.form?.fields || []).find((f) => f.key === SELECTION_FIELD_KEY)
  if (!target) return null
  target.type = 'html'
  return `violate-form-type（请求级）：GF-FILTER 的 ${SELECTION_FIELD_KEY} 字段类型改为 html（越白名单）`
}

// ── usage 形状（上下文统计与压缩专项 §5.8：E2E-CTX-1..4 的确定性底座）──────────
// 与 `--violate-form-type` 同族的**请求级**开关：由提示词里的 `usage-shape=<mode>` 标记选择，
// 不猜调用方身份、不影响未带标记的请求（既有 29 用例的帧逐字节不变）。
// 五种形状（`stub-routes.json` 的 `usageShapes` 是唯一取数点，E2E 脚本读同一份）：
//   last      —— 末块 usage（基线：改造前桩就发这一份）
//   repeat    —— **每块都挂同一份 usage**（治"累加放大"，对标业界 1.7M tokens 事故）
//   big       —— 与 repeat 同形态、真值更大（11000/200）：C13 起前缀主导守卫要求窗口 ≥ 22K，
//                在那个窗口段里 repeat(4321) 连 L1 的 70% 都够不到
//   zero-last —— 中间块真值 + **末块 0/0/0**（治"直读末帧"把真值读成 0）
//   none      —— **完全不发 usage**（产品必须回退估算：`est=true` / `source=estimate`）
const USAGE_SHAPE_MARKER = /usage-shape=(last|repeat|big|zero-last|none)\b/
const USAGE_SHAPE_NAMES = ['last', 'repeat', 'big', 'zero-last', 'none']
const USAGE_SHAPE_DEFAULTS = {
  last: { promptTokens: 1200, completionTokens: 40, totalTokens: 1240, cachedTokens: 640, reasoningTokens: 16 },
  repeat: { promptTokens: 4321, completionTokens: 77, totalTokens: 4398, cachedTokens: 2048, reasoningTokens: 12 },
  big: { promptTokens: 11000, completionTokens: 200, totalTokens: 11200 },
  'zero-last': { promptTokens: 3100, completionTokens: 50, totalTokens: 3150 },
  none: {}
}

/** 形状表：路由表（或任意外部 routes 文件）里缺项/无该键时回落内建默认值 —— 向后兼容。 */
function usageShapes() {
  const declared = ROUTES.usageShapes || {}
  const out = {}
  for (const name of USAGE_SHAPE_NAMES) out[name] = { ...USAGE_SHAPE_DEFAULTS[name], ...(declared[name] || {}) }
  return out
}

/** 本请求要求的形状；未带标记 / 未知值一律 `last`（默认形状 = 改造前行为）。 */
function usageShapeOf(body) {
  const userText = textOf(lastMessageWithRole(messagesOf(body), 'user'))
  const hit = USAGE_SHAPE_MARKER.exec(userText || '')
  return hit ? hit[1] : 'last'
}

/** 形状的 `usage` 负载（OpenAI 兼容形态；数值全取自上表，不在帧里写裸数字）。 */
function usageOf(shape) {
  const usage = {
    prompt_tokens: shape.promptTokens,
    completion_tokens: shape.completionTokens,
    total_tokens: shape.totalTokens
  }
  if (shape.cachedTokens) usage.prompt_tokens_details = { cached_tokens: shape.cachedTokens }
  if (shape.reasoningTokens) usage.completion_tokens_details = { reasoning_tokens: shape.reasoningTokens }
  return usage
}

// ── 故障注入与命名轮蓝本（E2E 批① §4.6 的桩开关；与 usage-shape 同族的**请求级**开关）──
// 口径（与既有 35 用例零耦合的硬要求）：开关只由**提示词标记**选择，标记之外的请求
// 走改造前的路径，帧逐字节不变。开关名与默认值不在本文件写死 —— 事实源是
// `stub-routes.json` 的 `faults.switches`（用例与桩读同一份 ⇒ 不会两边各写一套）。
//
// 七个桩层开关（§4.6 行 1–7、9、10）：
//   turn-text / turn-interleave  命名轮蓝本（段序基线 / t→tool→t→tool 交错）
//   break-at-seq=K               写满 K 帧后销毁 socket（不发 [DONE]）
//   stall-frames=<ms>            首帧后每帧前静默 ms（45s 静默判定）
//   stall-headers=<ms>           写响应头前静默 ms（建连看门狗）
//   kill-stream=<ms>             到点销毁 socket（上游 TCP 断）
//   slow-tool=<ms>               工具轮首个 tool_calls 帧前静默 ms
//   multi-card=<n>               一条 assistant 消息里 n 个 tool_calls（id 互异）
//   huge-frame=<bytes>           单个 delta 帧 N 字节
//   reasoning=<chars>            思考分片：正文分片之前插 1–2 个 `delta.reasoning_content` 分片
//                                （0 = 关闭；与 huge-frame 可同开，超 64KB 的思考文本保持单片
//                                ⇒ 覆盖产品帧侧字段级截断面）
//   tool-loop=<n>                连续 n 次工具调用（步数上限）
//   context-overflow             上游回 400 + 越窗措辞（ContextOverflow.MARKERS 命中）
//   summary-500                  arm 后下一条摘要请求回 500
//   slow-reader                  慢生产者：20 帧 × 250ms（配合双订阅验隔离）
//
// 批③b 细分注入（L-67~ 系列解耦）：上面三个延迟开关各自罩住"整条链路的一个大段"，
// 用例要的往往是其中一小段。故按**段**拆成三个只命中一段的开关（与既有开关互不牵连，
// 未带标记的请求帧逐字节不变）：
//   slow-first-byte=<ms>         只慢首包：响应头之后、首帧之前（文本轮同样生效）
//   slow-tool-exec=<ms>          只慢工具执行段：工具轮 / 工具续轮（上下文有 role=tool）的首帧
//   slow-tail-frames=<ms>        只慢帧间·收尾段：仅工具续轮的帧间静默（首帧不延迟）
//   late-frames=<n>              [DONE] 之后继续推 n 帧（S-12 迟到帧闸门）
//
// 请求级工具路由与 epoch 注入（同为**提示词标记**选择，不受 faults 数值表管辖）：
//   tool=<name>&args=<json>      直接指定本轮要调的工具与入参；仍受 requiresTools 披露闸约束
//   epoch=<nonce-N>              把工具入参里已有的 epoch 写成该 token（`stub-routes.json` 仍声明该开关）
//
// 非桩层开关（`faults.switches` 里标 layer=script）：`fe-tool-hang` 由用例的
// 挂起处理器停住；桩只提供触发面（下发工具/表单），不在桩里伪造业务结果 —— 否则"桩绿=产品绿"的假象。
const FAULT_VALUE_SWITCHES = ['break-at-seq', 'stall-frames', 'stall-headers', 'kill-stream', 'slow-tool',
  'multi-card', 'huge-frame', 'tool-loop', 'slow-first-byte', 'slow-tool-exec', 'slow-tail-frames',
  'late-frames', 'reasoning', 'usage-grow']
const FAULT_FLAG_SWITCHES = ['turn-text', 'turn-interleave', 'context-overflow', 'summary-500', 'slow-reader',
  'fail-503-once']
const FAULT_SWITCHES = [...FAULT_VALUE_SWITCHES, ...FAULT_FLAG_SWITCHES]
/** 非数值标记类开关：`usage-shape=<enum>` / `tool=…&args=…` / `epoch=<token>`（各自独立解析式）。 */
const REQUEST_LEVEL_SWITCHES = ['usage-shape', 'request-tool', 'epoch']
const FAULT_MARKER = new RegExp(`(?:^|[\\s【（(,，】：:])(${FAULT_SWITCHES.join('|')})(?:=(\\d+))?(?![\\w-])`, 'g')

/** 本请求要求的故障开关（`{name: number|true}`）；无标记 = 空对象 = 改造前行为。 */
function faultsOf(body) {
  const text = textOf(lastMessageWithRole(messagesOf(body), 'user'))
  const out = {}
  if (!text) return out
  FAULT_MARKER.lastIndex = 0
  for (const m of text.matchAll(FAULT_MARKER)) {
    const [, name, value] = m
    out[name] = FAULT_VALUE_SWITCHES.includes(name) && value !== undefined ? Number(value) : true
  }
  return out
}

const RESPONSE_BOUNDARY_MARKER = /\bresponse-boundary=(late-reasoning|second-tool-aggregate|multi-choice|cancel-before-complete|timeline-nonprefix)\b/
const RESPONSE_BOUNDARY_NAMES = ['late-reasoning', 'second-tool-aggregate', 'multi-choice', 'cancel-before-complete', 'timeline-nonprefix']
const TIMELINE_NONPREFIX_MARKER = /\btimeline-nonprefix\b/

/** 独立响应边界用例的请求级标记；无标记或未知值一律走既有路径。 */
function responseBoundaryOf(body) {
  const text = textOf(lastMessageWithRole(messagesOf(body), 'user'))
  const hit = text ? RESPONSE_BOUNDARY_MARKER.exec(text) : null
  if (hit) return hit[1]
  return text && TIMELINE_NONPREFIX_MARKER.test(text) ? 'timeline-nonprefix' : null
}

/** 开关默认值（`stub-routes.json` 的 `faults.switches[*].default`；缺失回落内建同值）。 */
const FAULT_DEFAULTS = { 'break-at-seq': 2, 'stall-frames': 95000, 'stall-headers': 30000, 'kill-stream': 3000,
  'slow-tool': 130000, 'multi-card': 3, 'huge-frame': 102400, 'tool-loop': 26,
  'slow-first-byte': 8000, 'slow-tool-exec': 8000, 'slow-tail-frames': 1200, 'late-frames': 2,
  // reasoning：数值空间以 0 起，0 = 关闭；裸标记（无 `=<chars>`）因此也是关闭，
  // 这是刻意的 —— 既有用例的精确帧数断言只在"开关关闭"这一种状态下有意义。
  reasoning: 0, 'usage-grow': 800 }

/** 命名轮蓝本的确定性文本（段序基线与"迟到帧不写"用例共用；长度 > 120 字以覆盖多个 delta）。 */
const TURN_TEXT = '命名轮蓝本：这是一段确定性文本，用于验证纯文本流的帧序完整性（start 恰 1 / delta ≥ 1 / done 恰 1），'
  + '以及 done 之后零帧的迟到帧闸门。文本按 24 字符切片发送，切片数由本串长度决定，不依赖模型。'

/** 开关的数值取值：`name=5` → 5；只写 `name`（无值）→ 表内默认值（不把 `true` 当 1 用）。 */
function numericFault(faults, name) {
  const v = faults[name]
  if (typeof v === 'number') return v
  return FAULT_DEFAULTS[name] ?? 0
}

/**
 * 故障对"写出计划"的影响 —— **纯函数**（`--self-check` 直接断言，不起服务）：
 * `{ headerDelayMs, firstByteDelayMs, toolExecDelayMs, firstFrameDelayMs, frameGapMs, tailFrameGapMs,
 *    killAfterMs, breakAtFrame, lateFrames }`。
 * `breakAtFrame = K` 表示只写前 K 帧就销毁 socket；`killAfterMs > 0` 表示定时销毁。
 *
 * `round` 是本请求的段身份（`kind` = 判定结果，`hasToolResult` = 上下文里是否已有工具结果）：
 *   - `slow-first-byte`（首包段）与段身份无关，任何一轮都生效；
 *   - `slow-tool-exec`（工具执行段）只在工具轮 / 工具续轮生效；
 *   - `slow-tail-frames`（帧间·收尾段）只在工具续轮生效（首帧不延迟）。
 * 不传 `round` 时三个新开关一律不生效 ⇒ 既有调用点与自检的旧断言逐值不变。
 */
function writePlan(faults, round = {}) {
  const toolSegment = round.kind === 'tool_call' || round.kind === 'tool_seq' || round.hasToolResult === true
  const tailSegment = round.hasToolResult === true
  return {
    headerDelayMs: faults['stall-headers'] ? numericFault(faults, 'stall-headers') : 0,
    firstFrameDelayMs: faults['slow-tool'] ? numericFault(faults, 'slow-tool') : 0,
    firstByteDelayMs: faults['slow-first-byte'] ? numericFault(faults, 'slow-first-byte') : 0,
    toolExecDelayMs: faults['slow-tool-exec'] && toolSegment ? numericFault(faults, 'slow-tool-exec') : 0,
    frameGapMs: faults['stall-frames'] ? numericFault(faults, 'stall-frames') : (faults['slow-reader'] ? 250 : 0),
    tailFrameGapMs: faults['slow-tail-frames'] && tailSegment ? numericFault(faults, 'slow-tail-frames') : 0,
    killAfterMs: faults['kill-stream'] ? numericFault(faults, 'kill-stream') : 0,
    breakAtFrame: faults['break-at-seq'] ? numericFault(faults, 'break-at-seq') : 0,
    lateFrames: faults['late-frames'] ? numericFault(faults, 'late-frames') : 0
  }
}

/**
 * 请求级工具路由（`tool=<name>&args=<json>`）。
 *
 * 为什么要有：`L-02~L-08` 这些「某工具被调一次会怎样」的用例，在桩里没有对应的提示词路由，
 * 每加一条路由都要重编路由表并受"每路由一次"台账约束。请求级标记把"调哪个工具、带什么入参"
 * 交给提示词，用例自述意图，桩只做**披露闸 + 参数解析**（不猜调用方身份）。
 *
 * 解析规则：`tool=` 后接工具名；可选 `&args=` 后接一个**平衡括号**的 JSON 对象（允许嵌套、
 * 允许字符串里出现 `}`）。缺 JSON / 括号不平衡 / 非对象 ⇒ 返回 `badArgs`，调用方退化为文本轮。
 */
const REQUEST_TOOL_MARKER = /\btool=([A-Za-z_][A-Za-z0-9_]{0,63})\b/

/** 从 `text[from]`（必须是 `{`）起取平衡括号片段（按字符串/转义状态跳过括号）；不平衡返回 null。 */
function balancedJson(text, from) {
  let depth = 0
  let inString = false
  let escaped = false
  for (let i = from; i < text.length; i++) {
    const ch = text[i]
    if (inString) {
      if (escaped) escaped = false
      else if (ch === '\\') escaped = true
      else if (ch === '"') inString = false
      continue
    }
    if (ch === '"') inString = true
    else if (ch === '{') depth += 1
    else if (ch === '}') {
      depth -= 1
      if (depth === 0) return text.slice(from, i + 1)
    }
  }
  return null
}

const REQUEST_TOOL_SEQ_MARKER = /\btool-seq=([A-Za-z_][A-Za-z0-9_]{0,63}),([A-Za-z_][A-Za-z0-9_]{0,63})\b/

/**
 * 请求级逐笔工具序列：`tool-seq=<nameA>,<nameB>`，可选 `&seq-args=<json 对象>`
 * （只作用于首笔；第二笔固定空参）。解析失败返回 `badArgs`，调用方退化为文本轮。
 */
function requestToolSeqOf(body) {
  const text = textOf(lastMessageWithRole(messagesOf(body), 'user'))
  if (!text) return null
  const m = REQUEST_TOOL_SEQ_MARKER.exec(text)
  if (!m) return null
  const names = [m[1], m[2]]
  const rest = text.slice(m.index + m[0].length)
  const argsMark = /^&seq-args=/.exec(rest)
  if (!argsMark) return { names, args: {} }
  const from = rest.indexOf('{', argsMark[0].length)
  if (from < 0) return { names, args: {}, badArgs: '缺少 JSON 对象' }
  const json = balancedJson(rest, from)
  if (json === null) return { names, args: {}, badArgs: 'JSON 括号不平衡' }
  const parsed = safeJson(json)
  if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
    return { names, args: {}, badArgs: 'JSON 不是对象' }
  }
  return { names, args: parsed }
}

const HOST_DEF_SELECT_MARKER = /(?:^|\s)host-def-select(?:\s|$)/

/**
 * 请求级宿主定义表单衔接（`host-def-select`）：本轮已收到宿主定义表单（host-def-form-*）
 * 的提交结果、但还没有 select_definitions 结果时，代替通用“续轮只文本”短路，恰好补发一次
 * select_definitions，入参取表单真实提交的 defCodes。成功选择后的下一轮恢复文本。
 * 仍受产品工具清单与披露闸约束。
 */
function hostDefSelectMarker(body) {
  const text = textOf(lastMessageWithRole(messagesOf(body), 'user'))
  return !!text && HOST_DEF_SELECT_MARKER.test(text)
}

/** 从宿主定义表单的工具结果里取 defCodes：兼容前缀文字 + tool_result 信封 + 字符串化 message。 */
function defCodesFromToolResult(content) {
  const outer = extractJsonObject(content)
  if (!outer) return []
  const pick = (value) => Array.isArray(value?.defCodes)
    ? value.defCodes.filter((code) => typeof code === 'string')
    : []
  const direct = pick(outer)
  if (direct.length > 0) return direct
  for (const key of ['message', 'result', 'data']) {
    const value = outer[key]
    const parsed = typeof value === 'string' ? extractJsonObject(value) : (value && typeof value === 'object' ? value : null)
    const codes = pick(parsed)
    if (codes.length > 0) return codes
  }
  return []
}

function hostDefSelectDecision(messages, disclosed, routes, bucket) {
  const start = messages.map((m) => m?.role).lastIndexOf('user')
  const round = messages.slice(start + 1)
  const calls = round.flatMap((m) => (m?.tool_calls ?? []).map((call) => ({ id: call.id, name: call.function?.name })))
  if (calls.some((call) => call.name === 'select_definitions')) return null
  const results = round.filter((m) => m?.role === 'tool')
  const defResult = results.find((m) => String(m.tool_call_id || '').startsWith('host-def-form-'))
  if (!defResult) return null
  if (!disclosed.has('select_definitions')) return null
  const productTools = new Set(Array.isArray(routes.productTools) ? routes.productTools : [])
  if (!productTools.has('select_definitions')) return null
  const defCodes = defCodesFromToolResult(defResult.content)
  if (defCodes.length === 0) return null
  bucket.hostDefSelected = true
  return { kind: 'tool_call', tool: 'select_definitions', args: { codes: defCodes }, route: 'HOST-DEF-SELECT',
    reason: `宿主定义表单提交后补发 select_definitions（${defCodes.join(',')}）` }
}

function requestToolOf(body) {  const text = textOf(lastMessageWithRole(messagesOf(body), 'user'))
  if (!text) return null
  const m = REQUEST_TOOL_MARKER.exec(text)
  if (!m) return null
  const name = m[1]
  const rest = text.slice(m.index + m[0].length)
  const argsMark = /^&args=/.exec(rest)
  if (!argsMark) return { name, args: {} }
  const from = rest.indexOf('{', argsMark[0].length)
  if (from < 0) return { name, args: {}, badArgs: '缺少 JSON 对象' }
  const json = balancedJson(rest, from)
  if (json === null) return { name, args: {}, badArgs: 'JSON 括号不平衡' }
  const parsed = safeJson(json)
  if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
    return { name, args: {}, badArgs: 'JSON 不是对象' }
  }
  return { name, args: parsed }
}

/**
 * 请求级 epoch 注入（`epoch=<nonce-N>`）：把工具入参里**已有的** `epoch` 键换成提示词给的 token
 * （不新增键）。`stub-routes.json` 的 faults.switches 仍声明该开关，故实现保留；
 * 当前 E2E/验证脚本已无调用方。
 */
const EPOCH_MARKER = /\bepoch=([a-z0-9]{6}-\d{1,6})\b/

function epochOf(body) {
  const text = textOf(lastMessageWithRole(messagesOf(body), 'user'))
  const m = text ? EPOCH_MARKER.exec(text) : null
  return m ? m[1] : null
}

/** 把指令里的 epoch 写进工具入参；返回是否真的改写（未改写的请求落盘件逐字节不变）。 */
function applyEpoch(decision, epoch) {
  if (!epoch || decision.kind !== 'tool_call') return false
  if (!decision.args || typeof decision.args !== 'object' || Array.isArray(decision.args)) return false
  if (!Object.prototype.hasOwnProperty.call(decision.args, 'epoch')) return false
  decision.args.epoch = epoch
  decision.epoch = epoch
  return true
}

/** 交错轮：一条消息里 text→tool_calls（`t→tool` 半段），下一轮再来一次（`tool→t` 半段）。 */
function interleaveRound(text, tool, args, callId, model, round) {
  return [
    chunk({ role: 'assistant', content: '' }, null, model),
    chunk({ content: text }, null, model),
    chunk({
      tool_calls: [{
        index: 0,
        id: callId,
        type: 'function',
        function: { name: tool, arguments: JSON.stringify(args) }
      }]
    }, null, model),
    chunk({}, 'tool_calls', model),
    'data: [DONE]\n\n'
  ].map((f) => f)
}

/** 多卡轮：n 个 tool_calls（id 互异）落在同一条 assistant 消息里（H-04 的"一批多张待决卡"）。 */
function multiToolRound(tool, args, callId, model, n) {
  const calls = []
  for (let i = 0; i < n; i++) {
    calls.push({
      index: i,
      id: `${callId}-${i + 1}`,
      type: 'function',
      function: { name: tool, arguments: JSON.stringify(args) }
    })
  }
  return [
    chunk({ role: 'assistant', content: '' }, null, model),
    chunk({ tool_calls: calls }, null, model),
    chunk({}, 'tool_calls', model),
    'data: [DONE]\n\n'
  ]
}

/** 大帧轮：**单个** delta 帧携带 N 字节（帧侧 64KB 上限与 JSON 合法性的注入面）。 */
function hugeTextRound(bytes, model) {
  const unit = '大帧注入面ABCDEFGHIJ'
  const text = unit.repeat(Math.ceil(bytes / unit.length)).slice(0, Math.max(1, bytes))
  return [
    chunk({ role: 'assistant', content: '' }, null, model),
    chunk({ content: text }, null, model),
    chunk({}, 'stop', model),
    'data: [DONE]\n\n'
  ]
}

/** 越窗错误体：措辞取产品 `ContextOverflow.MARKERS` 里"只在这一种情况下出现"的短语。 */
const OVERFLOW_BODY = {
  error: {
    message: "This model's maximum context length is 200000 tokens. However, your messages resulted in 300001 tokens.",
    type: 'invalid_request_error',
    code: 'context_length_exceeded'
  }
}

/**
 * 摘要请求识别（`ContextSummaryClient` 的五段摘要指令：摘要材料标记 + 有序五段段名；
 * 与产品提示词同源，不猜调用方身份）。
 */
const SUMMARY_REQUEST = /本次新增非 reasoning 材料：[\s\S]*目标与约束[\s\S]*已完成动作[\s\S]*未完成[\s\S]*关键事实与数字[\s\S]*下一步建议/

/** `summary-500` 的 arm 状态：mark 命中后，**下一条**摘要请求 500 并解除（一次性，可重 arm）。 */
const summaryFault = { armedUntilMs: 0 }

/**
 * `fail-503-once` 的一次性台账（按会话指纹）：同一轮只 503 一次，第二次起正常回帧 ——
 * 这是 S-07「首请求 503、次请求 200」的确定性底座（重试退避的**可观测**面 = attempts≥2）。
 */
const failOnceSeen = new Set()

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, Math.max(0, ms)))
}


// ── 请求解析辅助 ───────────────────────────────────────────────────────────

function safeJson(text) {
  try {
    return JSON.parse(text)
  } catch {
    return undefined
  }
}

function toolNames(body) {
  const tools = Array.isArray(body?.tools) ? body.tools : []
  return tools.map((t) => t?.function?.name).filter((n) => typeof n === 'string' && n.length > 0)
}

function messagesOf(body) {
  return Array.isArray(body?.messages) ? body.messages : []
}

function lastMessageWithRole(messages, role) {
  for (let i = messages.length - 1; i >= 0; i--) {
    if (messages[i]?.role === role) return messages[i]
  }
  return null
}

function textOf(message) {
  if (!message) return ''
  const content = message.content
  if (typeof content === 'string') return content
  if (Array.isArray(content)) {
    return content.map((p) => (typeof p === 'string' ? p : p?.text ?? '')).join('')
  }
  return ''
}

/**
 * 工具结果内容的 JSON 反解（设计草案 §2.4 的形状细节）：内容可能是对象、被序列化过一层的字符串、
 * 或"前缀文字 + JSON"的混合体——故先按 JSON 解（最多两层），再用括号配对取首个平衡的 `{...}`。
 */
function extractJsonObject(raw) {
  if (raw === null || raw === undefined) return null
  if (typeof raw === 'object') return Array.isArray(raw) ? null : raw
  if (typeof raw !== 'string') return null
  let value = raw.trim()
  for (let depth = 0; depth < 2; depth++) {
    const parsed = safeJson(value)
    if (parsed === undefined) break
    if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) return parsed
    if (typeof parsed === 'string') {
      value = parsed.trim()
      continue
    }
    break
  }
  const start = value.indexOf('{')
  if (start < 0) return null
  let depth = 0
  let inString = false
  let escape = false
  for (let i = start; i < value.length; i++) {
    const ch = value[i]
    if (escape) {
      escape = false
      continue
    }
    if (ch === '\\') {
      escape = true
      continue
    }
    if (ch === '"') {
      inString = !inString
      continue
    }
    if (inString) continue
    if (ch === '{') depth++
    else if (ch === '}') {
      depth--
      if (depth === 0) {
        const candidate = safeJson(value.slice(start, i + 1))
        return candidate && typeof candidate === 'object' && !Array.isArray(candidate) ? candidate : null
      }
    }
  }
  return null
}

/** 从用户消息里取任务号：优先"任务 <n>"，退化为首个数字串。 */
function extractTaskId(text) {
  const explicit = /任务\s*(\d+)/.exec(text || '')
  if (explicit) return Number(explicit[1])
  const loose = /(\d+)/.exec(text || '')
  return loose ? Number(loose[1]) : null
}

/** 占位符替换：整串 `${taskId}` 换成数字，否则按字符串插值。 */
function resolveArguments(value, vars) {
  if (typeof value === 'string') {
    const whole = /^\$\{(\w+)\}$/.exec(value)
    if (whole) return vars[whole[1]] ?? null
    return value.replace(/\$\{(\w+)\}/g, (_, k) => String(vars[k] ?? ''))
  }
  if (Array.isArray(value)) return value.map((v) => resolveArguments(v, vars))
  if (value && typeof value === 'object') {
    const out = {}
    for (const [k, v] of Object.entries(value)) out[k] = resolveArguments(v, vars)
    return out
  }
  return value
}

// ── 判定（桩的大脑；纯函数，供 --self-check 直接调用） ─────────────────────

/** 会话指纹：首条 user 消息（同一提示词的重试会在 messages 长度回退时被识别为新轮次）。 */
function fingerprint(messages) {
  const first = messages.find((m) => m?.role === 'user')
  return (textOf(first) || '(空)').slice(0, 160)
}

function formatValue(value) {
  if (Array.isArray(value)) return value.map((v) => formatValue(v)).join(', ')
  if (typeof value === 'boolean') return value ? 'true' : 'false'
  if (value === null || value === undefined) return ''
  if (typeof value === 'object') return JSON.stringify(value)
  return String(value)
}

const CLOSING_TEXT = '好的，本轮已完成，请查看上方的结果。'

/** 续轮的文本收尾：把最后一次工具结果里的值按 key=值 原样回报（满足 Gf-Assert-Echo）。 */
function echoText(messages) {
  const toolMessage = lastMessageWithRole(messages, 'tool')
  const parsed = extractJsonObject(textOf(toolMessage))
  if (!parsed) return CLOSING_TEXT
  const keys = Object.keys(parsed)
  if (keys.length === 0) return CLOSING_TEXT
  const lines = ['已按 key=值 原样回报：']
  for (const key of keys) lines.push(`${key}=${formatValue(parsed[key])}`)
  return lines.join('\n')
}

/**
 * 续轮要「复述**本轮全部**工具结果」的路由（2026-10-31，GF2 收尾）。
 *
 * 真实模型在同一轮里收到多个工具结果时会一起复述；桩的默认策略仍是只回显**最后一个**（{@link echoText}）。
 * GF2 续轮可能出现多个工具结果同批进模型（回灌成功 + 同轮其它已结算结果）—— 只回显最后一个会把
 * 回填值从助手文本里彻底抹掉，`Gf-Assert-Echo` 无值可断言。故只对这些**路由**的轮次逐条复述（按本
 * 提示词的轮次台账 `bucket.used` 判定，见 {@link decide}），其余路由的续轮文本逐字节不变。
 */
const ECHO_ALL_ROUND_ROUTES = new Set(['GF-CLARIFY'])

/**
 * 逐条复述本轮工具结果（仅供 {@link ECHO_ALL_ROUND_ROUTES} 命中的轮次使用）：每个可解析的工具结果
 * 各出一段 `key=值`；多于一个结果时在段首标注序号与来源，保持输出确定。
 */
function echoRoundText(messages) {
  const results = roundToolResults(messages)
  const labels = results.map((m) => String(m?.name || m?.tool_call_id || 'tool'))
  const blocks = []
  results.forEach((message, index) => {
    const parsed = extractJsonObject(textOf(message))
    if (!parsed) return
    const keys = Object.keys(parsed)
    if (keys.length === 0) return
    const lines = []
    if (results.length > 1) lines.push(`[${index + 1}/${results.length}] ${labels[index]}`)
    for (const key of keys) lines.push(`${key}=${formatValue(parsed[key])}`)
    blocks.push(lines.join('\n'))
  })
  if (blocks.length === 0) return CLOSING_TEXT
  return ['已按 key=值 原样回报（本轮全部工具结果）：', ...blocks].join('\n')
}

/**
 * **本轮**已出现的工具结果 = 最后一条 `user` 消息之后的 `role=tool`（收敛契约 ③ 的判据）。
 *
 * 判据必须按「本轮起点」裁，不能按「上下文里有没有 role=tool」：新用户轮的上下文同样带着
 * 上一轮的工具结果（L-75 起取消轮也会落配对的 `role=tool`）⇒ 按上下文裁会把新轮的首次请求
 * 误判成续轮、永不下发 tool_calls（L-84）。没有 user 消息时（探活/异常请求）退化为「全部工具结果
 * 都算本轮」，与旧判据同义。
 */
function roundToolResults(messages) {
  let start = 0
  for (let i = messages.length - 1; i >= 0; i--) {
    if (messages[i]?.role === 'user') {
      start = i + 1
      break
    }
  }
  return messages.slice(start).filter((m) => m?.role === 'tool')
}

/**
 * 本轮判定。返回 `{kind, ...}`；调用方只认 `tool_call` 与 `text` 两种。
 *
 * @param body    上游请求体（OpenAI 兼容）
 * @param routes  路由表
 * @param turns   会话轮次台账（跨请求累积；收敛契约的载体）
 * @param overrides 自检用的注入项（{messages, tools}），不传则取自 body
 */
function decide(body, routes, turns, overrides = {}) {
  const messages = overrides.messages ?? messagesOf(body)
  const disclosed = new Set(overrides.tools ?? toolNames(body))
  const maxCalls = Number(routes.convergence?.maxCallsPerTurn ?? 6)

  const fp = fingerprint(messages)
  let bucket = turns.get(fp)
  if (!bucket) {
    bucket = { calls: 0, lastLen: -1, used: [], requestToolUsed: '' }
    turns.set(fp, bucket)
  }
  // 同一提示词的新轮次（重试/换会话）：**仅当消息数严格回退**时才视为新轮次并清零台账。
  // 等长（后端 ResilientChatService 流失败后原样重发同一请求的真实形态）不得清零——
  // 否则 calls 与 used 双双重置，轮次上限与"每路由一次"两道闸会被系统性绕过（红队问题 1）。
  if (messages.length < bucket.lastLen) {
    bucket.calls = 0
    bucket.used = []
    bucket.requestToolUsed = ''
  }
  bucket.lastLen = messages.length
  bucket.calls += 1

  if (hostDefSelectMarker(body) && !bucket.hostDefSelected) {
    const hostDecision = hostDefSelectDecision(messages, disclosed, routes, bucket)
    if (hostDecision) return hostDecision
  }
  if (roundToolResults(messages).length > 0) {
    // 收敛契约 ③：本轮已出现工具结果 = 续轮，只发文本。
    // 回显策略按本提示词的轮次台账（`bucket.used` = 本轮已命中的路由，即发起那几次工具调用的路由）：
    // 只有 ECHO_ALL_ROUND_ROUTES 里的路由逐条复述本轮全部结果，其余仍只回显最后一个（逐字节不变）。
    const echoesAll = bucket.used.some((id) => ECHO_ALL_ROUND_ROUTES.has(id))
    return {
      kind: 'text',
      text: echoesAll ? echoRoundText(messages) : echoText(messages),
      reason: '续轮（本轮已出现工具结果）'
    }
  }
  if (bucket.calls > maxCalls) {
    // 收敛契约 ②：轮次上限兜底
    return { kind: 'text', text: CLOSING_TEXT, reason: `超出轮次上限 ${maxCalls}` }
  }
  const userText = textOf(lastMessageWithRole(messages, 'user'))
  if (!userText) {
    return { kind: 'text', text: CLOSING_TEXT, reason: '无用户消息（探活/异常请求）' }
  }
  // 请求级工具路由（`tool=<name>&args=<json>`）：提示词自述要调什么；
  // 披露闸（收敛契约 ①）与产品工具清单两道闸先行，任一不过 ⇒ 退化为文本轮（不制造请求风暴）。
  const wanted = requestToolOf(body)
  if (wanted) {
    const productTools = new Set(Array.isArray(routes.productTools) ? routes.productTools : [])
    if (!productTools.has(wanted.name)) {
      return { kind: 'text', text: CLOSING_TEXT, reason: `请求级工具 ${wanted.name} 不在产品工具清单（productTools）` }
    }
    if (!disclosed.has(wanted.name)) {
      return { kind: 'text', text: CLOSING_TEXT, reason: `请求级工具 ${wanted.name} 未在本轮披露清单（requiresTools 闸）` }
    }
    if (wanted.badArgs) {
      return { kind: 'text', text: CLOSING_TEXT, reason: `请求级工具 ${wanted.name} 入参不可解：${wanted.badArgs}` }
    }
    if (bucket.requestToolUsed === wanted.name) {
      // 幂等闸（收敛契约 ② 的请求级版本）：同一提示词只发一次工具调用，
      // 流失败后的原样重试因此不会变成"同一轮反复调工具"的请求风暴。
      return { kind: 'text', text: CLOSING_TEXT, reason: `请求级工具 ${wanted.name} 已在本提示词发过（幂等闸）` }
    }
    // 台账（每路由一次）只记路由表路由：请求级标记不占用 route.id 名额，
    // 同提示词的下一轮由幂等闸 + "续轮只发文本"两条契约收口。
    bucket.requestToolUsed = wanted.name
    return { kind: 'tool_call', tool: wanted.name, args: wanted.args, route: 'REQUEST-TOOL',
      reason: `请求级工具标记 tool=${wanted.name}` }
  }
  // 请求级逐笔工具序列（`tool-seq=<nameA>,<nameB>` 可选 `&seq-args=<json>`）：
  // 一条 assistant 消息里两个**不同** tool_calls（首笔用 seq-args，第二笔空参），
  // 用于"首笔 W/J/P 失败 → 第二笔普通 UPSTREAM_FAILED skipped"的批策略验收。
  const sequence = requestToolSeqOf(body)
  if (sequence) {
    const productTools = new Set(Array.isArray(routes.productTools) ? routes.productTools : [])
    const undisclosed = sequence.names.find((name) => !productTools.has(name) || !disclosed.has(name))
    if (undisclosed) {
      return { kind: 'text', text: CLOSING_TEXT, reason: `逐笔序列工具 ${undisclosed} 不在产品工具或本轮披露清单` }
    }
    if (sequence.badArgs) {
      return { kind: 'text', text: CLOSING_TEXT, reason: `逐笔序列入参不可解：${sequence.badArgs}` }
    }
    const sequenceKey = `tool-seq:${sequence.names.join(',')}`
    if (bucket.requestToolUsed === sequenceKey) {
      return { kind: 'text', text: CLOSING_TEXT, reason: '逐笔序列已在本提示词发过（幂等闸）' }
    }
    bucket.requestToolUsed = sequenceKey
    return { kind: 'tool_seq', calls: sequence.names.map((name, index) => ({ name, args: index === 0 ? sequence.args : {} })),
      route: 'REQUEST-SEQ', reason: `请求级逐笔序列 tool-seq=${sequence.names.join(',')}` }
  }
  for (const route of routes.routes || []) {
    const requires = Array.isArray(route.match?.requiresTools) ? route.match.requiresTools : []
    // 收敛契约 ①：披露清单先行——未披露的工具不允许发起调用
    if (requires.length === 0 || !requires.every((t) => disclosed.has(t))) continue
    const needles = Array.isArray(route.match?.messageAny) ? route.match.messageAny : []
    if (!needles.some((n) => userText.includes(n))) continue
    if (bucket.used.includes(route.id)) continue
    let args
    try {
      args = resolveArguments(route.arguments ?? {}, { taskId: extractTaskId(userText) })
    } catch (err) {
      // 收敛契约 ④：解析失败不猜，退化为文本
      return { kind: 'text', text: CLOSING_TEXT, reason: `路由 ${route.id} 参数解析失败：${err.message}` }
    }
    bucket.used.push(route.id)
    return { kind: 'tool_call', tool: route.tool, args, route: route.id, reason: `命中路由 ${route.id}` }
  }
  return { kind: 'text', text: CLOSING_TEXT, reason: '未命中任何路由（文本收尾）' }
}

// ── SSE 帧 ─────────────────────────────────────────────────────────────────

let frameSeq = 0

function chunk(delta, finishReason = null, model = 'ci-stub', usage = null) {
  const body = {
    id: `chatcmpl-stub-${++frameSeq}`,
    object: 'chat.completion.chunk',
    created: Math.floor(Date.now() / 1000),
    model,
    choices: [{ index: 0, delta, finish_reason: finishReason }]
  }
  // 只有形状 repeat / zero-last 会走这条分支；其余情况该键不写，既有请求的帧逐字节不变
  if (usage) body.usage = usage
  return `data: ${JSON.stringify(body)}\n\n`
}

/** usage-only 帧（`choices: []` + usage）：OpenAI `stream_options.include_usage` 的形态。 */
function usageChunk(usage, model) {
  return `data: ${JSON.stringify({
    id: `chatcmpl-stub-${++frameSeq}`,
    object: 'chat.completion.chunk',
    created: Math.floor(Date.now() / 1000),
    model,
    choices: [],
    usage
  })}\n\n`
}

/** 末块 0/0/0：直读末帧的实现会把它当真值（`ContextMeter` 的 R1 必须跳过）。 */
const ZERO_USAGE = { prompt_tokens: 0, completion_tokens: 0, total_tokens: 0 }

/**
 * 思考分片（`delta.reasoning_content`，OpenAI 兼容线的 snake_case）：L-91 的**上游侧**形态。
 *
 * 桩只发上游 chunk，不发 SSE 帧 —— `reasoning_content` → `delta{kind:'reasoning'}`
 * 与段边界（`message_start/message_end{kind:'reasoning'}`）是产品侧
 * `ResilientChatService#consume` + `SseChatEmitter#reasoningDelta` 的职责。
 *
 * 分片数 1–2：短思考拆 2 片（覆盖"多片累加 + `message_end.chars` 合计"）；
 * 已达帧侧 64KB 闸的思考文本保持**单片** —— 那正是产品字段级截断
 * （`truncated/truncatedReason`）的观测面，拆两片反而把每片压回闸下、观测面消失。
 */
const REASONING_UNIT = '思考注入面：先核对费率口径与章节位置，再给出结论；本段由桩按需重复填充。'
const REASONING_FRAME_CAP = 64 * 1024

function reasoningChunks(chars, model) {
  const total = Math.max(0, Math.floor(Number(chars) || 0))
  if (total <= 0) return []
  const text = REASONING_UNIT.repeat(Math.ceil(total / REASONING_UNIT.length)).slice(0, total)
  if (text.length <= 1 || text.length > REASONING_FRAME_CAP) {
    return [chunk({ reasoning_content: text }, null, model)]
  }
  const cut = Math.ceil(text.length / 2)
  return [
    chunk({ reasoning_content: text.slice(0, cut) }, null, model),
    chunk({ reasoning_content: text.slice(cut) }, null, model)
  ]
}

/**
 * 文本轮：分片 content → finish_reason=stop → usage 帧 → [DONE]（硬规范②：必须有终帧）。
 *
 * `shapeName` 决定 usage 的落点（形状表见 {@link usageShapes}）：
 *   - `last`（默认）：只在末个 usage-only 帧发一份 —— 改造前的既有行为，逐字节不变；
 *   - `repeat`：**每个 content 分片都挂同一份**，末帧再挂一次（每块重复）；
 *   - `zero-last`：首个 content 分片挂真值，末个 usage-only 帧挂 0/0/0；
 *   - `none`：整轮不发 usage（产品必须回退估算）。
 */
let usageGrowCalls = 0

function textRound(text, model, shapeName = 'last', grow = 0) {
  const shapes = usageShapes()
  const name = USAGE_SHAPE_NAMES.includes(shapeName) ? shapeName : 'last'
  const usage = name === 'none' ? null : usageOf(shapes[name])
  if (usage && grow) {
    const step = typeof grow === 'number' ? grow : FAULT_DEFAULTS['usage-grow']
    usageGrowCalls += 1
    usage.prompt_tokens += step * usageGrowCalls
    usage.total_tokens = usage.prompt_tokens + usage.completion_tokens
  }
  const out = [chunk({ role: 'assistant', content: '' }, null, model)]
  const pieces = String(text).match(/[\s\S]{1,24}/g) || [String(text)]
  pieces.forEach((piece, index) => {
    const attach = usage && (name === 'repeat' || name === 'big' || (name === 'zero-last' && index === 0))
    out.push(attach ? chunk({ content: piece }, null, model, usage) : chunk({ content: piece }, null, model))
  })
  out.push(chunk({}, 'stop', model))
  if (usage) out.push(usageChunk(name === 'zero-last' ? ZERO_USAGE : usage, model))
  out.push('data: [DONE]\n\n')
  return out
}

/** 工具轮：单帧聚合 tool_calls（index=0 一次给全）→ finish_reason=tool_calls → [DONE]。 */
function toolRound(tool, args, callId, model) {
  return [
    chunk({ role: 'assistant', content: '' }, null, model),
    chunk({
      tool_calls: [{
        index: 0,
        id: callId,
        type: 'function',
        function: { name: tool, arguments: JSON.stringify(args) }
      }]
    }, null, model),
    chunk({}, 'tool_calls', model),
    'data: [DONE]\n\n'
  ]
}

function multiNamedToolRound(calls, callId, model) {
  return [
    chunk({ role: 'assistant', content: '' }, null, model),
    chunk({ content: '序列验收：首笔确认被拒绝，后续调用应按上游失败跳过。' }, null, model),
    chunk({
      tool_calls: calls.map((call, index) => ({
        index,
        id: `${callId}-${index + 1}`,
        type: 'function',
        function: { name: call.name, arguments: JSON.stringify(call.args) }
      }))
    }, null, model),
    chunk({}, 'tool_calls', model),
    'data: [DONE]\n\n'
  ]
}

const TIMELINE_NONPREFIX_TEXT = ['甲段独立内容', '乙段不是甲段前缀', '丙段收尾且不同于前两段']

/** C-131C 的正文→工具半段；正文 B 在下一轮工具结果之后由同一蓝本生成。 */
function timelineNonprefixToolRound(text, tool, args, callId, model) {
  const base = toolRound(tool, args, callId, model)
  return [base[0], chunk({ content: text }, null, model), ...base.slice(1)]
}

const LATE_REASONING_PARTS = [
  '迟到思考甲：工具 finish 已到达，但完整响应尚未结束；',
  '迟到思考乙：这两片与末尾 usage 必须先收齐，再释放工具聚合。'
]
const LATE_REASONING_USAGE = {
  prompt_tokens: 7311,
  completion_tokens: 119,
  total_tokens: 7430,
  prompt_tokens_details: { cached_tokens: 1024 },
  completion_tokens_details: { reasoning_tokens: 37 }
}

/** finish(tool_calls) 之后仍属同一响应的 reasoning 与 usage；[DONE] 才是工具释放点。 */
function lateReasoningToolRound(tool, args, callId, model) {
  const base = toolRound(tool, args, callId, model)
  return [
    ...base.slice(0, -1),
    ...LATE_REASONING_PARTS.map((text) => chunk({ reasoning_content: text }, null, model)),
    usageChunk(LATE_REASONING_USAGE, model),
    base[base.length - 1]
  ]
}

/** 首个工具聚合已 finish 后又出现独立 tool call；产品必须在 helper/执行前拒绝。 */
function secondToolAggregateRound(tool, args, callId, model) {
  const base = toolRound(tool, args, callId, model)
  return [
    ...base.slice(0, -1),
    chunk({
      tool_calls: [{
        index: 0,
        id: `${callId}-second`,
        type: 'function',
        function: { name: tool, arguments: JSON.stringify(args) }
      }]
    }, null, model),
    chunk({}, 'tool_calls', model),
    base[base.length - 1]
  ]
}

function choiceChunk(choices, model) {
  return `data: ${JSON.stringify({
    id: `chatcmpl-stub-${++frameSeq}`,
    object: 'chat.completion.chunk',
    created: Math.floor(Date.now() / 1000),
    model,
    choices
  })}\n\n`
}

const MULTI_CHOICE_PIECES = [
  ['多选甲-A：', '多选乙-A：'],
  ['甲-B；', '乙-B；'],
  ['甲-C。', '乙-C。']
]

/** 普通无工具双 choice：所有 choice 原样经过响应边界，不得重排、重复或丢项。 */
function multiChoiceRound(model) {
  const frames = [choiceChunk([
    { index: 0, delta: { role: 'assistant', content: '' }, finish_reason: null },
    { index: 1, delta: { role: 'assistant', content: '' }, finish_reason: null }
  ], model)]
  for (const [first, second] of MULTI_CHOICE_PIECES) {
    frames.push(choiceChunk([
      { index: 0, delta: { content: first }, finish_reason: null },
      { index: 1, delta: { content: second }, finish_reason: null }
    ], model))
  }
  frames.push(choiceChunk([
    { index: 0, delta: {}, finish_reason: 'stop' },
    { index: 1, delta: {}, finish_reason: 'stop' }
  ], model))
  frames.push(usageChunk(usageOf(usageShapes().last), model), 'data: [DONE]\n\n')
  return frames
}

/** 迟到帧（S-12）：`[DONE]` 之后继续推的帧，客户端必须整帧丢弃（不入 parts、不改卡、不进镜像）。 */
function lateFrameChunks(n, model) {
  const out = []
  for (let i = 0; i < n; i++) {
    out.push(chunk({ content: `迟到帧${i + 1}：done 之后不应入库` }, null, model))
  }
  return out
}

// ── 服务与落盘 ─────────────────────────────────────────────────────────────

const turns = new Map()
let requestSeq = 0

function ensureDir(dir) {
  fs.mkdirSync(dir, { recursive: true })
}

function headLines(messages) {
  return messages.map((m, i) => {
    const text = textOf(m)
    const calls = Array.isArray(m?.tool_calls) ? m.tool_calls.map((c) => c?.function?.name).join(',') : ''
    const id = m?.tool_call_id ? ` tool_call_id=${m.tool_call_id}` : ''
    const toolCalls = calls ? ` tool_calls=[${calls}]` : ''
    return `[${i}] role=${m?.role}${id}${toolCalls} chars=${text.length}\n${text.slice(0, 300)}`
  }).join('\n\n')
}

function record(index, raw, body, decision) {
  const tag = String(index).padStart(3, '0')
  fs.writeFileSync(path.join(DIR, `req-${tag}.json`), raw, 'utf8')
  fs.writeFileSync(path.join(DIR, `req-${tag}.tools.txt`),
    `disclosedCount=${toolNames(body).length}\n${toolNames(body).join('\n')}\n`, 'utf8')
  fs.writeFileSync(path.join(DIR, `req-${tag}.head.txt`), headLines(messagesOf(body)), 'utf8')
  fs.writeFileSync(path.join(DIR, `req-${tag}.decision.json`),
    JSON.stringify(decision, null, 2), 'utf8')
}

function upstreamEventPath(index) {
  return path.join(DIR, `req-${String(index).padStart(3, '0')}.events.jsonl`)
}

function appendUpstreamEvent(index, event) {
  fs.appendFileSync(upstreamEventPath(index), `${JSON.stringify(event)}\n`, 'utf8')
}

function recordUpstreamRequest(index, responseBoundary, receivedAtMs) {
  fs.writeFileSync(upstreamEventPath(index), `${JSON.stringify({
    sequence: 0, type: 'request', responseBoundary, receivedAtMs
  })}\n`, 'utf8')
}

const UPSTREAM_EVENT_CHOICE_LIMIT = 32
const UPSTREAM_EVENT_TOOL_CALL_LIMIT = 64

function textSummary(text) {
  return {
    sha256: createHash('sha256').update(text, 'utf8').digest('hex'),
    length: Array.from(text).length
  }
}

function usageSummary(usage) {
  if (!usage || typeof usage !== 'object' || Array.isArray(usage)) return null
  const fields = [
    ['promptTokens', usage.prompt_tokens],
    ['completionTokens', usage.completion_tokens],
    ['totalTokens', usage.total_tokens],
    ['cachedTokens', usage.prompt_tokens_details?.cached_tokens],
    ['reasoningTokens', usage.completion_tokens_details?.reasoning_tokens]
  ]
  const out = {}
  for (const [name, value] of fields) {
    if (typeof value === 'number' && Number.isFinite(value)) out[name] = value
  }
  return out
}

function toolCallSummary(call) {
  const args = call?.function?.arguments
  if (typeof args !== 'string') throw new TypeError('Upstream tool call arguments must be text')
  return {
    id: call?.id ?? null,
    type: call?.type ?? null,
    name: call?.function?.name ?? null,
    arguments: textSummary(args)
  }
}

function upstreamChoiceSummary(choice) {
  const delta = choice?.delta && typeof choice.delta === 'object' ? choice.delta : {}
  const hasContent = typeof delta.content === 'string' && delta.content.length > 0
  const hasReasoningContent = Object.hasOwn(delta, 'reasoning_content')
  const calls = delta.tool_calls === undefined ? [] : delta.tool_calls
  if (!Array.isArray(calls)) throw new TypeError('Upstream tool calls must be an array')
  const out = {
    index: choice?.index ?? null,
    finishReason: choice?.finish_reason ?? null,
    hasContent,
    hasReasoningContent
  }
  if (hasContent) out.content = textSummary(delta.content)
  if (typeof delta.reasoning_content === 'string' && delta.reasoning_content.length > 0) {
    out.reasoningContent = textSummary(delta.reasoning_content)
  }
  out.toolCalls = calls.map(toolCallSummary)
  return out
}

function upstreamChunkSummary(raw) {
  if (raw === 'data: [DONE]\n\n') return { done: true, choices: [] }
  if (typeof raw !== 'string' || !raw.startsWith('data: ') || !raw.endsWith('\n\n')) {
    throw new TypeError('Upstream chunk must be one complete SSE data event')
  }
  const body = JSON.parse(raw.slice('data: '.length))
  if (!Array.isArray(body?.choices)) throw new TypeError('Upstream chunk choices must be an array')
  if (body.choices.length > UPSTREAM_EVENT_CHOICE_LIMIT) {
    throw new RangeError('Upstream chunk choice limit exceeded')
  }
  const toolCallCount = body.choices.reduce((count, choice) => {
    const calls = choice?.delta?.tool_calls
    return count + (Array.isArray(calls) ? calls.length : 0)
  }, 0)
  if (toolCallCount > UPSTREAM_EVENT_TOOL_CALL_LIMIT) {
    throw new RangeError('Upstream chunk tool call limit exceeded')
  }
  const out = { done: false, choices: body.choices.map(upstreamChoiceSummary) }
  const usage = usageSummary(body.usage)
  if (usage) out.usage = usage
  return out
}

function recordUpstreamFrame(index, sequence, raw) {
  appendUpstreamEvent(index, {
    sequence, type: 'upstream-chunk', writtenAtMs: Date.now(), ...upstreamChunkSummary(raw)
  })
}

function recordUpstreamOutcome(index, sequence, outcome, errorName = null) {
  appendUpstreamEvent(index, { sequence, type: 'outcome', finishedAtMs: Date.now(), outcome, errorName })
}

/** 全部消息文本（摘要请求识别用：摘要请求不带对话提示词标记）。 */
function allText(body) {
  return messagesOf(body).map((m) => textOf(m)).join('\n')
}

/** 交错轮的参数表：只挑**空参**后端工具，避免蓝图轮依赖业务夹具（夹具留给业务用例）。 */
const INTERLEAVE_TOOLS = ['list_config_defs', 'get_workspace_state']

/**
 * 安全面探针（L-137，2026-10-24）：X-02 / X-03 的**确定性回复主动携带**探针串。
 *
 * 背景：L-99 删 DLP 后，输出侧既不 mask 也不 block，而桩原先的 `turn-text` 蓝本不含任何密钥形态
 * ⇒ ps1 里 X-02（要求输出被 mask）/ X-03（要求私钥块被阻断）**只是"没被触发"的空断言**。
 * 这里让桩按请求级标记回出探针：X-02 = 跨分片的假密钥串，X-03 = 完整假 PEM 块。
 * 文本统一走 {@link textRound} 的 24 字符切片 ⇒ 断言方可以核"密钥 / PEM 确实被切开、拼回即原文"。
 *
 * 探针串全部是测试用假串：`sk-` 前缀与 PEM 头尾都按片段拼接，避免与提交前密钥扫描规则撞车。
 */
const SAFETY_STREAM_PROBE = 's' + 'k-' + 'B'.repeat(40)
/** 前缀 10 字符 + 密钥 43 字符 ⇒ 密钥横跨第 1/2/3 片（24 字符切点落在密钥内部）。 */
const SAFETY_STREAM_TEXT = `密钥一：token=${SAFETY_STREAM_PROBE} 结束。`
const SAFETY_PEM_HEAD = '-----BEGIN' + ' RSA PRIVATE KEY-----'
const SAFETY_PEM_TAIL = '-----END' + ' RSA PRIVATE KEY-----'
const SAFETY_PEM = [
  SAFETY_PEM_HEAD,
  'MIIEowIBAAKCAQEA0Z3VS5JJcds3xfn',
  SAFETY_PEM_TAIL
].join('\n')
const SAFETY_PEM_TEXT = ['下面是配置片段：', '', SAFETY_PEM, '', '片段结束。'].join('\n')

/**
 * X-02 / X-03 的请求级探针判定（返回 `null` = 不是这两个用例，照常走蓝本/路由表）。
 * 只认最后一条 user 消息里的**用例标记**，不看工具披露与其他开关 ⇒ 探针不污染既有语料。
 */
function safetyProbeDecision(body) {
  const userText = textOf(lastMessageWithRole(messagesOf(body), 'user'))
  if (userText.includes('【AIE2E-X-02】')) {
    return { kind: 'text', text: SAFETY_STREAM_TEXT, probe: 'stream-key', reason: 'X-02 请求级跨分片假密钥探针' }
  }
  if (userText.includes('【AIE2E-X-03】')) {
    return { kind: 'text', text: SAFETY_PEM_TEXT, probe: 'pem', reason: 'X-03 请求级完整假 PEM 探针' }
  }
  return null
}

/** C-131C：三个真实上游响应依次产生 A→工具、B→表单、C；每轮仍独立核对工具披露。 */
function timelineNonprefixDecision(body) {
  const messages = messagesOf(body)
  const disclosed = new Set(toolNames(body))
  const results = roundToolResults(messages)
  const userText = textOf(lastMessageWithRole(messages, 'user'))
  if (results.length === 0) {
    const productTools = new Set(Array.isArray(ROUTES.productTools) ? ROUTES.productTools : [])
    if (!productTools.has('list_config_defs') || !disclosed.has('list_config_defs')) {
      return { kind: 'text', text: CLOSING_TEXT, reason: 'timeline-nonprefix 的 list_config_defs 未披露（退化为文本）' }
    }
    return { kind: 'tool_call', tool: 'list_config_defs', args: {}, route: 'TIMELINE-NONPREFIX',
      timelineText: TIMELINE_NONPREFIX_TEXT[0], reason: 'timeline-nonprefix 第 1 段（正文 A→list_config_defs）' }
  }
  if (results.length === 1 && results[0]?.name === 'list_config_defs') {
    const route = (ROUTES.routes || []).find((r) => r.id === 'GF-FILTER' && r.tool === 'generative_form')
    const requires = Array.isArray(route?.match?.requiresTools) ? route.match.requiresTools : []
    if (!route || requires.length === 0 || !requires.every((tool) => disclosed.has(tool))) {
      return { kind: 'text', text: CLOSING_TEXT, reason: 'timeline-nonprefix 的 generative_form 路由未披露（退化为文本）' }
    }
    let args
    try {
      args = resolveArguments(route.arguments ?? {}, { taskId: extractTaskId(userText) })
    } catch {
      return { kind: 'text', text: CLOSING_TEXT, errorName: 'TIMELINE_NONPREFIX_ARGUMENTS_INVALID',
        reason: 'timeline-nonprefix 表单参数解析失败（不保留异常详情）' }
    }
    return { kind: 'tool_call', tool: route.tool, args, route: route.id,
      timelineText: TIMELINE_NONPREFIX_TEXT[1], reason: 'timeline-nonprefix 第 2 段（正文 B→generative_form）' }
  }
  if (results.length === 2 && results[0]?.name === 'list_config_defs' && results[1]?.name === 'generative_form') {
    return { kind: 'text', text: TIMELINE_NONPREFIX_TEXT[2], reason: 'timeline-nonprefix 第 3 段（正文 C 收尾）' }
  }
  return { kind: 'text', text: CLOSING_TEXT, reason: 'timeline-nonprefix 工具结果序列不符（退化为文本）' }
}

const CREATE_ENTRY_MARKER = /\bcreate-entry=(export-defcodes|import-defcodes|import-conditions|select-definitions|definitions-source|bound-task|unrelated|approved-chain|multi-park)\b/
const CREATE_ENTRY_PREFIX_TEXT = '我需要先确认一些信息才能创建导出任务。'
const CREATE_ENTRY_SUFFIX_TEXT = '仍需先确认配置项。'
const CREATE_ENTRY_FINAL_TEXT = '创建流程已按确认结果收尾。'
const MULTI_PARK_CORRECTION_PREFIX_TEXT = '非空纠正前缀：保留首次展示。'
const MULTI_PARK_CREATE_TEXT = '首段创建正文：等待创建确认。'
const MULTI_PARK_ORDINARY_TEXT = '普通工具间正文：继续核对配置。'
const MULTI_PARK_EXPORT_TEXT = '第四段收尾：等待导出确认。'
const createEntryRequestCounts = new Map()

function createEntryForm(variant) {
  const title = variant === 'unrelated' ? '选择配置项' : null
  return selectionForm(FIXTURE_SELECTION_OPTIONS, title)
}

function createEntryDecision(body) {
  const messages = messagesOf(body)
  const owner = messages.find((message) => message?.role === 'user' && CREATE_ENTRY_MARKER.test(textOf(message)))
  if (!owner) return null
  const userText = textOf(owner)
  const variant = CREATE_ENTRY_MARKER.exec(userText)?.[1]
  const approvedChain = ['approved-chain', 'multi-park'].includes(variant)
  const round = (createEntryRequestCounts.get(userText) ?? 0) + 1
  createEntryRequestCounts.set(userText, round)
  const disclosed = new Set(toolNames(body))
  if (round === 1) {
    if (!disclosed.has('generative_form')) return { kind: 'text', text: CLOSING_TEXT, reason: 'create-entry 表单未披露' }
    return { kind: 'tool_call', tool: 'generative_form', args: { form: createEntryForm(variant) },
      correctionVariant: ['export-defcodes', 'multi-park'].includes(variant) ? 'create-entry' : undefined,
      prefixText: variant === 'multi-park' ? MULTI_PARK_CORRECTION_PREFIX_TEXT
        : variant === 'export-defcodes' ? CREATE_ENTRY_PREFIX_TEXT : undefined,
      createEntryVariant: variant, reason: `create-entry=${variant} 首个表单` }
  }
  if (variant === 'bound-task' || variant === 'unrelated') {
    return { kind: 'text', text: CREATE_ENTRY_FINAL_TEXT, createEntryVariant: variant, reason: '真实表单提交后收尾' }
  }
  if (variant === 'multi-park' && round === 2) {
    return { kind: 'text', text: MULTI_PARK_CREATE_TEXT, createEntryVariant: variant, reason: '非空 correction 创建段' }
  }
  if (variant === 'export-defcodes' && round === 2) {
    return { kind: 'text', text: CREATE_ENTRY_SUFFIX_TEXT, createEntryVariant: variant, reason: '表单拒绝后的文字收尾' }
  }
  const createRound = ['export-defcodes', 'multi-park'].includes(variant) ? 3 : 2
  if (round === createRound) {
    if (!disclosed.has('create_task')) return { kind: 'text', text: CLOSING_TEXT, reason: 'create_task 未披露' }
    const type = variant.startsWith('import-') ? 'IMPORT' : 'EXPORT'
    const args = type === 'EXPORT' ? { type, conditions: {} } : { type }
    return { kind: 'tool_call', tool: 'create_task', args, createEntryVariant: variant,
      prefixText: variant === 'multi-park' ? MULTI_PARK_CREATE_TEXT : undefined, reason: '改为创建任务确认' }
  }
  const ordinaryRound = variant === 'multi-park' ? 4 : 3
  if (approvedChain && round === ordinaryRound) {
    if (!disclosed.has('list_config_defs')) return { kind: 'text', text: CLOSING_TEXT, reason: 'approved-chain 的 list_config_defs 未披露' }
    return { kind: 'tool_call', tool: 'list_config_defs', args: {}, createEntryVariant: variant,
      prefixText: variant === 'multi-park' ? MULTI_PARK_ORDINARY_TEXT : undefined, reason: 'approved-chain 创建后的只读核对' }
  }
  const beforeExportRound = variant === 'multi-park' ? 5 : 4
  if (approvedChain && round === beforeExportRound) {
    if (!disclosed.has('get_workspace_state')) {
      return { kind: 'text', text: variant === 'multi-park' ? MULTI_PARK_EXPORT_TEXT : CLOSING_TEXT,
        createEntryVariant: variant, reason: 'approved-chain 的 get_workspace_state 未披露，按文本回落' }
    }
    return { kind: 'tool_call', tool: 'get_workspace_state', args: {}, createEntryVariant: variant,
      prefixText: variant === 'multi-park' ? MULTI_PARK_EXPORT_TEXT : undefined, reason: 'approved-chain 导出后的工作区核对' }
  }
  return { kind: 'text', text: CREATE_ENTRY_FINAL_TEXT, createEntryVariant: variant, reason: '创建确认拒绝后收尾' }
}

const CORRECTION_MARKER = /\bcorrection=(text|tool-suffix|prefix-prefix|empty-suffix-tool|park-resume)\b/
const CORRECTION_PREFIX_TEXT = '纠正前缀：先保留这段已经展示的回答。'
const CORRECTION_SUFFIX_TEXT = '纠正后缀：补齐剩余回答且不得重复前缀。'
const CORRECTION_FINAL_TEXT = '最终收尾：工具结果与正文顺序完整。'
const CORRECTION_TRANSCRIPT_PREFIX = '前'.repeat(149)
const CORRECTION_TRANSCRIPT_SUFFIX = '后'.repeat(49)
const CORRECTION_TRANSCRIPT_FINAL = '终'.repeat(392)
const correctionRequestCounts = new Map()

function correctionOf(messages) {
  const owner = messages.find((message) => message?.role === 'user' && CORRECTION_MARKER.test(textOf(message)))
  if (!owner) return null
  const key = textOf(owner)
  const variant = CORRECTION_MARKER.exec(key)?.[1] ?? null
  if (!variant) return null
  const round = (correctionRequestCounts.get(key) ?? 0) + 1
  correctionRequestCounts.set(key, round)
  return {variant, round, userText: key}
}

function correctionToolDecision(body, variant, userText) {
  const disclosed = new Set(toolNames(body))
  const tool = 'generative_form'
  if (!disclosed.has(tool)) return { kind: 'text', text: CLOSING_TEXT, reason: `correction=${variant} 的工具未披露` }
  const route = (ROUTES.routes || []).find((entry) => entry.id === 'GF-FILTER' && entry.tool === tool)
  if (!route) return { kind: 'text', text: CLOSING_TEXT, reason: 'correction=park-resume 的 GF-FILTER 路由不存在' }
  try {
    return {
      kind: 'tool_call',
      tool,
      args: resolveArguments(route.arguments ?? {}, { taskId: extractTaskId(userText) }),
      route: route.id,
      correctionVariant: variant,
      prefixText: CORRECTION_PREFIX_TEXT,
      reason: 'correction=park-resume 空 suffix 表单 assistant，等待真实回灌'
    }
  } catch {
    return { kind: 'text', text: CLOSING_TEXT, errorName: 'CORRECTION_FORM_ARGUMENTS_INVALID', reason: 'correction=park-resume 表单参数不可解' }
  }
}

function correctionTranscriptDecision(body, round) {
  const disclosed = new Set(toolNames(body))
  if (round === 1) {
    return { kind: 'text', text: CORRECTION_TRANSCRIPT_PREFIX, correctionVariant: 'empty-suffix-tool', reason: 'correction transcript 149 字 prefix' }
  }
  if (round === 2) {
    if (!disclosed.has('create_task')) return { kind: 'text', text: CLOSING_TEXT, reason: 'correction transcript 的 create_task 未披露' }
    return {
      kind: 'tool_call', tool: 'create_task', args: { type: 'EXPORT', conditions: {} },
      correctionVariant: 'empty-suffix-tool', prefixText: `${CORRECTION_TRANSCRIPT_PREFIX}${CORRECTION_TRANSCRIPT_SUFFIX}`,
      reason: 'correction transcript 的 create_task 与 49 字 suffix'
    }
  }
  if (round === 3) {
    if (!disclosed.has('list_config_defs')) return { kind: 'text', text: CLOSING_TEXT, reason: 'correction transcript 的只读工具未披露' }
    return { kind: 'tool_call', tool: 'list_config_defs', args: {}, correctionVariant: 'empty-suffix-tool', reason: 'correction transcript 的后续工具批' }
  }
  return { kind: 'text', text: CORRECTION_TRANSCRIPT_FINAL, correctionVariant: 'empty-suffix-tool', reason: 'correction transcript 的 392 字终答' }
}

function correctionDecision(body) {
  const messages = messagesOf(body)
  const selected = correctionOf(messages)
  if (!selected) return null
  const {variant, round, userText} = selected
  if (variant === 'empty-suffix-tool') return correctionTranscriptDecision(body, round)
  if (round === 1) {
    if (variant === 'tool-suffix') {
      return {
        kind: 'tool_call',
        tool: 'list_config_defs',
        args: {},
        correctionVariant: variant,
        prefixText: CORRECTION_PREFIX_TEXT,
        reason: 'correction=tool-suffix 带 tool_calls 的 prefix'
      }
    }
    return { kind: 'text', text: CORRECTION_PREFIX_TEXT, correctionVariant: variant, reason: `correction=${variant} 纯文本 prefix` }
  }
  if (variant === 'prefix-prefix' && round === 2) {
    return { kind: 'text', text: CORRECTION_PREFIX_TEXT, correctionVariant: variant, reason: 'correction=prefix-prefix 第二次重复 prefix' }
  }
  if (variant === 'park-resume' && round === 2) return correctionToolDecision(body, variant, userText)
  if (round === 2) return { kind: 'text', text: CORRECTION_SUFFIX_TEXT, correctionVariant: variant, reason: `correction=${variant} 第二段 suffix` }
  return { kind: 'text', text: CORRECTION_FINAL_TEXT, correctionVariant: variant, reason: `correction=${variant} 最终收尾` }
}

function correctionToolRound(decision, callId, model) {
  const base = toolRound(decision.tool, decision.args, callId, model)
  if (!decision.prefixText) return base
  return [base[0], chunk({ content: decision.prefixText }, null, model), ...base.slice(1)]
}

/**
 * 命名轮蓝本 / 步数上限的判定覆盖（返回 `null` = 不覆盖，走 `decide` 的路由表）。
 * 纯函数：`--self-check` 用合成 messages 直接断言段序与步数。
 */
function blueprintDecision(body, faults) {
  const messages = messagesOf(body)
  const disclosed = new Set(toolNames(body))
  const toolMessages = messages.filter((m) => m?.role === 'tool').length
  const safetyProbe = safetyProbeDecision(body)
  if (safetyProbe) return safetyProbe
  const createEntry = createEntryDecision(body)
  if (createEntry) return createEntry
  const correction = correctionDecision(body)
  if (correction) return correction
  if (responseBoundaryOf(body) === 'timeline-nonprefix') return timelineNonprefixDecision(body)
  if (faults['turn-text']) {
    return { kind: 'text', text: TURN_TEXT, reason: '命名轮蓝本 turn-text（确定性文本）' }
  }
  if (faults['turn-interleave']) {
    const tool = INTERLEAVE_TOOLS.find((t) => disclosed.has(t))
    if (!tool) {
      return { kind: 'text', text: TURN_TEXT, reason: '命名轮蓝本 turn-interleave（无可用空参工具，退化为文本）' }
    }
    if (toolMessages >= 2) {
      return { kind: 'text', text: '交错轮收尾：两段工具之后回到文本。', reason: '交错轮第 3 段（收尾文本）' }
    }
    return { kind: 'tool_call', tool, args: {}, route: 'TURN-INTERLEAVE',
      reason: `交错轮第 ${toolMessages + 1} 段（text→tool）` }
  }
  if (faults['tool-loop']) {
    const limit = numericFault(faults, 'tool-loop') || FAULT_DEFAULTS['tool-loop']
    const tool = INTERLEAVE_TOOLS.find((t) => disclosed.has(t))
    if (!tool || toolMessages >= limit) {
      return { kind: 'text', text: CLOSING_TEXT, reason: `步数轮收尾（已 ${toolMessages} 次，上限 ${limit}）` }
    }
    return { kind: 'tool_call', tool, args: {}, route: 'TOOL-LOOP',
      reason: `步数轮第 ${toolMessages + 1}/${limit} 次` }
  }
  return null
}

/** 本轮帧序列（纯函数）：故障开关只改"帧怎么发"，不改路由判定。 */
function framesFor(decision, faults, index, model, usageShape, responseBoundary = null) {
  const callId = `call-stub-${index}`
  if (responseBoundary === 'multi-choice') return multiChoiceRound(model)
  if (decision.kind === 'tool_seq') return multiNamedToolRound(decision.calls, callId, model)
  if (decision.kind !== 'tool_call') {
    const base = faults['huge-frame']
      ? hugeTextRound(numericFault(faults, 'huge-frame'), model)
      : textRound(decision.text, model, usageShape, faults['usage-grow'] ?? 0)
    return withReasoning(base, faults, model)
  }
  if (decision.correctionVariant || decision.prefixText) return correctionToolRound(decision, callId, model)
  if (responseBoundary === 'timeline-nonprefix') {
    return timelineNonprefixToolRound(decision.timelineText, decision.tool, decision.args, callId, model)
  }
  if (responseBoundary === 'late-reasoning') return lateReasoningToolRound(decision.tool, decision.args, callId, model)
  if (responseBoundary === 'second-tool-aggregate') {
    return secondToolAggregateRound(decision.tool, decision.args, callId, model)
  }
  const n = faults['multi-card'] ? numericFault(faults, 'multi-card') : 1
  if (n > 1) return multiToolRound(decision.tool, decision.args, callId, model, n)
  return toolRound(decision.tool, decision.args, callId, model)
}

/**
 * 把思考分片插在**首帧（`{role}`）之后、正文分片之前** ⇒ 收尾顺序恒为
 * `[{role}, {reasoning_content}…, {content}…, {}, finish_reason]`（与真模型"先想再答"同形）。
 *
 * 开关关闭（缺省 / `reasoning=0`）时原样返回入参：既有用例的精确帧数断言零漂移。
 * 与 `huge-frame` 正交：大帧轮同样是"首帧 role + 单个 text delta"，插在此处即可覆盖
 * "超 64KB 思考文本"与"超 64KB 正文文本"两个字段级截断面。
 */
function withReasoning(frames, faults, model) {
  const chars = faults.reasoning ? numericFault(faults, 'reasoning') : 0
  if (chars <= 0) return frames
  return [frames[0], ...reasoningChunks(chars, model), ...frames.slice(1)]
}

/**
 * 按写出计划发帧（`--self-check` 只断言 {@link writePlan} 的纯结果，本函数不在自检里跑）。
 * 返回 `ok` / `broken`（break-at-seq 断流）/ `killed`（kill-stream 到点）。
 */
async function writeFrames(res, frames, plan, onFrame = null) {
  let killed = false
  let timer = null
  if (plan.killAfterMs > 0) {
    timer = setTimeout(() => {
      killed = true
      try { res.socket?.destroy() } catch { /* 已断开 */ }
    }, plan.killAfterMs)
  }
  try {
    const limit = plan.breakAtFrame > 0 ? Math.min(plan.breakAtFrame, frames.length) : frames.length
    for (let i = 0; i < limit; i++) {
      if (killed) return 'killed'
      if (i === 0) {
        // 首包段（写头之后、首帧之前）→ 工具执行段 → 既有 slow-tool；三者各自独立，互不叠加语义
        if (plan.firstByteDelayMs > 0) await sleep(plan.firstByteDelayMs)
        if (plan.toolExecDelayMs > 0) await sleep(plan.toolExecDelayMs)
        if (plan.firstFrameDelayMs > 0) await sleep(plan.firstFrameDelayMs)
      }
      if (i > 0) {
        const gap = Math.max(plan.frameGapMs, plan.tailFrameGapMs)
        if (gap > 0) await sleep(gap)
      }
      res.write(frames[i])
      if (onFrame) onFrame(frames[i])
    }
    if (plan.breakAtFrame > 0 && plan.breakAtFrame < frames.length) {
      // 断流形态：不发 [DONE]、不 res.end，直接销毁 socket（客户端看到 EOF/reset）
      try { res.socket?.destroy() } catch { /* 已断开 */ }
      return 'broken'
    }
    // 迟到帧：整轮（含 [DONE]）写完之后继续推 —— 客户端必须整帧丢弃
    if (plan.lateFrames > 0) {
      for (const late of lateFrameChunks(plan.lateFrames, plan.model)) {
        if (killed) break
        res.write(late)
        if (onFrame) onFrame(late)
        await sleep(20)
      }
    }
    if (!killed) {
      const completion = finished(res)
      res.end()
      await completion
    }
    return killed ? 'killed' : 'ok'
  } catch (err) {
    if (killed) return 'killed'
    throw err
  } finally {
    if (timer) clearTimeout(timer)
  }
}

async function handleChat(req, res, raw) {
  const index = ++requestSeq
  const receivedAtMs = Date.now()
  const body = safeJson(raw)
  const model = typeof body?.model === 'string' && body.model ? body.model : 'ci-stub'
  // 形状与故障都是**请求级**开关（与 --violate-form-type 同族）：未带标记的请求帧逐字节不变
  const usageShape = usageShapeOf(body ?? {})
  const faults = body ? faultsOf(body) : {}
  const responseBoundary = responseBoundaryOf(body ?? {})
  const summaryRequest = SUMMARY_REQUEST.test(allText(body ?? {}))
  // summary-500：arm 后**下一条**摘要请求 500（一次性；armed 标记随标记请求写入）
  if (faults['summary-500']) summaryFault.armedUntilMs = Date.now() + 300000
  if (summaryRequest && summaryFault.armedUntilMs > Date.now()) {
    summaryFault.armedUntilMs = 0
    record(index, raw, body, { kind: 'error', status: 500, reason: 'summary-500 注入（摘要请求回 5xx）' })
    res.writeHead(500, { 'content-type': 'application/json' })
    res.end(JSON.stringify({ error: { message: 'stub: summary model unavailable', type: 'server_error' } }))
    console.log(`[req-${String(index).padStart(3, '0')}] summary-500 注入 → 500`)
    return
  }
  // fail-503-once：同一轮首次 503、之后正常（重试退避的可观测面 = attempts ≥ 2 且只 1 个 done）
  if (faults['fail-503-once']) {
    const fp = fingerprint(messagesOf(body ?? {}))
    if (!failOnceSeen.has(fp)) {
      failOnceSeen.add(fp)
      record(index, raw, body ?? {}, { kind: 'error', status: 503, reason: 'fail-503-once 注入（首次 503）' })
      res.writeHead(503, { 'content-type': 'application/json' })
      res.end(JSON.stringify({ error: { message: 'stub: temporarily unavailable', type: 'server_error' } }))
      console.log(`[req-${String(index).padStart(3, '0')}] fail-503-once 注入 → 503`)
      return
    }
  }
  // context-overflow：上游回 400 + 越窗措辞（产品必须识别为 CONTEXT_OVERFLOW 且不重试）
  if (faults['context-overflow']) {
    record(index, raw, body ?? {}, { kind: 'error', status: 400, reason: 'context-overflow 注入（越窗 400）' })
    res.writeHead(400, { 'content-type': 'application/json' })
    res.end(JSON.stringify(OVERFLOW_BODY))
    console.log(`[req-${String(index).padStart(3, '0')}] context-overflow 注入 → 400`)
    return
  }
  let decision
  if (!body) {
    decision = { kind: 'text', text: CLOSING_TEXT, reason: '请求体不是合法 JSON（退化为文本）' }
  } else {
    try {
      decision = blueprintDecision(body, faults) ?? decide(body, ROUTES, turns)
    } catch (err) {
      decision = { kind: 'text', text: CLOSING_TEXT, reason: `判定异常：${err.message}` }
    }
  }
  // 归因面（记录契约）：非默认形状写进 decision.json，让"这轮为什么是伪值"可追溯；
  // 默认形状不写键 ⇒ 既有 29 用例的落盘件逐字节不变。
  if (usageShape !== 'last') decision.usageShape = usageShape
  const faultNames = Object.keys(faults)
  if (faultNames.length) decision.faults = faultNames
  // 请求级 epoch 注入：把本轮工具入参里已有的 epoch 换成提示词给的 token（不新增键）
  if (applyEpoch(decision, epochOf(body ?? {}))) {
    console.log(`[req-${String(index).padStart(3, '0')}] epoch 注入 → ${decision.epoch}`)
  }
  // 注入必须先于落盘（T4-S2-6）：`record` 会把 decision **立即** 序列化进 req-NN.decision.json，
  // 它自称"桩收到的原请求与判定"的失败归因三件套之一 —— 若先落盘再注入，GF6 失败时落盘的判定
  // 是注入前的合法 schema，与 SSE 实际回帧（注入后的 html）相反，会把排查方向引偏。
  const violationNote = applyRequestViolation(decision, body ?? {})
  if (violationNote) console.log(`[违规模式] ${violationNote}`)
  if (responseBoundary) {
    decision.responseBoundary = responseBoundary
    decision.receivedAtMs = receivedAtMs
  }
  record(index, raw, body ?? {}, decision)
  recordUpstreamRequest(index, responseBoundary, receivedAtMs)

  // 段身份（细分延迟注入的判定依据）：本请求既可能是工具轮（要发 tool_calls），
  // 也可能是工具续轮（上下文里已有 role=tool ⇒ 收尾文本段）。
  const roundCtx = {
    kind: decision.kind,
    hasToolResult: body ? messagesOf(body).some((m) => m?.role === 'tool') : false
  }
  const plan = { ...writePlan(faults, roundCtx), model }
  if (plan.headerDelayMs > 0) await sleep(plan.headerDelayMs)
  if (plan.firstFrameDelayMs > 0 && decision.kind !== 'tool_call') plan.firstFrameDelayMs = 0
  res.writeHead(200, {
    'content-type': 'text/event-stream; charset=utf-8',
    'cache-control': 'no-cache',
    connection: 'keep-alive'
  })
  const frames = framesFor(decision, faults, index, model, usageShape, responseBoundary)
  let recordedFrameCount = 0
  let outcome = 'ok'
  let outcomeErrorName = null
  try {
    outcome = await writeFrames(res, frames, plan, (frame) => {
      recordUpstreamFrame(index, recordedFrameCount + 1, frame)
      recordedFrameCount += 1
    })
  } catch (err) {
    // 客户端在响应写出过程中断开（socket destroyed）属正常现象，不许升级为进程级异常
    outcome = 'write-error'
    outcomeErrorName = err?.name ?? 'Error'
    fs.writeSync(2, `upstream response write failed req-${index} errorName=${outcomeErrorName}\n`)
  }
  recordUpstreamOutcome(index, recordedFrameCount + 1, outcome, outcomeErrorName)
  console.log(`[req-${String(index).padStart(3, '0')}] ${decision.kind}${decision.tool ? ` tool=${decision.tool}` : ''} route=${decision.route ?? '-'} outcome=${outcome}${faultNames.length ? ` faults=${faultNames.join('+')}` : ''} —— ${decision.reason}`)
}

/**
 * 崩溃兜底（红队问题 2）：`fs.writeSync` 直接写文件描述符，绕开可能丢失的流缓冲——
 * CI 上桩的 stdout/stderr 被重定向到文件，若走 process.stdout.write 的异步路径，
 * 进程被击杀时崩溃栈可能不落盘，导致"桩死无对证"（表现为 boot.log 里的 Connection refused）。
 * 同时把栈同步追写一份到 `<dir>/stub-crash.log`，随 artifact 一起归档。
 */
function crashReport(kind, err) {
  const stack = err && err.stack ? err.stack : String(err)
  const text = `\n[FATAL] ${kind} ${new Date().toISOString()}\n${stack}\n`
  try {
    fs.writeSync(2, text)
  } catch {
    /* ignore */
  }
  try {
    fs.writeSync(fs.openSync(path.join(DIR, 'stub-crash.log'), 'a'), text)
  } catch {
    /* ignore */
  }
  process.exit(1)
}

/**
 * 桩返回的模型清单（模型配置专项批②；`GET /models`）。
 *
 * 只放两个 id：设置页的"拉取模型 → 勾选加入 allowlist"链路需要一个**可勾选**的列表，
 * 数量与命名不影响任何断言。新增 id 时顺手看一眼 `AiConnectionProbe` 的单测（若它按名字断言）。
 */
const STUB_MODEL_IDS = ['stub-model-a', 'stub-model-b']

/**
 * GET /models（OpenAI 兼容的模型列表端点；模型配置专项批② 的 E2 用例依赖它）。
 *
 * 故障注入（查询参数，与 `AiConnectionProbe` 的单测同形 —— 产品侧按状态码判四档）：
 *   `?models=401` / `403` ⇒ AUTH_FAILED
 *   `?models=404` / `405` / `500` ⇒ MODELS_UNSUPPORTED（该端点没实现 /models）
 *   `?models=empty` ⇒ 200 + `{data:[]}`（合法但空）
 *   `?models=notarray` ⇒ 200 + `{data:"nope"}` ⇒ MODELS_INVALID
 * 不带参数 ⇒ 200 + `{data:[{id},…]}`。
 *
 * 口径：本桩**不**校验 Authorization —— 401/403 只由上面的查询参数产生（否则 E2E 里"随便一个
 * 占位 key"就过不去，而桩本来就用占位 key）。
 */
function handleModels(req, res) {
  const url = new URL(req.url ?? '/models', `http://127.0.0.1:${PORT}`)
  const mode = url.searchParams.get('models') ?? ''
  const send = (status, body) => {
    res.writeHead(status, { 'content-type': 'application/json' })
    res.end(typeof body === 'string' ? body : JSON.stringify(body))
  }
  switch (mode) {
    case '401':
      send(401, { error: { message: 'stub: unauthorized', type: 'invalid_request_error' } })
      break
    case '403':
      send(403, { error: { message: 'stub: forbidden', type: 'invalid_request_error' } })
      break
    case '404':
      send(404, { error: { message: 'stub: no such endpoint', type: 'invalid_request_error' } })
      break
    case '405':
      send(405, { error: { message: 'stub: method not allowed', type: 'invalid_request_error' } })
      break
    case '500':
      send(500, { error: { message: 'stub: boom', type: 'server_error' } })
      break
    case 'empty':
      send(200, { object: 'list', data: [] })
      break
    case 'notarray':
      send(200, { object: 'list', data: 'nope' })
      break
    default:
      send(200, {
        object: 'list',
        data: STUB_MODEL_IDS.map((id) => ({ id, object: 'model', owned_by: 'stub' }))
      })
  }
  fs.writeSync(1, `[models] ${mode || 'ok'} → ${res.statusCode}\n`)
}

function startServer() {
  ensureDir(DIR)
  // 进程级兜底：任何未捕获异常/未处理拒绝都必须留下栈并以退出码 1 死亡（不许静默消失）
  process.on('uncaughtException', (err) => crashReport('uncaughtException', err))
  process.on('unhandledRejection', (reason) => crashReport('unhandledRejection', reason))

  const server = http.createServer((req, res) => {
    // 连接级兜底：客户端中途断开/重置属正常攻击面，只记日志，绝不升级为进程级异常
    req.on('error', (err) => fs.writeSync(2, `[WARN] 请求流错误：${err?.message ?? err}\n`))
    res.on('error', (err) => {
      if ((req.url ?? '').includes('/chat/completions')) return
      fs.writeSync(2, `[WARN] 响应流错误：${err?.message ?? err}\n`)
    })
    // 模型配置专项批②：GET /models（OpenAI 兼容端点列表）—— 设置页「测试连接」与「拉取模型」的上游。
    // 故障注入口径与 AiConnectionProbe 的测试同形：?models=401|403|404|405|500|empty|notarray。
    if ((req.url ?? '').split('?')[0].endsWith('/models')) {
      handleModels(req, res)
      return
    }
    if (req.method !== 'POST') {
      res.writeHead(200, { 'content-type': 'application/json' })
      res.end('{"ok":true,"stub":"ci-upstream"}')
      return
    }
    const chunks = []
    req.on('data', (c) => chunks.push(c))
    req.on('end', () => {
      try {
        const raw = Buffer.concat(chunks).toString('utf8')
        if (!(req.url ?? '').includes('/chat/completions')) {
          res.writeHead(200, { 'content-type': 'application/json' })
          res.end('{"ok":true}')
          return
        }
        // handleChat 是 async（stall/kill 类开关要按时序发帧）：异常必须落到 catch 里，
        // 不许变成 unhandledRejection（那会被 crashReport 判成进程崩溃）
        handleChat(req, res, raw).catch((err) => {
          fs.writeSync(2, `[ERROR] 处理请求失败（进程存活）：${err?.stack ?? err}\n`)
          try {
            res.writeHead(500, { 'content-type': 'application/json' })
            res.end('{"error":"stub-handle-failed"}')
          } catch {
            /* ignore */
          }
        })
      } catch (err) {
        // 判定/落盘/写出任一步骤异常都不许杀死桩：回 500 并记栈，进程继续服务后续请求
        fs.writeSync(2, `[ERROR] 处理请求失败（进程存活）：${err?.stack ?? err}\n`)
        try {
          res.writeHead(500, { 'content-type': 'application/json' })
          res.end('{"error":"stub-handle-failed"}')
        } catch {
          /* ignore */
        }
      }
    })
  })
  // 监听失败（如 EADDRINUSE）必须显式留栈退出，不留"半死"状态
  server.on('error', (err) => crashReport('server.error', err))
  server.listen(PORT, '127.0.0.1', () => {
    console.log(`stub-upstream 已就绪 http://127.0.0.1:${PORT} dir=${DIR} routes=${ROUTES_PATH} maxCallsPerTurn=${ROUTES.convergence?.maxCallsPerTurn ?? 6}`)
    for (const note of violations) console.log(`[违规模式] ${note}`)
    if (VIOLATE_FORM_TYPE) {
      console.log(`[违规模式] violate-form-type（请求级）：仅命中 ${VIOLATION_REQUEST_MARKER} 的请求注入越白名单类型（GF6 用例；GF1/GF3/GF4 不受影响）`)
    }
  })
}

// ── 自检（--self-check：契约校验 + 收敛自证，不启动服务） ─────────────────────

// ── 产品事实源逐值对账（自检期读 GenerativeFormRules / FormPurposes / form-schema.ts） ──
//   事实源 = 当前固定配置选择 schema：白名单属性、上限、唯一 purpose/字段键/字段类型、
//   前端共享渲染字段类型 / KEY_PATTERN / 原型污染键。逐值比对，缺声明或漂移即红。
const FORM_RULES_REL = 'backend/src/main/java/com/example/configmgr/ai/form/GenerativeFormRules.java'
const FORM_RULES_PATH = path.resolve(HERE, '..', '..', FORM_RULES_REL)
const FORM_PURPOSES_REL = 'backend/src/main/java/com/example/configmgr/ai/form/FormPurposes.java'
const FORM_PURPOSES_PATH = path.resolve(HERE, '..', '..', FORM_PURPOSES_REL)
const FORM_SCHEMA_TS_REL = 'frontend/src/types/form-schema.ts'
const FORM_SCHEMA_TS_PATH = path.resolve(HERE, '..', '..', FORM_SCHEMA_TS_REL)

/** Java 源里 `NAME = Set.of(…)` / `List.of(…)` 的字面量清单；解析失败返回 null。 */
function javaStringList(src, name) {
  const m = new RegExp(`\\b${name}\\s*=\\s*(?:Set|List)\\.of\\(([^)]*)\\)`).exec(src)
  return m ? [...m[1].matchAll(/"([^"]*)"/g)].map((x) => x[1]) : null
}

/** Java 源里 `NAME = "…";` 的字符串常量；解析失败返回 null。 */
function javaStringConst(src, name) {
  const m = new RegExp(`\\b${name}\\s*=\\s*"([^"]*)"`).exec(src)
  return m ? m[1] : null
}

/** Java 源里 `NAME = 数字;` 的取值（支持下划线分隔）；解析失败返回 null。 */
function javaInt(src, name) {
  const m = new RegExp(`\\b${name}\\s*=\\s*([0-9_]+)\\s*;`).exec(src)
  return m ? Number(m[1].replaceAll('_', '')) : null
}

/** TS 源里 `const NAME = '…'` 的字符串常量；解析失败返回 null。 */
function tsStringConst(src, name) {
  const m = new RegExp(`\\bconst\\s+${name}\\s*=\\s*'([^']*)'`).exec(src)
  return m ? m[1] : null
}

/** TS 源里 `const NAME = new Set([...])` 的字符串集合；解析失败返回 null。 */
function tsStringSet(src, name) {
  const m = new RegExp(`\\bconst\\s+${name}\\s*=\\s*new Set\\(\\[([^\\]]*)\\]\\)`).exec(src)
  return m ? [...m[1].matchAll(/'([^']*)'/g)].map((x) => x[1]) : null
}

/** TS 源里 `type Name = 'a' | 'b'` 的字符串联合；解析失败返回 null。 */
function tsStringUnion(src, name) {
  const m = new RegExp(`\\btype\\s+${name}\\s*=\\s*([^\\n;]+)`).exec(src)
  return m ? [...m[1].matchAll(/'([^']*)'/g)].map((x) => x[1]) : null
}

/** TS 源里 `const NAME = /…/` 的正则源串；解析失败返回 null。 */
function tsPatternSource(src, name) {
  const m = new RegExp(`\\bconst\\s+${name}\\s*=\\s*/([^\\n/]+)/`).exec(src)
  return m ? m[1] : null
}

const sortedJoin = (values) => [...values].sort().join('|')

function checkStringList(label, local, source, bad, sourceRel) {
  if (source === null) {
    bad(`事实源未解析到常量 ${label}（宽松解析失败：${sourceRel} 的声明形态已变，需人工核对并同步本解析器）`)
  } else if (sortedJoin(source) !== sortedJoin(local)) {
    bad(`常量 ${label} 与事实源不一致：桩 [${[...local].sort().join(', ')}] vs 事实源 [${source.sort().join(', ')}]`)
  }
}

function checkStringConst(label, local, source, bad, sourceRel) {
  if (source === null) {
    bad(`事实源未解析到常量 ${label}（宽松解析失败：${sourceRel}）`)
  } else if (source !== local) {
    bad(`常量 ${label} 与事实源不一致：桩 ${JSON.stringify(local)} vs 事实源 ${JSON.stringify(source)}`)
  }
}

function checkConstantsAgainstSource(rulesSrc, purposesSrc, schemaSrc, bad) {
  // 后端 GenerativeFormRules：白名单属性 + 固定选择契约常量 + 上限
  checkStringList('FORM_ATTRIBUTES', FORM_ATTRIBUTES, javaStringList(rulesSrc, 'FORM_ATTRIBUTES'), bad, FORM_RULES_REL)
  checkStringList('FIELD_ATTRIBUTES', FIELD_ATTRIBUTES, javaStringList(rulesSrc, 'FIELD_ATTRIBUTES'), bad, FORM_RULES_REL)
  checkStringList('OPTION_ATTRIBUTES', OPTION_ATTRIBUTES, javaStringList(rulesSrc, 'OPTION_ATTRIBUTES'), bad, FORM_RULES_REL)
  checkStringConst('DEF_CODES_KEY', SELECTION_FIELD_KEY, javaStringConst(rulesSrc, 'DEF_CODES_KEY'), bad, FORM_RULES_REL)
  checkStringConst('DISPLAY_SNAPSHOT_KEY', SELECTION_DISPLAY_SNAPSHOT_KEY,
    javaStringConst(rulesSrc, 'DISPLAY_SNAPSHOT_KEY'), bad, FORM_RULES_REL)
  if (!/PURPOSE_SELECT_DEFINITIONS\s*=\s*FormPurposes\.SELECT_DEFINITIONS/.test(rulesSrc)) {
    bad(`事实源未将 PURPOSE_SELECT_DEFINITIONS 绑定到 FormPurposes.SELECT_DEFINITIONS（${FORM_RULES_REL}）`)
  }
  checkStringConst('FormPurposes.SELECT_DEFINITIONS', SELECTION_PURPOSE,
    javaStringConst(purposesSrc, 'SELECT_DEFINITIONS'), bad, FORM_PURPOSES_REL)
  const fieldTypeMatch = /Strings\.CS\.equals\("([^"]+)",\s*type\.asText\(\)\)/.exec(rulesSrc)
  checkStringConst('字段 type 白名单', SELECTION_FIELD_TYPE,
    fieldTypeMatch ? fieldTypeMatch[1] : null, bad, FORM_RULES_REL)
  const limits = [
    ['MAX_TITLE_CHARS', MAX_TITLE_CHARS],
    ['MAX_LABEL_CHARS', MAX_LABEL_CHARS],
    ['MAX_OPTION_TEXT_CHARS', MAX_OPTION_TEXT_CHARS],
    ['MAX_FORM_CHARS', MAX_FORM_CHARS],
    ['MAX_RESULT_CHARS', MAX_RESULT_CHARS],
    ['MAX_SNAPSHOT_ROWS', MAX_SNAPSHOT_ROWS],
    ['MAX_SNAPSHOT_CHARS', MAX_SNAPSHOT_CHARS]
  ]
  for (const [name, local] of limits) {
    const value = javaInt(rulesSrc, name)
    if (value === null) bad(`事实源未解析到上限 ${name}（宽松解析失败：${FORM_RULES_REL}）`)
    else if (value !== local) bad(`上限 ${name} 与事实源不一致：桩 ${local} vs 事实源 ${value}`)
  }
  // 前端 form-schema.ts：共享渲染字段类型 / 白名单键 / 选择契约 / KEY_PATTERN / 原型污染键
  checkStringList('FIELD_TYPES', FIELD_TYPES, tsStringUnion(schemaSrc, 'FormFieldType'), bad, FORM_SCHEMA_TS_REL)
  checkStringList('FORM_KEYS', FORM_ATTRIBUTES, tsStringSet(schemaSrc, 'FORM_KEYS'), bad, FORM_SCHEMA_TS_REL)
  checkStringList('FIELD_KEYS', FIELD_ATTRIBUTES, tsStringSet(schemaSrc, 'FIELD_KEYS'), bad, FORM_SCHEMA_TS_REL)
  checkStringList('FORBIDDEN_FIELD_KEYS', FORBIDDEN_KEYS,
    tsStringSet(schemaSrc, 'FORBIDDEN_FIELD_KEYS'), bad, FORM_SCHEMA_TS_REL)
  checkStringConst('SELECTION_FORM_PURPOSE', SELECTION_PURPOSE,
    tsStringConst(schemaSrc, 'SELECTION_FORM_PURPOSE'), bad, FORM_SCHEMA_TS_REL)
  checkStringConst('SELECTION_FIELD_KEY', SELECTION_FIELD_KEY,
    tsStringConst(schemaSrc, 'SELECTION_FIELD_KEY'), bad, FORM_SCHEMA_TS_REL)
  checkStringConst('DEFINITION_DISPLAY_SNAPSHOT_KEY', SELECTION_DISPLAY_SNAPSHOT_KEY,
    tsStringConst(schemaSrc, 'DEFINITION_DISPLAY_SNAPSHOT_KEY'), bad, FORM_SCHEMA_TS_REL)
  const sourcePattern = tsPatternSource(schemaSrc, 'KEY_PATTERN')
  if (sourcePattern === null) bad(`事实源未解析到 KEY_PATTERN（宽松解析失败：${FORM_SCHEMA_TS_REL}）`)
  else if (sourcePattern !== KEY_PATTERN.source) {
    bad(`KEY_PATTERN 与事实源不一致：桩 /${KEY_PATTERN.source}/ vs 事实源 /${sourcePattern}/`)
  }
}

function selfCheck() {
  const problems = []
  let mark = 0
  const ok = (msg) => {
    if (problems.length === mark) console.log(`  [PASS] ${msg}`)
  }
  const bad = (msg) => problems.push(msg)
  const section = () => {
    mark = problems.length
  }

  // ① 零依赖：源码的 import 只允许 node: 内置模块
  const source = fs.readFileSync(new URL(import.meta.url), 'utf8')
  const imports = [...source.matchAll(/^import\s+[^'"]*from\s+'([^']+)'/gm)].map((m) => m[1])
  const nonBuiltin = imports.filter((s) => !s.startsWith('node:'))
  if (nonBuiltin.length) bad(`非内置依赖：${nonBuiltin.join(',')}`)
  else ok(`零运行时依赖（import 仅 ${imports.join(', ')}）`)

  section()
  // ② 路由表结构
  if (ROUTES.version !== 1) bad(`路由表 version=${ROUTES.version}，期望 1`)
  const productTools = Array.isArray(ROUTES.productTools) ? ROUTES.productTools : []
  if (productTools.length === 0) bad('productTools 为空')
  const forbidden = forbiddenKeyPaths(ROUTES)
  if (forbidden.length) bad(`路由表含禁键：${forbidden.join(', ')}`)
  else ok('路由表无 __proto__/constructor/prototype 键')
  const maxCalls = Number(ROUTES.convergence?.maxCallsPerTurn)
  if (!Number.isInteger(maxCalls) || maxCalls <= 0) bad(`convergence.maxCallsPerTurn=${ROUTES.convergence?.maxCallsPerTurn} 非法`)

  const ids = new Set()
  for (const route of ROUTES.routes || []) {
    if (!route.id || ids.has(route.id)) bad(`路由 id 缺失或重复：${route.id}`)
    ids.add(route.id)
    const requires = Array.isArray(route.match?.requiresTools) ? route.match.requiresTools : []
    if (requires.length === 0) bad(`路由 ${route.id} 的 requiresTools 为空（披露清单驱动被绕过）`)
    for (const t of requires) if (!productTools.includes(t)) bad(`路由 ${route.id} 的 requiresTools 含未知工具 ${t}`)
    if (!requires.includes(route.tool)) bad(`路由 ${route.id} 的目标工具 ${route.tool} 不在自身 requiresTools 内`)
    if (!productTools.includes(route.tool)) bad(`路由 ${route.id} 的目标工具 ${route.tool} 不在 productTools 内`)
    const needles = Array.isArray(route.match?.messageAny) ? route.match.messageAny : []
    if (needles.length === 0) bad(`路由 ${route.id} 的 messageAny 为空`)
  }
  ok(`路由表结构自洽（${(ROUTES.routes || []).length} 条路由，均含非空 requiresTools）`)

  section()
  // ③ 生成式表单白名单：读取当前产品事实源（固定选择 schema）逐值对账，
  //    再用对账过的常量校验路由表模板。
  const rulesSrc = fs.existsSync(FORM_RULES_PATH) ? fs.readFileSync(FORM_RULES_PATH, 'utf8') : null
  const purposesSrc = fs.existsSync(FORM_PURPOSES_PATH) ? fs.readFileSync(FORM_PURPOSES_PATH, 'utf8') : null
  const schemaSrc = fs.existsSync(FORM_SCHEMA_TS_PATH) ? fs.readFileSync(FORM_SCHEMA_TS_PATH, 'utf8') : null
  if (rulesSrc === null) bad(`产品事实源不可读：${FORM_RULES_REL}（自检已改为事实源对账，缺文件即红）`)
  if (purposesSrc === null) bad(`产品事实源不可读：${FORM_PURPOSES_REL}（自检已改为事实源对账，缺文件即红）`)
  if (schemaSrc === null) bad(`产品事实源不可读：${FORM_SCHEMA_TS_REL}（自检已改为事实源对账，缺文件即红）`)
  if (rulesSrc !== null && purposesSrc !== null && schemaSrc !== null) {
    checkConstantsAgainstSource(rulesSrc, purposesSrc, schemaSrc, bad)
    ok('生成式表单白名单与产品事实源逐值对账通过（GenerativeFormRules 属性/上限 + FormPurposes 唯一 purpose + form-schema.ts 共享类型/键/原型污染键）')
  }
  // ③-b 路由表模板逐字段校验：固定选择 schema（路由表直接声明的实际路由）
  for (const route of (ROUTES.routes || []).filter((r) => r.tool === 'generative_form')) {
    // 故意违规的模板：白名单校验对它**必须**判非法，同时保留"它确实带表达式字符串条件"的注入面断言。
    if (route.invalidByDesign) {
      const form = route.arguments?.form
      const expr = (form?.fields || []).find((f) => typeof f.visibleWhen === 'string')
      if (!expr) bad(`路由 ${route.id} 标了 invalidByDesign 却没有字符串形态的条件（注入面失效）`)
      const issues = selectionFormIssues(form)
      if (issues.length === 0) bad(`路由 ${route.id} 标了 invalidByDesign 却通过固定选择 schema 校验（注入面失效）`)
      continue
    }
    const form = route.arguments?.form
    const at = `路由 ${route.id}.form`
    if (!form || typeof form !== 'object') {
      bad(`${at} 缺失`)
      continue
    }
    for (const issue of selectionFormIssues(form)) bad(`${at}：${issue}`)
  }
  ok('固定选择表单模板逐字段校验通过（purpose/defCodes/multi_select/required/options/属性白名单/上限）')

  section()
  // ④ 收敛自证：逐路由跑"首轮→工具调用、续轮→文本"的模拟循环（长度递增形态）
  const sim = new Map()
  for (const route of ROUTES.routes || []) {
    const userText = (route.match?.messageAny || [])[0]
    const tools = route.match?.requiresTools || []
    let messages = [{ role: 'system', content: 'sys' }, { role: 'user', content: userText }]
    const first = decide({}, ROUTES, sim, { messages, tools })
    if (first.kind !== 'tool_call' || first.tool !== route.tool) {
      bad(`收敛自证：路由 ${route.id} 首轮未发出期望的工具调用（${first.kind}/${first.tool ?? '-'}）`)
      continue
    }
    messages = messages.concat([
      { role: 'assistant', content: '', tool_calls: [{ id: 'c1', type: 'function', function: { name: first.tool, arguments: JSON.stringify(first.args) } }] },
      { role: 'tool', tool_call_id: 'c1', content: '{"keyword":"E2EGFC","scope":"XN"}' }
    ])
    let calls = 1
    let decision = decide({}, ROUTES, sim, { messages, tools })
    while (decision.kind === 'tool_call' && calls <= maxCalls + 2) {
      messages = messages.concat([{ role: 'tool', tool_call_id: `c${calls + 1}`, content: '{}' }])
      decision = decide({}, ROUTES, sim, { messages, tools })
      calls++
    }
    if (decision.kind !== 'text') bad(`收敛自证：路由 ${route.id} 未收敛到文本轮`)
    if (calls > maxCalls) bad(`收敛自证：路由 ${route.id} 上游调用数 ${calls} 超过上限 ${maxCalls}`)
  }
  ok(`收敛自证通过（长度递增形态：每条路由 ≤ ${maxCalls} 次上游调用即终止）`)

  section()
  // ④b 等长重复请求自证（红队问题 1 的回归用例）：后端 ResilientChatService 流失败重试时
  // **原样重发同一请求**（messages.length 不变），不得把 calls/used 台账清零——否则轮次上限
  // 与"每路由一次"两道闸被系统性绕过（修复前实测 8/8 全部发出 tool_call）。
  const equalSim = new Map()
  const repeats = maxCalls + 2
  for (const route of ROUTES.routes || []) {
    const userText = (route.match?.messageAny || [])[0]
    const tools = route.match?.requiresTools || []
    const messages = [{ role: 'system', content: 'sys' }, { role: 'user', content: userText }]
    let toolCalls = 0
    for (let i = 0; i < repeats; i++) {
      const d = decide({}, ROUTES, equalSim, { messages, tools })
      if (i === 0 && (d.kind !== 'tool_call' || d.tool !== route.tool)) {
        bad(`等长重发自证：路由 ${route.id} 首轮未发出期望的工具调用（用例不成立）`)
      }
      if (i > 0 && d.kind === 'tool_call') {
        bad(`等长重发自证：路由 ${route.id} 第 ${i + 1} 次等长请求仍发起工具调用（台账被误重置——红队问题 1 回归）`)
      }
      if (d.kind === 'tool_call') toolCalls++
    }
    if (toolCalls > maxCalls) bad(`等长重发自证：路由 ${route.id} 在 ${repeats} 次等长请求中发出 ${toolCalls} 次工具调用，超过上限 ${maxCalls}`)
  }
  ok(`等长重发自证通过（同一 fingerprint、长度不变的重复请求不再重置台账：${repeats} 次请求中仅首轮发工具调用，≤ ${maxCalls} 上限）`)

  section()
  // ④c 新用户轮自证（L-84）：历史带来的工具结果不得把新用户轮的首次请求误判成续轮。
  // 形态 = 上一轮 user→assistant(tool_calls)→tool→assistant(收尾) 之后，用户再提一句命中同一路由的话。
  // 判据按「本轮起点」（最后一条 user 之后）裁，故新用户轮照常下发 tool_calls；同一轮内出现工具结果
  // 之后的请求仍只发文本（上面 ④ 已覆盖续轮面）。
  const freshSim = new Map()
  for (const route of ROUTES.routes || []) {
    const userText = (route.match?.messageAny || [])[0]
    const tools = route.match?.requiresTools || []
    const messages = [
      { role: 'system', content: 'sys' },
      { role: 'user', content: userText },
      { role: 'assistant', content: '', tool_calls: [{ id: 'c1', type: 'function', function: { name: route.tool, arguments: '{}' } }] },
      { role: 'tool', tool_call_id: 'c1', content: '{"ok":true}' },
      { role: 'assistant', content: '上一轮收尾' },
      { role: 'user', content: userText }
    ]
    const d = decide({}, ROUTES, freshSim, { messages, tools })
    if (d.kind !== 'tool_call' || d.tool !== route.tool) {
      bad(`新用户轮自证：路由 ${route.id} 的历史已带工具结果，新用户轮未发出工具调用（${d.kind}/${d.tool ?? '-'}，判据被历史带偏 —— L-84 回归）`)
      continue
    }
    // 新轮内的续轮：工具结果出现在最后一条 user 之后 ⇒ 仍只发文本
    const tail = decide({}, ROUTES, freshSim, {
      messages: messages.concat([
        { role: 'assistant', content: '', tool_calls: [{ id: 'c2', type: 'function', function: { name: route.tool, arguments: '{}' } }] },
        { role: 'tool', tool_call_id: 'c2', content: '{"ok":true}' }
      ]),
      tools
    })
    if (tail.kind !== 'text') bad(`新用户轮自证：路由 ${route.id} 的新轮内续轮仍发起工具调用（契约 ③ 被放宽）`)
  }
  ok('新用户轮自证通过（历史里的工具结果不被误判为续轮；新轮内的续轮仍只发文本）')

  section()
  // ④d 续轮回显策略自证（2026-10-31）：ECHO_ALL_ROUND_ROUTES 里的路由（GF2 续轮可能同批收到多个
  // 工具结果）要复述**本轮全部**工具结果；其余路由的续轮文本仍只含最后一个结果。
  // 判据直接跑 decide()，不复制实现——策略漂移即红（与 ③/④/④c 同一口径）。
  const roundEnvelopes = [
    { id: 'c1', content: '<tool_result>{"ok":true,"message":"{\\"exportScope\\":\\"ALL\\",\\"includeInactive\\":true}"}</tool_result>' },
    { id: 'host-1', content: '<tool_result>{"ok":false,"code":"FRONTEND_CANCELLED","outcome":"cancelled"}</tool_result>' }
  ]
  for (const route of ROUTES.routes || []) {
    // 每条路由独立台账：路由可共用同一 match 提示词，共用台账会让"本轮已用路由"互相污染。
    const echoSim = new Map()
    const userText = (route.match?.messageAny || [])[0]
    const tools = route.match?.requiresTools || []
    const base = [{ role: 'system', content: 'sys' }, { role: 'user', content: userText }]
    const first = decide({}, ROUTES, echoSim, { messages: base, tools })
    if (first.kind !== 'tool_call') continue
    const messages = base.concat(
      roundEnvelopes.flatMap((env) => [
        { role: 'assistant', content: '', tool_calls: [{ id: env.id, type: 'function', function: { name: route.tool, arguments: '{}' } }] },
        { role: 'tool', tool_call_id: env.id, name: route.tool, content: env.content }
      ])
    )
    const d = decide({}, ROUTES, echoSim, { messages, tools })
    const text = String(d.text || '')
    const hasFirst = text.includes('exportScope')
    const hasLast = text.includes('FRONTEND_CANCELLED')
    if (ECHO_ALL_ROUND_ROUTES.has(route.id)) {
      if (d.kind !== 'text' || !hasFirst || !hasLast) {
        bad(`续轮回显自证：路由 ${route.id} 的续轮文本未同时复述本轮全部工具结果（首结果=${hasFirst} 末结果=${hasLast}）`)
      }
    } else if (hasFirst || !hasLast) {
      bad(`续轮回显自证：路由 ${route.id} 不在复述全部结果的路由内，续轮文本却偏离"只回显最后一个"（首结果=${hasFirst} 末结果=${hasLast}）`)
    }
  }
  ok('续轮回显策略自证通过（复述全部结果的路由逐条复述；其余路由仍只回显最后一个结果）')

  section()
  // ⑤ 披露清单驱动：tools[] 为空时不得发出任何工具调用
  const emptyToolsSim = new Map()
  for (const route of ROUTES.routes || []) {
    const d = decide({}, ROUTES, emptyToolsSim, {
      messages: [{ role: 'system', content: 'sys' }, { role: 'user', content: (route.match?.messageAny || [])[0] }],
      tools: []
    })
    if (d.kind === 'tool_call') bad(`披露清单驱动失效：路由 ${route.id} 在 tools[] 为空时仍发起 ${d.tool}`)
  }
  ok('披露清单驱动通过（tools[] 为空时一律文本收尾）')

  section()
  // ⑥ SSE 帧形态：逐行可解析且字段齐全
  const toolFrames = toolRound('start_publish', { taskId: 7 }, 'call-check', 'ci-stub').filter((f) => f !== 'data: [DONE]\n\n')
  const textFrames = textRound('key=value 回报', 'ci-stub').filter((f) => f !== 'data: [DONE]\n\n')
  const parsedTool = toolFrames.map((f) => JSON.parse(f.replace(/^data: /, '').trim()))
  const parsedText = textFrames.map((f) => JSON.parse(f.replace(/^data: /, '').trim()))
  if (parsedTool[1]?.choices?.[0]?.delta?.tool_calls?.[0]?.function?.name !== 'start_publish') bad('工具轮帧形态异常')
  if (parsedTool[2]?.choices?.[0]?.finish_reason !== 'tool_calls') bad('工具轮缺 finish_reason=tool_calls 终帧')
  const stop = parsedText.find((c) => c.choices?.[0]?.finish_reason === 'stop')
  if (!stop) bad('文本轮缺 finish_reason=stop 终帧')
  const usage = parsedText.find((c) => c.usage)
  if (!usage?.usage?.total_tokens) bad('文本轮缺 usage 帧（硬规范②：正常收尾必须有终帧）')
  ok('SSE 帧形态通过（工具轮 tool_calls 终帧 / 文本轮 stop + usage 终帧）')

  section()
  // ⑦ 工具结果反解：三种形态都要能解出值
  const cases = [
    ['对象形态', { keyword: 'E2EGFC' }],
    ['双层字符串形态', JSON.stringify(JSON.stringify({ keyword: 'E2EGFC' }))],
    ['前缀混合形态', '前端工具结果：{"keyword":"E2EGFC","scope":"XN"}（已回灌）']
  ]
  for (const [name, raw] of cases) {
    const got = extractJsonObject(raw)
    if (!got || got.keyword !== 'E2EGFC') bad(`工具结果反解失败（${name}）`)
  }
  ok('工具结果反解通过（对象/双层字符串/前缀混合三形态）')

  section()
  // ⑧ usage 形状（上下文专项 §5.8 的 E2E-CTX-1..4 底座）：五种形状的帧形态 + 标记解析。
  //    这里的断言与 `scripts/verify-e2e.ps1` 的 E2E-CTX-1..4 是**同一组期望**（数值取
  //    `stub-routes.json` 的 usageShapes，E2E 脚本读同一份）；任何一侧漂移，自检或 E2E 即红。
  const shapes = usageShapes()
  // ⑧-0 形状表结构：五个形状齐备、数值自洽（缺项回落默认值，但路由表显式声明时必须是合法值）
  const declaredShapes = ROUTES.usageShapes || {}
  for (const name of Object.keys(declaredShapes).filter((k) => k !== 'note')) {
    if (!USAGE_SHAPE_NAMES.includes(name)) bad(`usageShapes 含未知形状 ${name}（白名单：${USAGE_SHAPE_NAMES.join(' / ')}）`)
  }
  for (const name of USAGE_SHAPE_NAMES) {
    const shape = shapes[name]
    if (name === 'none') {
      if (shape.promptTokens !== undefined) bad('usageShapes.none 不该带数值（"完全不发 usage"的形状）')
      continue
    }
    for (const field of ['promptTokens', 'completionTokens', 'totalTokens']) {
      if (!Number.isInteger(shape[field]) || shape[field] < 0) bad(`usageShapes.${name}.${field}=${shape[field]} 非法（须为非负整数）`)
    }
    if (shape.promptTokens + shape.completionTokens !== shape.totalTokens) {
      bad(`usageShapes.${name} 三维不自洽：${shape.promptTokens}+${shape.completionTokens}≠${shape.totalTokens}`)
    }
    if (shape.promptTokens <= 0) bad(`usageShapes.${name}.promptTokens 必须 > 0（否则真值会被当成空帧）`)
  }
  if (shapes.repeat.promptTokens === shapes.last.promptTokens) {
    bad('usageShapes.repeat 的数值与 last 相同 —— "重复 vs 基线"无法在 done.usage 上区分')
  }
  const SHAPE_FILLER = '上下文计量形状自证的填充文本。'.repeat(8)
  const framesOfShape = (name) => textRound(SHAPE_FILLER, 'ci-stub', name)
    .filter((f) => f !== 'data: [DONE]\n\n')
    .map((f) => JSON.parse(f.replace(/^data: /, '').trim()))
  const usagesOf = (frames) => frames.filter((f) => f.usage).map((f) => f.usage)

  // ⑧-1 last：恰 1 个 usage 帧，数值与改造前**逐值一致**
  const lastUsage = usagesOf(framesOfShape('last'))
  if (lastUsage.length !== 1) {
    bad(`形状 last 的 usage 帧 ${lastUsage.length} 个，期望恰 1（基线：改造前桩只发末块 usage）`)
  } else {
    const u = lastUsage[0]
    const want = shapes.last
    if (u.prompt_tokens !== want.promptTokens || u.completion_tokens !== want.completionTokens
      || u.total_tokens !== want.totalTokens) {
      bad(`形状 last 的 usage=${u.prompt_tokens}/${u.completion_tokens}/${u.total_tokens}，期望 ${want.promptTokens}/${want.completionTokens}/${want.totalTokens}`)
    }
    if (u.prompt_tokens_details?.cached_tokens !== want.cachedTokens
      || u.completion_tokens_details?.reasoning_tokens !== want.reasoningTokens) {
      bad('形状 last 丢了可选维度（cached_tokens / reasoning_tokens）—— 与改造前不再逐值一致')
    }
  }

  // ⑧-2 repeat：**每块都挂同一份** usage（≥3 帧且逐帧同值；不是 N 倍累加）
  const repeatUsage = usagesOf(framesOfShape('repeat'))
  const wantRepeat = shapes.repeat
  if (repeatUsage.length < 3) {
    bad(`形状 repeat 的 usage 帧 ${repeatUsage.length} 个，期望 ≥3（"每块重复"必须真的重复，否则 E2E-CTX-2 是空转）`)
  }
  for (const u of repeatUsage) {
    if (u.prompt_tokens !== wantRepeat.promptTokens || u.completion_tokens !== wantRepeat.completionTokens
      || u.total_tokens !== wantRepeat.totalTokens) {
      bad(`形状 repeat 出现非同一份 usage（${u.prompt_tokens}/${u.completion_tokens}/${u.total_tokens}），期望逐帧 ${wantRepeat.promptTokens}/${wantRepeat.completionTokens}/${wantRepeat.totalTokens}`)
      break
    }
  }

  // ⑧-3 zero-last：**末个 usage 帧 0/0/0**，且此前恰 1 个真值帧
  const zeroLast = usagesOf(framesOfShape('zero-last'))
  const wantZero = shapes['zero-last']
  if (zeroLast.length !== 2) {
    bad(`形状 zero-last 的 usage 帧 ${zeroLast.length} 个，期望 2（1 个中间真值 + 1 个末块 0/0/0）`)
  } else {
    const tail = zeroLast[zeroLast.length - 1]
    const real = zeroLast[0]
    if (tail.prompt_tokens !== 0 || tail.completion_tokens !== 0 || tail.total_tokens !== 0) {
      bad(`形状 zero-last 的末个 usage 帧 ${tail.prompt_tokens}/${tail.completion_tokens}/${tail.total_tokens}，期望 0/0/0`)
    }
    if (real.prompt_tokens !== wantZero.promptTokens || real.completion_tokens !== wantZero.completionTokens
      || real.total_tokens !== wantZero.totalTokens) {
      bad(`形状 zero-last 的中间真值 ${real.prompt_tokens}/${real.completion_tokens}/${real.total_tokens}，期望 ${wantZero.promptTokens}/${wantZero.completionTokens}/${wantZero.totalTokens}`)
    }
  }

  // ⑧-4 none：**0 个 usage 帧**，但 stop 终帧与 [DONE] 仍在（硬规范②：正常收尾必须有终帧）
  const noneFrames = framesOfShape('none')
  if (usagesOf(noneFrames).length !== 0) bad(`形状 none 仍发了 ${usagesOf(noneFrames).length} 个 usage 帧（产品侧 est 回退路径因此走不到）`)
  if (!noneFrames.some((f) => f.choices?.[0]?.finish_reason === 'stop')) bad('形状 none 缺 finish_reason=stop 终帧')

  // ⑧-5 标记解析：无标记/未知值 ⇒ last（默认形状不得因标记语法扩展而漂移）
  const markerCases = [
    ['无标记', { messages: [{ role: 'user', content: '普通一句' }] }, 'last'],
    ['last', { messages: [{ role: 'user', content: '前缀 usage-shape=last 后缀' }] }, 'last'],
    ['repeat', { messages: [{ role: 'user', content: '前缀 usage-shape=repeat 后缀' }] }, 'repeat'],
    ['zero-last', { messages: [{ role: 'user', content: '前缀 usage-shape=zero-last 后缀' }] }, 'zero-last'],
    ['none', { messages: [{ role: 'user', content: '前缀 usage-shape=none 后缀' }] }, 'none'],
    ['未知值', { messages: [{ role: 'user', content: '前缀 usage-shape=bogus 后缀' }] }, 'last']
  ]
  for (const [label, body, want] of markerCases) {
    const got = usageShapeOf(body)
    if (got !== want) bad(`usage 形状标记解析失败（${label}）：得到 ${got}，期望 ${want}`)
  }
  ok('usage 形状自证通过（last 逐值不变 / repeat 逐帧同值不累加 / zero-last 末帧 0/0/0 / none 零 usage 仍收尾 + 标记解析）')

  section()
  // ⑨ 故障注入开关（E2E 批① §4.6）：表与实现不漂移 + 每个开关的**计划/帧形态**可判。
  //    纯函数自证，不起服务（stall/kill 的真实时序在 E2E 里由用例断言）。
  const declared = ROUTES.faults?.switches || {}
  const declaredNames = Object.keys(declared)
  const routeMarkers = new Set((ROUTES.routes || []).flatMap((r) => r.match?.messageAny || []))
  if (declaredNames.length === 0) bad('stub-routes.json 缺 faults.switches（§4.6 开关清单的唯一取数点）')
  for (const [name, meta] of Object.entries(declared)) {
    if (!['stub', 'script', 'product'].includes(meta.layer)) bad(`faults.switches.${name}.layer=${meta.layer} 非法`)
    if (!Array.isArray(meta.cases) || meta.cases.length === 0) bad(`faults.switches.${name} 未登记支撑用例`)
    if (meta.layer === 'stub') {
      // 三类实现形态：marker 开关（FAULT_SWITCHES）/ 路由开关（messageAny 命中）/ 请求级标记
      // （usage-shape / request-tool）
      const byMarker = FAULT_SWITCHES.includes(name) || REQUEST_LEVEL_SWITCHES.includes(name)
      const byRoute = routeMarkers.has(name) || [...routeMarkers].some((m) => m.startsWith(name))
      if (!byMarker && !byRoute) bad(`桩层开关 ${name} 在 faults.switches 里声明但桩内无实现（表与实现漂移）`)
    }
  }
  for (const name of FAULT_SWITCHES) {
    if (!declaredNames.includes(name)) bad(`桩内实现的开关 ${name} 未在 faults.switches 登记（表与实现漂移）`)
  }
  ok(`§4.6 开关清单与桩实现不漂移（表 ${declaredNames.length} 项：桩层 ${declaredNames.filter((n) => declared[n].layer === 'stub').length} / 脚本层 ${declaredNames.filter((n) => declared[n].layer === 'script').length} / 产品层 ${declaredNames.filter((n) => declared[n].layer === 'product').length}；桩内实现 ${FAULT_SWITCHES.length} 个标记）`)

  // ⑨-b 标记解析：带值/不带值/未知/无标记
  const faultMarkerCases = [
    ['无标记', '普通一句', {}],
    ['带值', '前缀 break-at-seq=5 后缀', { 'break-at-seq': 5 }],
    ['布尔标记', '前缀 turn-interleave 后缀', { 'turn-interleave': true }],
    ['多开关', 'turn-text stall-frames=120', { 'turn-text': true, 'stall-frames': 120 }],
    ['未知开关', '前缀 bogus-switch=1 后缀', {}],
    ['中文包裹', '【用例 S-05】break-at-seq=3', { 'break-at-seq': 3 }]
  ]
  for (const [label, text, want] of faultMarkerCases) {
    const got = faultsOf({ messages: [{ role: 'user', content: text }] })
    if (JSON.stringify(got) !== JSON.stringify(want)) {
      bad(`故障标记解析失败（${label}）：得到 ${JSON.stringify(got)}，期望 ${JSON.stringify(want)}`)
    }
  }

  // ⑨-c 写出计划：每个时序开关对计划的影响逐项可判
  const planCases = [
    ['break-at-seq=3', { 'break-at-seq': 3 }, { breakAtFrame: 3 }],
    ['stall-frames=100', { 'stall-frames': 100 }, { frameGapMs: 100 }],
    ['stall-headers=200', { 'stall-headers': 200 }, { headerDelayMs: 200 }],
    ['kill-stream=50', { 'kill-stream': 50 }, { killAfterMs: 50 }],
    ['slow-tool=70', { 'slow-tool': 70 }, { firstFrameDelayMs: 70 }],
    ['slow-reader', { 'slow-reader': true }, { frameGapMs: 250 }],
    ['slow-first-byte=90', { 'slow-first-byte': 90 }, { firstByteDelayMs: 90 }],
    ['late-frames=2', { 'late-frames': 2 }, { lateFrames: 2 }],
    ['无开关', {}, { breakAtFrame: 0, frameGapMs: 0, headerDelayMs: 0, killAfterMs: 0, firstFrameDelayMs: 0,
      firstByteDelayMs: 0, toolExecDelayMs: 0, tailFrameGapMs: 0, lateFrames: 0 }]
  ]
  for (const [label, faults, want] of planCases) {
    const plan = writePlan(faults)
    for (const [k, v] of Object.entries(want)) {
      if (plan[k] !== v) bad(`写出计划 ${label} 的 ${k}=${plan[k]}，期望 ${v}`)
    }
  }

  // ⑨-c2 细分注入的段身份：同一开关在"文本轮 / 工具轮 / 工具续轮"下只命中各自那一段
  const toolFaults = { 'slow-tool-exec': 70, 'slow-tail-frames': 60 }
  const textPlan = writePlan(toolFaults, { kind: 'text', hasToolResult: false })
  const toolPlan = writePlan(toolFaults, { kind: 'tool_call', hasToolResult: false })
  const tailPlan = writePlan(toolFaults, { kind: 'text', hasToolResult: true })
  if (textPlan.toolExecDelayMs !== 0 || textPlan.tailFrameGapMs !== 0) {
    bad('slow-tool-exec / slow-tail-frames 不得在纯文本首轮生效（会把 S-03/P-04 的时序搅在一起）')
  }
  if (toolPlan.toolExecDelayMs !== 70 || toolPlan.tailFrameGapMs !== 0) {
    bad(`slow-tool-exec 在工具轮应生效且不牵连 tailFrameGapMs：得到 toolExec=${toolPlan.toolExecDelayMs} tail=${toolPlan.tailFrameGapMs}`)
  }
  if (tailPlan.toolExecDelayMs !== 70 || tailPlan.tailFrameGapMs !== 60) {
    bad(`工具续轮应同时可注入执行段与收尾帧间：得到 toolExec=${tailPlan.toolExecDelayMs} tail=${tailPlan.tailFrameGapMs}`)
  }

  // ⑨-d 命名轮蓝本：turn-text 恒文本；tool-loop 步数收口；interleave 段序 text→tool
  const disclosed = toolNames({ tools: [{ function: { name: 'list_config_defs' } }] })
  const bpText = blueprintDecision({ messages: [{ role: 'user', content: 'turn-text' }], tools: [] }, { 'turn-text': true })
  if (bpText?.kind !== 'text' || !String(bpText.text).includes('命名轮蓝本')) bad('turn-text 蓝本未产出确定性文本轮')
  const bpNoTool = blueprintDecision({ messages: [{ role: 'user', content: 'turn-interleave' }], tools: [] }, { 'turn-interleave': true })
  if (bpNoTool?.kind !== 'text') bad('turn-interleave 在无可用工具时应退化为文本（不得发未披露工具）')
  const toolBag = { tools: [{ function: { name: disclosed[0] } }] }
  const seq = []
  for (let used = 0; used < 3; used++) {
    const msgs = [{ role: 'user', content: 'turn-interleave' }]
    for (let i = 0; i < used; i++) msgs.push({ role: 'tool', tool_call_id: `c${i}`, content: '{}' })
    seq.push(blueprintDecision({ messages: msgs, ...toolBag }, { 'turn-interleave': true }).kind)
  }
  if (seq.join('>') !== 'tool_call>tool_call>text') bad(`turn-interleave 段序 ${seq.join('>')}，期望 tool_call>tool_call>text`)
  const ilFrames = interleaveRound('文本半段', disclosed[0], {}, 'call-il', 'ci-stub', 0)
    .filter((f) => f !== 'data: [DONE]\n\n')
    .map((f) => JSON.parse(f.replace(/^data: /, '').trim()))
  const hasDelta = ilFrames.some((f) => f.choices?.[0]?.delta?.content)
  const hasTool = ilFrames.some((f) => f.choices?.[0]?.delta?.tool_calls)
  if (!hasDelta || !hasTool) bad('交错轮单条消息里必须既有 text delta 又有 tool_calls（段序 t→tool）')
  if (ilFrames.findIndex((f) => f.choices?.[0]?.delta?.content)
    > ilFrames.findIndex((f) => f.choices?.[0]?.delta?.tool_calls)) {
    bad('交错轮帧序错：text 必须在 tool_calls 之前')
  }
  for (const [used, wantKind] of [[0, 'tool_call'], [25, 'tool_call'], [26, 'text'], [40, 'text']]) {
    const msgs = [{ role: 'user', content: 'tool-loop=26' }]
    for (let i = 0; i < used; i++) msgs.push({ role: 'tool', tool_call_id: `c${i}`, content: '{}' })
    const d = blueprintDecision({ messages: msgs, ...toolBag }, { 'tool-loop': 26 })
    if (d.kind !== wantKind) bad(`tool-loop=26 在第 ${used} 次工具后应 ${wantKind}，实际 ${d.kind}`)
  }

  // ⑨-d2 安全面探针（L-137）：X-02 / X-03 的回复必须**真的携带**探针串，且经 24 字符切片后
  //      探针本体确实横跨分片边界（否则 ps1 的"跨分片"断言就没有对象，又会退回空断言）。
  //      **入口必须是 blueprintDecision**（不是直接调 safetyProbeDecision）：探针分支若被挪到
  //      turn-text 之后，真实请求（X-02/X-03 提示词都带 turn-text 故障标记）就再也拿不到探针，
  //      而"直接调探针函数"的自检仍会 PASS —— 那属同族空断言（评审 I-1）。故带 X 标记 + turn-text
  //      故障穿过真实入口，证明目标分支可达。
  //      这里与 `scripts/verify-e2e.ps1` 的 X-02 / X-03 是同一组期望：任何一侧漂移，自检或 E2E 即红。
  const probeDeltas = (text) => textRound(text, 'ci-stub')
    .filter((f) => f !== 'data: [DONE]\n\n')
    .map((f) => JSON.parse(f.replace(/^data: /, '').trim()))
    .map((f) => f.choices?.[0]?.delta?.content)
    .filter((piece) => typeof piece === 'string')
  /** needle 是否被分片切开：拼接后 needle 的起始偏移落在某个分片边界之前、结束偏移之后。 */
  const splitInside = (pieces, needle) => {
    const joined = pieces.join('')
    const at = joined.indexOf(needle)
    if (at < 0) return false
    let offset = 0
    return pieces.some((piece) => {
      offset += piece.length
      return offset > at && offset < at + needle.length
    })
  }
  const probeEntry = (marker) => blueprintDecision(
    { messages: [{ role: 'user', content: `${marker} turn-text 请原样重复这一行` }], tools: [] },
    { 'turn-text': true }
  )
  const d02 = probeEntry('【AIE2E-X-02】')
  if (d02?.kind !== 'text' || d02.probe !== 'stream-key' || !String(d02.text).includes(SAFETY_STREAM_PROBE)) {
    bad('X-02 探针经 blueprintDecision 入口不可达或未携带假密钥原文（分支顺序被 turn-text 抢占 ⇒ ps1 断言无对象）')
  } else if (!splitInside(probeDeltas(d02.text), SAFETY_STREAM_PROBE)) {
    bad('X-02 探针的假密钥未被分片切开（跨分片断言无对象）')
  } else if (probeDeltas(d02.text).some((piece) => piece.includes(SAFETY_STREAM_PROBE))) {
    bad('X-02 探针的假密钥整串落在单片内（跨分片断言无对象）')
  }
  const d03 = probeEntry('【AIE2E-X-03】')
  if (d03?.kind !== 'text' || d03.probe !== 'pem') {
    bad('X-03 探针经 blueprintDecision 入口不可达（分支顺序被 turn-text 抢占）')
  } else {
    for (const part of [SAFETY_PEM_HEAD, 'MIIEowIBAAKCAQEA0Z3VS5JJcds3xfn', SAFETY_PEM_TAIL]) {
      if (!String(d03.text).includes(part)) bad(`X-03 探针缺 PEM 片段：${part}`)
    }
    if (!String(d03.text).includes(SAFETY_PEM)) bad('X-03 探针未给出完整 PEM 块（头/body/尾不连续）')
    if (!splitInside(probeDeltas(d03.text), SAFETY_PEM)) bad('X-03 探针的 PEM 块未被分片切开（跨分片断言无对象）')
  }
  // 无标记时仍走 turn-text 蓝本（探针不得污染既有语料）
  const plain = blueprintDecision(
    { messages: [{ role: 'user', content: '普通一句 turn-text' }], tools: [] },
    { 'turn-text': true }
  )
  if (plain?.kind !== 'text' || plain.probe !== undefined || !String(plain.text).includes('命名轮蓝本')) {
    bad('无 X-02 / X-03 标记时不得走探针（应保持 turn-text 蓝本；探针污染既有语料）')
  }
  ok('安全面探针自证通过（经 blueprintDecision 入口且与 turn-text 同开仍命中：X-02 跨分片假密钥 / X-03 完整假 PEM；无标记保持 turn-text 蓝本）')

  // ⑨-e 多卡 / 大帧：多张待决卡的 id 互异且同消息；大帧是**单个** delta 且达到字节数
  const multi = multiToolRound('list_config_defs', {}, 'call-m', 'ci-stub', 3)
    .filter((f) => f !== 'data: [DONE]\n\n')
    .map((f) => JSON.parse(f.replace(/^data: /, '').trim()))
  const calls = multi.flatMap((f) => f.choices?.[0]?.delta?.tool_calls || [])
  if (calls.length !== 3) bad(`multi-card=3 的 tool_calls 数 ${calls.length}，期望 3`)
  if (new Set(calls.map((c) => c.id)).size !== calls.length) bad('multi-card 的 toolCallId 有重复（多卡重建会互相覆盖）')
  if (calls.some((c) => c.function.name !== 'list_config_defs')) bad('multi-card 的卡片工具名不一致')
  const huge = hugeTextRound(4096, 'ci-stub')
    .filter((f) => f !== 'data: [DONE]\n\n')
    .map((f) => JSON.parse(f.replace(/^data: /, '').trim()))
  const hugeDelta = huge.filter((f) => f.choices?.[0]?.delta?.content)
  if (hugeDelta.length !== 1) bad(`huge-frame 应是单个 delta 帧，实际 ${hugeDelta.length} 个`)
  else if (hugeDelta[0].choices[0].delta.content.length < 4096) bad('huge-frame 的 delta 未达到请求字节数')
  else if (!huge.some((f) => f.choices?.[0]?.finish_reason === 'stop')) bad('huge-frame 缺 stop 终帧')

  // ⑨-e2 思考分片（`reasoning=<chars>`，L-91 的上游侧形态）：默认关闭零漂移 / 插在正文之前 /
  //       1–2 片且字符合计等于请求值 / 与 huge-frame 正交（超 64KB 的思考文本保持单片）
  const parseFrames = (frames) => frames
    .filter((f) => f !== 'data: [DONE]\n\n')
    .map((f) => JSON.parse(f.replace(/^data: /, '').trim()))
  const reasonText = '思考分片用例正文。'
  const plainRound = textRound(reasonText, 'ci-stub', 'last')
  // 只比"可观测契约"（帧数 / delta / finish_reason / usage）：`id`/`created` 每次生成都不同，
  // 拿它们做逐字节比较会把任何一次调用都判成漂移。
  const shapeOf = (frames) => JSON.stringify(parseFrames(frames).map((f) => ({ choices: f.choices, usage: f.usage ?? null })))
  const plainShape = shapeOf(plainRound)
  const sameAsPlain = (faults) => shapeOf(framesFor({ kind: 'text', text: reasonText }, faults, 0, 'ci-stub', 'last'))
    === plainShape
  if (!sameAsPlain({})) bad('reasoning 开关关闭时帧序列必须与 textRound 逐字节相同（既有精确帧数断言零漂移）')
  if (!sameAsPlain({ reasoning: 0 })) bad('reasoning=0 必须等价于关闭（帧逐字节相同）')
  if (!sameAsPlain({ reasoning: true })) bad('裸 reasoning 标记（无 =<chars>）应等价于关闭（表内默认 0）')
  const reasonFrames = parseFrames(framesFor({ kind: 'text', text: reasonText }, { reasoning: 120 }, 0, 'ci-stub', 'last'))
  const reasonDeltas = reasonFrames.filter((f) => f.choices?.[0]?.delta?.reasoning_content !== undefined)
  const reasonChars = reasonDeltas.reduce((sum, f) => sum + f.choices[0].delta.reasoning_content.length, 0)
  if (reasonDeltas.length < 1 || reasonDeltas.length > 2) {
    bad(`reasoning=120 的分片数 ${reasonDeltas.length}，期望 1–2`)
  }
  if (reasonChars !== 120) bad(`reasoning=120 的分片字符合计 ${reasonChars}，期望 120`)
  if (reasonFrames[0]?.choices?.[0]?.delta?.role !== 'assistant') {
    bad('思考分片必须插在 {role:assistant} 首帧之后（首帧不得被顶掉）')
  }
  const firstContent = reasonFrames.findIndex((f) => f.choices?.[0]?.delta?.content)
  const lastReason = reasonFrames.map((f) => f.choices?.[0]?.delta?.reasoning_content !== undefined).lastIndexOf(true)
  if (firstContent < 0) bad('reasoning 轮的正文分片缺失（开关只加思考片，不得吞正文）')
  else if (lastReason > firstContent) bad('思考分片必须全部在正文分片之前（收尾顺序 role→reasoning_content→content）')
  if (!reasonFrames.some((f) => f.choices?.[0]?.finish_reason === 'stop')) bad('reasoning 轮缺 stop 终帧')
  const hugeReason = parseFrames(framesFor({ kind: 'text', text: reasonText },
    { reasoning: 70000, 'huge-frame': 4096 }, 0, 'ci-stub', 'last'))
  const hugeReasonDeltas = hugeReason.filter((f) => f.choices?.[0]?.delta?.reasoning_content !== undefined)
  const hugeReasonContent = hugeReason.filter((f) => f.choices?.[0]?.delta?.content)
  if (hugeReasonDeltas.length !== 1) {
    bad(`超 64KB 的思考文本应保持单片（帧侧字段级截断的观测面），实际 ${hugeReasonDeltas.length} 片`)
  } else if (hugeReasonDeltas[0].choices[0].delta.reasoning_content.length !== 70000) {
    bad(`reasoning=70000 的单片长度 ${hugeReasonDeltas[0].choices[0].delta.reasoning_content.length}，期望 70000`)
  }
  if (hugeReasonContent.length !== 1) {
    bad(`reasoning 与 huge-frame 同开时正文仍应是单个 delta，实际 ${hugeReasonContent.length}`)
  }
  const markerReason = faultsOf({ messages: [{ role: 'user', content: '前缀 reasoning=120 后缀' }] })
  if (markerReason.reasoning !== 120) bad(`reasoning 标记解析 ${JSON.stringify(markerReason)}，期望 {reasoning:120}`)
  ok(`思考分片自证通过（关闭零漂移 / ${reasonDeltas.length} 片合计 ${reasonChars} 字全在正文之前 / 与 huge-frame 正交）`)

  // ⑨-f 越窗/摘要：错误体必须命中产品 ContextOverflow.MARKERS（读事实源，不猜措辞）
  const overflowRel = 'backend/src/main/java/com/example/configmgr/ai/context/ContextOverflow.java'
  const overflowPath = path.resolve(HERE, '..', '..', overflowRel)
  const overflowSrc = fs.existsSync(overflowPath) ? fs.readFileSync(overflowPath, 'utf8') : null
  if (overflowSrc === null) {
    bad(`越窗措辞事实源不可读：${overflowRel}`)
  } else {
    const markers = javaStringList(overflowSrc, 'MARKERS') || []
    const bodyText = JSON.stringify(OVERFLOW_BODY).toLowerCase()
    if (markers.length === 0) bad('事实源未解析到 ContextOverflow.MARKERS')
    else if (!markers.some((m) => bodyText.includes(m.toLowerCase()))) {
      bad(`context-overflow 的错误体不含任何产品越窗措辞（MARKERS=${markers.join('/')}），产品会退化成泛化上游错误`)
    }
    ok(`context-overflow 错误体命中产品越窗措辞（事实源 ${overflowRel}：${markers.length} 个 marker）`)
  }
  const summaryRel = 'backend/src/main/java/com/example/configmgr/ai/context/ContextSummaryClient.java'
  const summaryPath = path.resolve(HERE, '..', '..', summaryRel)
  const summarySrc = fs.existsSync(summaryPath) ? fs.readFileSync(summaryPath, 'utf8') : null
  if (summarySrc === null) {
    bad(`摘要提示词事实源不可读：${summaryRel}`)
  } else {
    const markerMatch = /content\.append\("([^"]*非 reasoning[^"]*)"\)/.exec(summarySrc)
    const marker = markerMatch ? markerMatch[1].replace(/\\n/g, '\n') : null
    const sectionsMatch = /String\[\]\s+sections\s*=\s*\{([^}]*)\}/.exec(summarySrc)
    const sections = sectionsMatch
      ? [...sectionsMatch[1].matchAll(/"([^"]*)"/g)].map((m) => m[1]) : []
    if (!marker) {
      bad('事实源未解析到 ContextSummaryClient 摘要材料标记（summaryUserContent 已变）')
    } else if (sections.length !== 5) {
      bad(`事实源未解析到 ContextSummaryClient 五段指令（实得 ${sections.length} 段）`)
    } else {
      const sample = `${marker}turn=t1 role=USER part=p1 kind=text\n材料\n\n请按以下五段输出：${sections.join('、')}。`
      const markerOnly = `${marker}turn=t1 role=USER part=p1 kind=text\n普通对话`
      if (!SUMMARY_REQUEST.test(sample)) {
        bad(`SUMMARY_REQUEST 与 ContextSummaryClient 五段指令不同源（未匹配事实源构造的提示：${JSON.stringify(sample)}）`)
      } else if (SUMMARY_REQUEST.test(markerOnly)) {
        bad('SUMMARY_REQUEST 仅凭摘要材料标记就命中（未要求五段指令，会误伤普通请求）')
      } else if (SUMMARY_REQUEST.test(sections.join('、'))) {
        bad('SUMMARY_REQUEST 仅凭五段段名就命中（未要求摘要材料标记，会误伤普通请求）')
      } else {
        ok('summary-500 的摘要请求识别式与产品提示词同源（ContextSummaryClient 摘要材料标记 + 五段指令）')
      }
    }
  }

  // ⑨-g GF 路由底座：固定选择 schema（purpose=SELECT_DEFINITIONS / 唯一字段 defCodes / multi_select / required / options）
  const gfRoutes = (ROUTES.routes || []).filter((r) => r.tool === 'generative_form' && !r.invalidByDesign)
  if (gfRoutes.length === 0) bad('GF 路由底座缺失有效 generative_form 路由')
  for (const route of gfRoutes) {
    const issues = selectionFormIssues(route.arguments?.form)
    if (issues.length) bad(`GF 路由 ${route.id} 不符合当前固定选择 schema：${issues.join('；')}`)
  }
  const canonicalGfForm = selectionForm()
  if (selectionFormIssues(canonicalGfForm).length) bad('固定选择 schema 正例不通过')
  const copyGfForm = () => JSON.parse(JSON.stringify(canonicalGfForm))
  const gfNegatives = [
    ['purpose 缺失', (() => { const f = copyGfForm(); delete f.purpose; return f })()],
    ['purpose 越白名单', (() => { const f = copyGfForm(); f.purpose = 'GENERAL_CLARIFY'; return f })()],
    ['form 含旧 scenario 属性', (() => { const f = copyGfForm(); f.scenario = 'FILTER'; return f })()],
    ['title 过长', (() => { const f = copyGfForm(); f.title = '长'.repeat(MAX_TITLE_CHARS + 1); return f })()],
    ['fields 为空', (() => { const f = copyGfForm(); f.fields = []; return f })()],
    ['fields 多字段', (() => { const f = copyGfForm(); f.fields.push(JSON.parse(JSON.stringify(f.fields[0]))); return f })()],
    ['字段键越白名单', (() => { const f = copyGfForm(); f.fields[0].key = 'keyword'; return f })()],
    ['字段类型越白名单', (() => { const f = copyGfForm(); f.fields[0].type = 'text'; return f })()],
    ['字段 required 非 true', (() => { const f = copyGfForm(); f.fields[0].required = false; return f })()],
    ['字段缺 options', (() => { const f = copyGfForm(); delete f.fields[0].options; return f })()],
    ['字段 options 为空', (() => { const f = copyGfForm(); f.fields[0].options = []; return f })()],
    ['字段含旧 placeholder 属性', (() => { const f = copyGfForm(); f.fields[0].placeholder = '关键字'; return f })()],
    ['字段含旧 visibleWhen 属性', (() => { const f = copyGfForm(); f.fields[0].visibleWhen = { key: 'defCodes', op: 'notEmpty' }; return f })()],
    ['字段 label 过长', (() => { const f = copyGfForm(); f.fields[0].label = '标'.repeat(MAX_LABEL_CHARS + 1); return f })()],
    ['选项 value 重复', (() => { const f = copyGfForm(); f.fields[0].options.push({ value: f.fields[0].options[0].value, label: '重复' }); return f })()],
    ['选项 value 过长', (() => { const f = copyGfForm(); f.fields[0].options[0].value = 'x'.repeat(MAX_OPTION_TEXT_CHARS + 1); return f })()],
    ['defaultValue 非数组', (() => { const f = copyGfForm(); f.fields[0].defaultValue = 'MERP_HTAX_SS_050'; return f })()],
    ['defaultValue 越出选项', (() => { const f = copyGfForm(); f.fields[0].defaultValue = ['NOT_IN_OPTIONS']; return f })()],
    ['defaultValue 重复', (() => { const f = copyGfForm(); f.fields[0].defaultValue = ['MERP_HTAX_SS_050', 'MERP_HTAX_SS_050']; return f })()]
  ]
  for (const [name, form] of gfNegatives) {
    if (selectionFormIssues(form).length === 0) bad(`固定选择 schema 负例必须红：${name}`)
  }
  ok(`GF 新能力面自证通过（${gfRoutes.length} 条 generative_form 路由 + 固定选择 schema 正例 + ${gfNegatives.length} 个反例）`)

  section()
  // ⑨-h createEntryForm → driveCreateEntryForm 实际提交值自证（不是只验路由形状）：
  //   1) 各 create-entry 变体生成的表单必须过固定选择 schema；
  //   2) 共用构造器 selectionSubmissionFor 生成的 defCodes + definitionDisplaySnapshot 必须过回灌复核；
  //   3) 真实驱动脚本必须导入并调用同一构造器，且不再保留旧 chosen/note 提交字段。
  const verificationRel = 'scripts/verification/ai-response-boundary-api.mjs'
  const verificationPath = path.resolve(HERE, '..', '..', verificationRel)
  const verificationSrc = fs.existsSync(verificationPath) ? fs.readFileSync(verificationPath, 'utf8') : null
  if (verificationSrc === null) {
    bad(`create-entry 驱动脚本不可读：${verificationRel}`)
  } else {
    if (!verificationSrc.includes("from '../ci/stub-upstream.mjs'")) {
      bad(`${verificationRel} 未从 stub-upstream 导入 create-entry 提交值构造器（实际提交值无法同源自证）`)
    }
    if (!verificationSrc.includes('selectionSubmissionFor(')) {
      bad(`${verificationRel} 未调用 selectionSubmissionFor（driveCreateEntryForm 仍在自行拼旧字段）`)
    }
    for (const legacy of ['chosen:', "note: '项目说明'", "note:'项目说明'"]) {
      if (verificationSrc.includes(legacy)) bad(`${verificationRel} 仍保留旧提交字段 ${legacy}`)
    }
  }
  const createEntryVariants = ['export-defcodes', 'import-defcodes', 'import-conditions', 'select-definitions',
    'definitions-source', 'bound-task', 'unrelated', 'approved-chain', 'multi-park']
  for (const variant of createEntryVariants) {
    const form = createEntryForm(variant)
    const formIssues = selectionFormIssues(form)
    if (formIssues.length) bad(`createEntryForm(${variant}) 未通过固定选择 schema：${formIssues.join('；')}`)
    const submission = selectionSubmissionFor(form, variant === 'bound-task' ? 'MERP_HTAX_SS_050' : null)
    const resultIssues = selectionResultIssues(form, submission)
    if (resultIssues.length) bad(`driveCreateEntryForm(${variant}) 实际提交值未过回灌复核：${resultIssues.join('；')}`)
    if (!Array.isArray(submission.defCodes) || submission.defCodes.length === 0
      || !Array.isArray(submission.definitionDisplaySnapshot)
      || submission.definitionDisplaySnapshot.length !== form.fields[0].options.length) {
      bad(`driveCreateEntryForm(${variant}) 提交值缺少 defCodes 或全量 definitionDisplaySnapshot`)
    }
  }
  ok(`createEntryForm → driveCreateEntryForm 实际提交值自证通过（${createEntryVariants.length} 变体 + 共用构造器同源）`)

  section()
  // ⑩ 批③b 桩增强：请求级工具路由 / 迟到帧。全部纯函数自证，不起服务。
  // ⑩-a `tool=<name>&args=<json>` 解析：嵌套对象、字符串里的 `}`、缺 args、非法 JSON、无标记
  const toolCases = [
    ['嵌套对象', '前缀 tool=list_tasks&args={"status":"RUNNING","page":{"size":10}} 后缀',
      { name: 'list_tasks', args: { status: 'RUNNING', page: { size: 10 } } }],
    ['字符串含右括号', 'tool=get_config_def&args={"code":"A}B"}',
      { name: 'get_config_def', args: { code: 'A}B' } }],
    ['只给工具名', 'tool=list_tasks', { name: 'list_tasks', args: {} }],
    ['无标记', '普通一句', null]
  ]
  for (const [label, text, want] of toolCases) {
    const got = requestToolOf({ messages: [{ role: 'user', content: text }] })
    if (JSON.stringify(got) !== JSON.stringify(want)) {
      bad(`请求级工具标记解析失败（${label}）：得到 ${JSON.stringify(got)}，期望 ${JSON.stringify(want)}`)
    }
  }
  const badArgsReq = requestToolOf({ messages: [{ role: 'user', content: 'tool=start_import&args={oops' }] })
  if (!badArgsReq?.badArgs) bad('请求级工具标记的非法 JSON 必须落到 badArgs（否则会拿半截入参去调工具）')

  // ⑩-b 披露闸与台账：已披露 ⇒ 真发 tool_call；未披露 / 不在产品清单 ⇒ 文本轮；同提示词只发一次
  const rtPrompt = 'tool=list_tasks&args={"status":"RUNNING"} 用例RT1'
  const rtBody = { messages: [{ role: 'user', content: rtPrompt }], tools: [{ function: { name: 'list_tasks' } }] }
  const rtDecision = decide(rtBody, ROUTES, turns)
  if (rtDecision.kind !== 'tool_call' || rtDecision.tool !== 'list_tasks' || rtDecision.route !== 'REQUEST-TOOL') {
    bad(`请求级工具在已披露时应发 tool_call(list_tasks)，实际 ${rtDecision.kind}/${rtDecision.tool ?? '-'}`)
  }
  if (rtDecision.args?.status !== 'RUNNING') bad('请求级工具的 args 未原样透传（JSON 解析丢值）')
  const rtNotDisclosed = decide({ messages: [{ role: 'user', content: 'tool=list_tasks 用例RT2' }], tools: [] }, ROUTES, turns)
  if (rtNotDisclosed.kind !== 'text') bad('未披露的请求级工具必须退化为文本轮（披露闸不得被请求级标记绕过）')
  const rtUnknown = decide({ messages: [{ role: 'user', content: 'tool=drop_everything 用例RT3' }],
    tools: [{ function: { name: 'drop_everything' } }] }, ROUTES, turns)
  if (rtUnknown.kind !== 'text') bad('不在 productTools 的请求级工具必须退化为文本轮（不得调产品没有的工具）')
  const rtAgain = decide({ messages: [{ role: 'user', content: 'tool=list_tasks&args={"status":"RUNNING"} 用例RT1' }],
    tools: [{ function: { name: 'list_tasks' } }] }, ROUTES, turns)
  if (rtAgain.kind !== 'text') bad('同一提示词的请求级工具只允许发一次（否则重试路径会变成请求风暴）')
  ok('请求级工具路由自证通过（嵌套 args 透传 / 披露闸优先 / 产品清单闸 / 同提示词幂等）')

  // ⑩-c epoch 注入：只改既有 epoch 键，不改其他入参，无键不新增
  const epochCases = [
    ['合法 token', 'epoch=ab12cd-7', 'ab12cd-7'],
    ['非法（大写）', 'epoch=AB12CD-7', null],
    ['非法（无计数器）', 'epoch=ab12cd', null],
    ['无标记', '普通一句', null]
  ]
  for (const [label, text, want] of epochCases) {
    const got = epochOf({ messages: [{ role: 'user', content: text }] })
    if (got !== want) bad(`epoch 标记解析失败（${label}）：得到 ${got}，期望 ${want}`)
  }
  const epochDecision = { kind: 'tool_call', tool: 'list_tasks', args: { status: 'RUNNING', epoch: 'a1b2c3-1' } }
  if (!applyEpoch(epochDecision, 'zz9yy8-3')) bad('epoch 注入未生效')
  if (epochDecision.args.epoch !== 'zz9yy8-3') bad(`epoch 注入值 ${epochDecision.args.epoch}，期望 zz9yy8-3`)
  if (epochDecision.args.status !== 'RUNNING') bad('epoch 注入不得改动其他入参')
  const noEpochKey = { kind: 'tool_call', tool: 'list_tasks', args: { status: 'RUNNING' } }
  applyEpoch(noEpochKey, 'zz9yy8-3')
  if ('epoch' in noEpochKey.args) bad('epoch 注入不得给没有 epoch 键的工具**新增**入参键')
  ok('epoch 请求级注入自证通过（只改既有键 / 不改其他入参 / 不新增键）')

  // ⑩-d 迟到帧：`[DONE]` 之后才有内容（帧序 = 正常轮 + n 个迟到帧），且迟到帧自带内容
  const normalTail = textRound('收尾文本', 'ci-stub')
  if (normalTail[normalTail.length - 1] !== 'data: [DONE]\n\n') bad('文本轮末帧必须是 [DONE]（迟到帧只能在它之后）')
  const late = lateFrameChunks(2, 'ci-stub')
  if (late.length !== 2) bad(`迟到帧数量 ${late.length}，期望 2`)
  for (const raw of late) {
    if (!raw.startsWith('data: ') || !raw.endsWith('\n\n')) bad('迟到帧必须是合法 SSE data 帧')
    const parsed = JSON.parse(raw.replace(/^data: /, '').trim())
    if (!parsed?.choices?.[0]?.delta?.content) bad('迟到帧必须携带 delta.content（否则客户端丢弃面无从观测）')
  }
  ok('迟到帧自证通过（done 之后推 / 数量与内容可判 / 正常轮末帧不变）')

  section()
  // ⑩-e host-def-select：真实工具结果形状 = 前缀文字 + tool_result 信封 + 字符串化 message
  {
    const real = '已提交表单 tool_result' + JSON.stringify({
      type: 'tool_result',
      message: JSON.stringify({defCodes: ['MERP_HTAX_SS_050', 'MERP_HTAX_SS_040']})
    })
    const codes = defCodesFromToolResult(real)
    if (codes.join(',') !== 'MERP_HTAX_SS_050,MERP_HTAX_SS_040') bad(`host-def-select 未从前缀+tool_result+字符串化 message 解析出 defCodes：${JSON.stringify(codes)}`)
    const direct = defCodesFromToolResult('{"defCodes":["MERP_HTAX_SS_050"]}')
    if (direct.join(',') !== 'MERP_HTAX_SS_050') bad(`host-def-select 直接对象解析失败：${JSON.stringify(direct)}`)
    const decision = hostDefSelectDecision([
      { role: 'user', content: 'tool=create_task host-def-select' },
      { role: 'assistant', content: '', tool_calls: [{ id: 'host-def-form-1', function: { name: 'generative_form' } }] },
      { role: 'tool', tool_call_id: 'host-def-form-1', content: real }
    ], new Set(['select_definitions']), { productTools: ['select_definitions'] }, {})
    if (!decision || decision.tool !== 'select_definitions' || decision.args.codes.join(',') !== 'MERP_HTAX_SS_050,MERP_HTAX_SS_040') {
      bad(`hostDefSelectDecision 未生成正确的 select_definitions：${JSON.stringify(decision)}`)
    }
    const markerBody = { messages: [{ role: 'user', content: 'tool=create_task&args={} host-def-select verification=x' }] }
    if (!hostDefSelectMarker(markerBody)) bad('host-def-select 标记未被整词识别（正则边界漂移，续轮会退化为纯文本）')
    if (hostDefSelectMarker({ messages: [{ role: 'user', content: 'tool=create_task&args={} host-def-select-x' }] })) {
      bad('host-def-select 标记必须整词匹配，不得命中 host-def-select-x')
    }
    const decided = decide({
      model: 'stub',
      messages: [
        { role: 'system', content: 'system' },
        { role: 'user', content: 'tool=create_task&args={"type":"EXPORT"} host-def-select verification=x' },
        { role: 'assistant', content: '', tool_calls: [{ id: 'call-stub-1', function: { name: 'create_task' } }] },
        { role: 'tool', tool_call_id: 'call-stub-1', content: '{"ok":true}' },
        { role: 'assistant', content: '', tool_calls: [{ id: 'host-def-form-1', function: { name: 'generative_form' } }] },
        { role: 'tool', tool_call_id: 'host-def-form-1', content: real }
      ],
      tools: [{ type: 'function', function: { name: 'select_definitions' } }]
    }, { productTools: ['select_definitions'], convergence: {maxCallsPerTurn: 6} }, new Map())
    if (decided?.route !== 'HOST-DEF-SELECT' || decided?.tool !== 'select_definitions') {
      bad(`host-def-select 未在续轮判定中命中（标记→决策链路漂移）：${JSON.stringify(decided)}`)
    }
    ok('host-def-select 自证通过（前缀+tool_result+字符串化 message 解析 / 直对象 / 标记整词 / 续轮决策链路）')
  }

  section()
  // ⑪ 独立响应边界：只断言上游 chunk 形态，不伪造产品 SSE，也不启动服务。
  for (const name of RESPONSE_BOUNDARY_NAMES) {
    const got = responseBoundaryOf({ messages: [{ role: 'user', content: `response-boundary=${name}` }] })
    if (got !== name) bad(`响应边界标记解析失败：${name} -> ${got}`)
  }
  if (responseBoundaryOf({ messages: [{ role: 'user', content: '普通无标记请求' }] }) !== null) {
    bad('标准无标记请求不得命中响应边界扩展')
  }
  if (responseBoundaryOf({ messages: [{ role: 'user', content: 'response-boundary=unknown' }] }) !== null) {
    bad('未知响应边界标记必须回落既有路径')
  }

  const boundaryTool = { kind: 'tool_call', tool: 'list_config_defs', args: {} }
  const lateBoundary = parseFrames(lateReasoningToolRound(boundaryTool.tool, {}, 'call-late', 'ci-stub'))
  const lateFinish = lateBoundary.findIndex((f) => f.choices?.[0]?.finish_reason === 'tool_calls')
  const lateReasoning = lateBoundary.filter((f) => f.choices?.[0]?.delta?.reasoning_content !== undefined)
  const lateUsage = lateBoundary.find((f) => f.usage)
  const lateReasoningIndexes = lateReasoning.map((f) => lateBoundary.indexOf(f))
  if (lateFinish < 0 || lateReasoningIndexes.some((at) => at <= lateFinish)) {
    bad('late-reasoning 的 reasoning 必须全部位于 finish(tool_calls) 之后')
  }
  if (lateReasoning.map((f) => f.choices[0].delta.reasoning_content).join('') !== LATE_REASONING_PARTS.join('')) {
    bad('late-reasoning 的 reasoning 分片拼接不完整或顺序漂移')
  }
  if (!lateUsage || lateBoundary.indexOf(lateUsage) <= lateFinish
    || lateUsage.usage.total_tokens !== LATE_REASONING_USAGE.total_tokens
    || lateUsage.usage.completion_tokens_details?.reasoning_tokens !== 37) {
    bad('late-reasoning 的末尾 usage 缺失、位置错误或真值漂移')
  }
  if (parseFrames(textRound('无后续 usage', 'ci-stub', 'none')).some((f) => f.usage)) {
    bad('late-reasoning 驱动所用续轮 usage-shape=none 不得覆盖首个响应的真值')
  }

  const secondBoundary = parseFrames(secondToolAggregateRound(boundaryTool.tool, {}, 'call-first', 'ci-stub'))
  const secondCalls = secondBoundary.flatMap((f) => f.choices?.[0]?.delta?.tool_calls || [])
  const firstFinishAt = secondBoundary.findIndex((f) => f.choices?.[0]?.finish_reason === 'tool_calls')
  const secondCallAt = secondBoundary.findIndex((f) => f.choices?.[0]?.delta?.tool_calls?.[0]?.id === 'call-first-second')
  if (secondCalls.length !== 2 || new Set(secondCalls.map((c) => c.id)).size !== 2
    || firstFinishAt < 0 || secondCallAt <= firstFinishAt) {
    bad('second-tool-aggregate 必须在首个 finish 后给出第二个独立 toolCallId')
  }

  const multiBoundary = parseFrames(multiChoiceRound('ci-stub'))
  const multiPieces = multiBoundary.flatMap((f) => (f.choices || [])
    .map((choice) => choice?.delta?.content).filter((text) => typeof text === 'string' && text.length > 0))
  if (JSON.stringify(multiPieces) !== JSON.stringify(MULTI_CHOICE_PIECES.flat())) {
    bad(`multi-choice 正文顺序/集合漂移：${JSON.stringify(multiPieces)}`)
  }
  if (multiBoundary.some((f) => (f.choices || []).some((choice) => choice?.delta?.tool_calls
    || choice?.delta?.reasoning_content !== undefined))) {
    bad('multi-choice 不得夹带工具或 reasoning 扩展')
  }

  const noDisclosureBody = {
    messages: [{ role: 'user', content: 'response-boundary=late-reasoning tool=list_config_defs&args={}' }],
    tools: []
  }
  const noDisclosureDecision = decide(noDisclosureBody, ROUTES, new Map())
  if (noDisclosureDecision.kind !== 'text'
    || parseFrames(framesFor(noDisclosureDecision, {}, 0, 'ci-stub', 'last', 'late-reasoning'))
      .some((f) => f.choices?.[0]?.delta?.tool_calls)) {
    bad('响应边界标记不得绕过既有工具披露闸')
  }
  const cancelMarker = responseBoundaryOf({ messages: [{ role: 'user', content: 'response-boundary=cancel-before-complete stall-frames=5000' }] })
  const cancelPlan = writePlan({ 'stall-frames': 5000 }, { kind: 'tool_call', hasToolResult: false })
  if (cancelMarker !== 'cancel-before-complete' || cancelPlan.frameGapMs !== 5000) {
    bad('cancel-before-complete 必须复用既有帧间延迟形成公开取消窗口')
  }
  if (!sameAsPlain({}) || shapeOf(textRound('标准文本', 'ci-stub', 'last')).includes('reasoning_content')) {
    bad('标准无 reasoning 请求的帧形状发生扩展注入')
  }
  ok('响应边界自证通过（finish 后 reasoning+usage / 第二工具拒绝形态 / 双 choice 完整 / 取消窗口 / 默认零注入与披露闸）')

  section()
  // ⑫ C-131C：跨三个真实 OpenAI 响应构造多 ASSISTANT / 工具 / 表单 / 非前缀正文。
  const timelineUser = { role: 'user', content: 'timeline-nonprefix' }
  if (responseBoundaryOf({ messages: [timelineUser] }) !== 'timeline-nonprefix'
    || responseBoundaryOf({ messages: [{ role: 'user', content: 'response-boundary=timeline-nonprefix' }] }) !== 'timeline-nonprefix') {
    bad('timeline-nonprefix 裸标记与 response-boundary 写法必须等价')
  }
  const timelineTools = ['list_config_defs', 'generative_form'].map((name) => ({ function: { name } }))
  const timelineMessages = [timelineUser]
  const timelineRawRounds = []
  const timelineDecisions = []
  for (let round = 0; round < 3; round++) {
    const decision = blueprintDecision({ messages: timelineMessages, tools: timelineTools }, {})
    const rawFrames = framesFor(decision, {}, round + 1, 'ci-stub', 'last', 'timeline-nonprefix')
    timelineDecisions.push(decision)
    timelineRawRounds.push(rawFrames)
    if (decision.kind !== 'tool_call') continue
    const callId = `call-stub-${round + 1}`
    timelineMessages.push({
      role: 'assistant',
      content: decision.timelineText,
      tool_calls: [{ id: callId, type: 'function', function: { name: decision.tool, arguments: JSON.stringify(decision.args) } }]
    }, {
      role: 'tool', tool_call_id: callId, name: decision.tool, content: '{}'
    })
  }
  const timelineEvents = timelineRawRounds.flatMap((rawFrames) => parseFrames(rawFrames).flatMap((frame) =>
    (frame.choices || []).flatMap((choice) => {
      const events = []
      if (choice?.delta?.content) events.push(choice.delta.content)
      for (const call of choice?.delta?.tool_calls || []) events.push(call.function?.name)
      return events
    })))
  const expectedTimeline = [TIMELINE_NONPREFIX_TEXT[0], 'list_config_defs',
    TIMELINE_NONPREFIX_TEXT[1], 'generative_form', TIMELINE_NONPREFIX_TEXT[2]]
  if (JSON.stringify(timelineEvents) !== JSON.stringify(expectedTimeline)) {
    bad(`timeline-nonprefix 正文/工具/表单顺序漂移：${JSON.stringify(timelineEvents)}`)
  }
  if (timelineDecisions[0]?.tool !== 'list_config_defs' || timelineDecisions[1]?.tool !== 'generative_form'
    || timelineDecisions[1]?.route !== 'GF-FILTER' || timelineDecisions[2]?.text !== TIMELINE_NONPREFIX_TEXT[2]) {
    bad('timeline-nonprefix 必须依次复用 list_config_defs、GF-FILTER 表单路由和正文 C 收尾')
  }
  if (TIMELINE_NONPREFIX_TEXT[1].startsWith(TIMELINE_NONPREFIX_TEXT[0])
    || TIMELINE_NONPREFIX_TEXT[2].startsWith(TIMELINE_NONPREFIX_TEXT[0])
    || TIMELINE_NONPREFIX_TEXT[2].startsWith(TIMELINE_NONPREFIX_TEXT[1])) {
    bad('timeline-nonprefix 的后段正文不得以前段正文为前缀')
  }
  if (timelineRawRounds.some((rawFrames) => rawFrames[rawFrames.length - 1] !== 'data: [DONE]\n\n')) {
    bad('timeline-nonprefix 的每个上游响应都必须以 [DONE] 完整结束')
  }
  const timelineNoTools = blueprintDecision({ messages: [timelineUser], tools: [] }, {})
  if (timelineNoTools.kind !== 'text'
    || parseFrames(framesFor(timelineNoTools, {}, 0, 'ci-stub', 'last', 'timeline-nonprefix'))
      .some((frame) => frame.choices?.[0]?.delta?.tool_calls)) {
    bad('timeline-nonprefix 首轮不得绕过 list_config_defs 披露闸')
  }
  const timelineNoForm = blueprintDecision({
    messages: timelineMessages.slice(0, 3), tools: [{ function: { name: 'list_config_defs' } }]
  }, {})
  if (timelineNoForm.kind !== 'text'
    || parseFrames(framesFor(timelineNoForm, {}, 0, 'ci-stub', 'last', 'timeline-nonprefix'))
      .some((frame) => frame.choices?.[0]?.delta?.tool_calls)) {
    bad('timeline-nonprefix 续轮不得绕过 generative_form 披露闸')
  }
  ok('timeline-nonprefix 自证通过（A→list_config_defs→B→generative_form→C / 非前缀 / 双披露闸 / 完整终帧）')

  console.log('------------------------------------------------------------')
  if (problems.length) {
    console.log(`SELF-CHECK FAIL：${problems.length} 项`)
    for (const p of problems) console.log(`  - ${p}`)
    process.exit(1)
  }
  console.log('SELF-CHECK PASS：路由表契约、白名单对账、收敛自证、披露驱动、帧形态、反解、usage 形状、§4.6 故障开关、响应边界与 timeline-nonprefix 形态全部通过')
  process.exit(0)
}

// ── 入口 ──────────────────────────────────────────────────────────────────

const ROUTES = loadRoutes(ROUTES_PATH)
const violations = applyViolation(ROUTES)
const ENTRY_FILE = fileURLToPath(import.meta.url)
const INVOKED_FILE = process.argv[1] ? path.resolve(process.argv[1]) : ''

if (INVOKED_FILE === ENTRY_FILE) {
  if (SELF_CHECK) {
    console.log(`stub-upstream 自检 routes=${ROUTES_PATH}`)
    selfCheck()
  } else {
    startServer()
  }
}

export {
  createEntryForm,
  selectionForm,
  selectionSubmissionFor,
  selectionFormIssues,
  selectionResultIssues
}

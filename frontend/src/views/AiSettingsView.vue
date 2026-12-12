<script setup lang="ts">
import { useCopy } from '@/composables/useCopy'
/**
 * 「AI 设置」页（模型配置专项 §3.7，批②）——三段式：
 * ① provider 卡片（名称/协议/Base URL/路径/密钥/启停/测试连接/来源标签）
 * ② 模型清单（拉取或手填 + 能力位 + 窗口）
 * ③ 全局默认参数（temperature / top_p / max_tokens / 允许用户调整）
 *
 * <h2>交互口径</h2>
 * <ul>
 * <li>三态：loading / error / empty（错误文案按 <b>code</b> 查表，不显示后端中文）；</li>
 * <li>密钥输入 `type=password` + `autocomplete="new-password"`，<b>不做</b>显示明文；输入框留空 =
 * 不修改（提交体里<b>根本不带</b> `apiKey` 键）；</li>
 * <li>删除 / 停用 / 清除密钥都要二次确认；</li>
 * <li>env 兜底提示：`/health.providers` 里有合成行（`synthetic=true`，
 * `id=null`）时，明示"当前配置来自环境变量兜底、还没落库"—— 否则用户看到"库是空的"却仍能用 AI，
 * 完全不知道自己在改哪一层。</li>
 * </ul>
 */
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { defaultTo, head, isEmpty, isFinite, isNil, size, startsWith, trim } from 'lodash'
import { aiApi } from '@/api/ai'
import type { AiHealth } from '@/types/ai'
import { aiConfigApi, type AiDefaults, type AiModelRow, type AiProbeResult, type AiProviderView } from '@/api/aiConfig'
import {
  useAiSettingsCopy,
  describeAiConfigError,
  errorCodeOf,
  probeFailedText,
  probeOkText,
  softDeleteHint
} from '@/constants/ai-settings-copy'
import { useWorkspaceStore } from '@/stores/workspace'
import { logCaughtError } from '@/utils/log-caught-error'

const { t } = useCopy()
/** 文案对象：属性是 getter（取值时按当前语言翻译），模板里照旧写 `T.title`。 */
const T = useAiSettingsCopy()

const workspace = useWorkspaceStore()

const loading = ref(true)
const loadError = ref<unknown>(null)
const providers = ref<AiProviderView[]>([])
const defaults = ref<AiDefaults | null>(null)
const defaultsLoading = ref(true)
const defaultsError = ref<unknown>(null)
const health = ref<AiHealth | null>(null)

/** 每个 provider 的编辑态（key 单独放：留空 = 不改）。 */
interface CardForm {
  displayName: string
  baseUrl: string
  completionsPath: string
  modelsPath: string
  key: string
}
const cardForms = reactive<Record<string, CardForm>>({})
const probeResults = reactive<Record<string, AiProbeResult | null | undefined>>({})
const busy = reactive<Record<string, boolean>>({})
const busyTokens = new Map<string, symbol>()

const selectedProviderId = ref<string | null>(null)
const fetchedModels = ref<string[]>([])
const fetchedCached = ref(false)

const createForm = reactive({ code: '', displayName: '', baseUrl: '', apiKey: '', modelsPath: '/models' })
const manualForm = reactive({ modelId: '', maxContext: '', maxOutput: '' })

const defaultsForm = reactive({
  /** 默认模型下拉的选中值 = `${providerId}::${modelId}`（同名模型靠 providerId 区分） */
  target: '',
  temperature: '',
  topP: '',
  maxTokens: '',
  allowUserParams: true
})

const manualNumberErrors = reactive({maxContext: false, maxOutput: false})
const defaultsNumberErrors = reactive({temperature: false, topP: false, maxTokens: false})

/** env 兜底合成行（M5）：表为空但 env 有 key 时 /health 会多出这一行。 */
const syntheticProviders = computed(() => (health.value?.providers ?? []).filter((p) => defaultTo(p.synthetic, false)))

const selectedProvider = computed(
  () => providers.value.find((p) => p.id === selectedProviderId.value) ?? head(providers.value) ?? null
)

const allModels = computed(() =>
  providers.value
    .filter((p) => p.enabled)
    .flatMap((p) => p.models.filter((m) => m.enabled).map((m) => ({ provider: p, model: m })))
)

const isProvidersEmpty = computed(() => isEmpty(providers.value))

function isBusy(key: string): boolean {
  return defaultTo(busy[key], false)
}

async function withBusy(key: string, action: () => Promise<void>): Promise<void> {
  if (isBusy(key)) {
    return
  }
  const token = Symbol(key)
  busyTokens.set(key, token)
  busy[key] = true
  try {
    await action()
  } finally {
    if (busyTokens.get(key) === token) {
      busyTokens.delete(key)
      busy[key] = false
    }
  }
}

/**
 * 每张卡上一次**服务端**值（脏判据的基线）。key 不在基线里：服务端从不下发明文。
 *
 * <p>没有基线就无法区分"用户改过还没保存"和"服务端刚变" —— 无条件重建表单时，
 * 任何一次 `load()`（他卡保存/启停/拉模型/删模型…）都会把别的卡片的
 * 脏密钥静默清空、把改名打回原样；再点「保存」时请求体没有 `apiKey`（留空 = 不改），页面却
 * 仍提示"已保存"。
 */
const cardBaselines = new Map<string, Omit<CardForm, 'key'>>()

function fillForms(): void {
  const alive = new Set<string>()
  for (const provider of providers.value) {
    alive.add(provider.id)
    const server: Omit<CardForm, 'key'> = {
      displayName: provider.displayName,
      baseUrl: provider.baseUrl,
      completionsPath: provider.completionsPath,
      modelsPath: provider.modelsPath
    }
    const baseline = cardBaselines.get(provider.id)
    const form = cardForms[provider.id]
    if (!form || !baseline) {
      cardForms[provider.id] = { ...server, key: form?.key ?? '' }
    } else {
      const next: CardForm = { ...server, key: form.key }
      for (const field of ['displayName', 'baseUrl', 'completionsPath', 'modelsPath'] as const) {
        if (form[field] !== baseline[field]) {
          next[field] = form[field]
        }
      }
      cardForms[provider.id] = next
    }
    cardBaselines.set(provider.id, server)
  }
  // 已不存在的 provider：表单与基线一起清（否则会留下点不到、却在保存时被读到的幽灵卡）
  for (const key of Object.keys(cardForms)) {
    if (!alive.has(key)) {
      delete cardForms[key]
    }
  }
  for (const id of [...cardBaselines.keys()]) {
    if (!alive.has(id)) {
      cardBaselines.delete(id)
    }
  }
}

/** 默认模型选项的值：providerId + modelId 的二元组（同名模型不会串台）。 */
function modelTargetKey(providerId: string | number, modelId: string): string {
  return `${providerId}::${modelId}`
}

/** 旧配置（只有 modelId、无法唯一归属）的临时选项前缀：保留原值，保存时按未绑定提交。 */
const LEGACY_TARGET_PREFIX = 'legacy::'

/** 已失效绑定（provider 停用/不存在或模型停用/删除）的临时选项前缀：显式展示，不空选中。 */
const INVALID_TARGET_PREFIX = 'invalid::'

/** 绑定的目标当前是否真的可选（provider 已启用 + 模型已启用）。 */
function isSelectableTarget(providerId: string | number, modelId: string): boolean {
  const provider = providers.value.find((item) => item.id === providerId)
  return provider?.id !== undefined && defaultTo(provider.enabled, false)
      && provider.models.some((model) => model.enabled && model.modelId === modelId)
}

/**
 * 回显时把 `(providerId?, modelId?)` 还原成下拉值。
 *
 * - 绑定了 provider：目标不可选（provider 停用/不存在、模型停用/删除）⇒ 显式的"失效"选项；
 * - 旧配置只有 modelId：唯一所有者 ⇒ 直接映射；两家同名/已不存在 ⇒ 显式的"未绑定"选项。
 * 两种情况都不替用户猜边，也不在只改温度时把默认模型静默清掉。
 */
function defaultTargetKeyOf(providerId: string | number | null | undefined, modelId: string | null | undefined): string {
  if (!modelId) {
    return ''
  }
  if (providerId != null) {
    return isSelectableTarget(providerId, modelId)
      ? modelTargetKey(providerId, modelId)
      : `${INVALID_TARGET_PREFIX}${providerId}::${modelId}`
  }
  const owners = providers.value.filter((provider) =>
    provider.enabled && provider.models.some((model) => model.enabled && model.modelId === modelId)
  )
  return size(owners) === 1
    ? modelTargetKey(head(owners)!.id, modelId)
    : `${LEGACY_TARGET_PREFIX}${modelId}`
}

/** 当前回显是否停在"旧配置、未绑定"的临时选项上（模板据此渲染那一行）。 */
const legacyDefaultModelId = computed(() => {
  if (startsWith(defaultsForm.target, LEGACY_TARGET_PREFIX)) {
    return defaultsForm.target.slice(LEGACY_TARGET_PREFIX.length)
  }
  return ''
})

/** 当前回显是否停在"绑定已失效"的临时选项上；失效项的保存由后端 fail-closed 拒绝。 */
const invalidDefaultTarget = computed(() => {
  if (!startsWith(defaultsForm.target, INVALID_TARGET_PREFIX)) {
    return null
  }
  const rest = defaultsForm.target.slice(INVALID_TARGET_PREFIX.length)
  const separator = rest.indexOf('::')
  const providerIdText = rest.slice(0, separator)
  const modelId = rest.slice(separator + 2)
  const provider = providers.value.find((item) => item.id === providerIdText)
  const providerName = provider?.displayName ?? `#${providerIdText}`
  return { key: defaultsForm.target, modelId, providerName }
})

/** 下拉值 → 提交二元组（空 = 两项都清掉）。 */
function splitDefaultTarget(target: string): { providerId: string | null; modelId: string | null } {
  if (isEmpty(target)) {
    return { providerId: null, modelId: null }
  }
  if (startsWith(target, LEGACY_TARGET_PREFIX)) {
    return { providerId: null, modelId: target.slice(LEGACY_TARGET_PREFIX.length) }
  }
  const raw = startsWith(target, INVALID_TARGET_PREFIX)
    ? target.slice(INVALID_TARGET_PREFIX.length)
    : target
  const separator = raw.indexOf('::')
  if (separator < 0) {
    return { providerId: null, modelId: raw }
  }
  const providerIdText = raw.slice(0, separator)
  return {
    providerId: /^[1-9]\d*$/.test(providerIdText) ? providerIdText : null,
    modelId: raw.slice(separator + 2)
  }
}

/** 默认参数区上一次的**服务端**值（脏判据基线，口径同 `cardBaselines`）。 */
type DefaultsSnapshot = {
  target: string
  temperature: string
  topP: string
  maxTokens: string
  allowUserParams: boolean
}
let defaultsBaseline: DefaultsSnapshot | null = null

/**
 * 默认参数区同样"脏值优先"。
 *
 * <p>为什么 `load()` 不能无条件重置五个输入：用户改到一半、去别的卡片点了个操作，
 * 改过的温度/上限会被静默打回，随后保存出去的是**服务端旧值**
 * （与卡片表单的密钥输入同一个缺陷面）。
 */
function fillDefaults(): void {
  const current = defaults.value
  const server: DefaultsSnapshot = {
    target: defaultTargetKeyOf(current?.providerId, current?.modelId),
    temperature: isNil(current?.temperature) ? '' : String(current.temperature),
    topP: isNil(current?.topP) ? '' : String(current.topP),
    maxTokens: isNil(current?.maxTokens) ? '' : String(current.maxTokens),
    allowUserParams: defaultTo(current?.allowUserParams, true)
  }
  const baseline = defaultsBaseline
  // 基线缺失 = 首次加载（全是"干净"值）；有基线时逐字段判脏（脏值保留、干净值跟随服务端）
  if (baseline === null || defaultsForm.target === baseline.target) {
    defaultsForm.target = server.target
  }
  if (baseline === null || defaultsForm.temperature === baseline.temperature) {
    defaultsForm.temperature = server.temperature
  }
  if (baseline === null || defaultsForm.topP === baseline.topP) {
    defaultsForm.topP = server.topP
  }
  if (baseline === null || defaultsForm.maxTokens === baseline.maxTokens) {
    defaultsForm.maxTokens = server.maxTokens
  }
  if (baseline === null || defaultsForm.allowUserParams === baseline.allowUserParams) {
    defaultsForm.allowUserParams = server.allowUserParams
  }
  defaultsBaseline = server
}

let providersLoadSeq = 0
let defaultsLoadSeq = 0
let healthLoadSeq = 0

function applyProviders(nextProviders: AiProviderView[]): void {
  providers.value = nextProviders
  fillForms()
  fillDefaults()
  if (isNil(selectedProviderId.value) && !isEmpty(providers.value)) {
    selectedProviderId.value = head(providers.value)!.id
  }
}

async function refreshProviders(): Promise<void> {
  const seq = ++providersLoadSeq
  loading.value = true
  loadError.value = null
  try {
    const nextProviders = await aiConfigApi.listProviders()
    if (seq === providersLoadSeq) {
      applyProviders(nextProviders)
    }
  } catch (error) {
      logCaughtError(error, 'views/AiSettingsView.vue:310')
    if (seq !== providersLoadSeq) {
      return
    }
    loadError.value = error
    throw error
  } finally {
    if (seq === providersLoadSeq) {
      loading.value = false
    }
  }
}

async function refreshDefaults(): Promise<void> {
  const seq = ++defaultsLoadSeq
  defaultsLoading.value = true
  defaultsError.value = null
  try {
    const nextDefaults = await aiConfigApi.getDefaults()
    if (seq !== defaultsLoadSeq) {
      return
    }
    defaults.value = nextDefaults
    fillDefaults()
  } catch (error) {
    if (seq === defaultsLoadSeq) {
      logCaughtError(error, 'ai-settings:request')
      defaultsError.value = error
    }
  } finally {
    if (seq === defaultsLoadSeq) {
      defaultsLoading.value = false
    }
  }
}

async function refreshHealth(): Promise<void> {
  const seq = ++healthLoadSeq
  try {
    const nextHealth = await aiApi.health()
    if (seq === healthLoadSeq) {
      health.value = nextHealth
    }
  } catch (error) {
    logCaughtError(error, 'ai-settings:request')
    if (seq === healthLoadSeq) {
      health.value = null
    }
  }
}

async function load(): Promise<void> {
  void refreshProviders().catch((error) => logCaughtError(error, 'ai-settings:providers'))
  void refreshDefaults()
  void refreshHealth()
}

/**
 * 进页即声明工作区上下文。
 *
 * <p>为什么必须声明：从导出/导入向导点进设置页时，工作区仍停在上一页 ——
 * `taskType + step` 让后端按 `task:*` 披露工具（模型以为用户还在向导里），旧 `taskId` /
 * `taskStatus` 还会让只读守卫拿别的任务的终态误拒写事件。设置页有自己的页面身份，
 * 这里声明真实 `settings_ai` 并清空全部任务态。
 *
 * <p>身份口径：`settings_ai` 是真实页面 id（路由 meta、`WorkspacePageId`、`PAGE_ROUTES` 同源）；
 * 后端页面白名单需同批登记该 id，未同步前后端会按未知页降级——这是联调边界，不在本页兜底成别的页。
 *
 * <p>边界：只复位页面级事实；任务身份实际变化时由 store 作废旧任务 `recentActions`，
 * 身份不变时保留；`dataVersion` 与契约版本始终保留（见 `stores/workspace.ts#enterPage`）。
 */
function declareWorkspaceContext(): void {
  workspace.enterPage({
    pageId: 'settings_ai',
    page: 'settings_ai',
    taskType: null,
    step: null,
    taskId: null,
    taskStatus: null,
    selectedDefs: [],
    importMode: null
  })
}

onMounted(() => {
  declareWorkspaceContext()
  void load()
})

// ── provider 卡片 ──────────────────────────────────────────────────────────

function keyLabel(provider: AiProviderView): string {
  if (!provider.enabled) {
    return T.keyDisabled
  }
  if (provider.keyStatus === 'UNREADABLE') {
    return T.keyUnreadable
  }
  if (!provider.keyConfigured) {
    return T.keyMissing
  }
  return provider.keyLast4 ? `${T.keyConfigured} · ${T.keyLast4} ${provider.keyLast4}` : T.keyConfigured
}

function sourceLabel(provider: AiProviderView): string {
  return provider.source === 'ENV_SEED' ? T.sourceEnvSeed : T.sourceDb
}

/**
 * 提交体：<b>只带变化字段</b>（批③ I-3 的前端半边）。
 *
 * <h2>为什么不能整张卡片回传</h2>
 * 一次"只改显示名"的保存若也带上 `baseUrl`，后端就要对<b>没变过</b>的地址重跑 URL 闸 ——
 * env 种子的本地桩（http://127.0.0.1:…）因此永远 400 `BLOCKED_PRIVATE_ENDPOINT`，设置页表现为
 * "改不动"。后端已同步改成"地址没变就跳过闸"（双保险）；前端这一侧按变化字段提交，
 * 从源头就不产生"复审既有地址"的请求。
 *
 * <p>key 仍按既有口径：留空 ⇒ 不出现 `apiKey` 键（F2）；填了 ⇒ 只带 `apiKey`。
 */
function providerBody(provider: AiProviderView) {
  const form = cardForms[provider.id]
  const body: {
    displayName?: string
    baseUrl?: string
    completionsPath?: string
    modelsPath?: string
    apiKey?: string
  } = {}
  const displayName = form?.displayName ?? provider.displayName
  const baseUrl = form?.baseUrl ?? provider.baseUrl
  const completionsPath = form?.completionsPath ?? provider.completionsPath
  const modelsPath = form?.modelsPath ?? provider.modelsPath
  if (displayName !== provider.displayName) {
    body.displayName = displayName
  }
  if (baseUrl !== provider.baseUrl) {
    body.baseUrl = baseUrl
  }
  if (completionsPath !== provider.completionsPath) {
    body.completionsPath = completionsPath
  }
  if (modelsPath !== provider.modelsPath) {
    body.modelsPath = modelsPath
  }
  const key = trim(form?.key)
  if (!isEmpty(key)) {
    body.apiKey = key
  }
  return body
}

async function saveProvider(provider: AiProviderView): Promise<void> {
  await withBusy(`save-${provider.id}`, async () => {
    try {
      await aiConfigApi.updateProvider(provider.id, providerBody(provider))
      // 密钥已随本次保存提交 ⇒ 立刻清空输入框（**在刷新之前**）：
      // ① 明文不常驻表单；② 否则下一次重载会把这段"已保存的脏值"继续当成脏值保留，
      // 再点保存就会把同一把密钥重复提交，而"清除密钥"之后也会被它悄悄回滚。
      // 安全判空 —— PUT 已经成功了，卡片这一刻可能已被并发删除（列表与表单一起重建/消失）；
      // 用非空断言会在**成功之后**抛 TypeError，被 catch 说成"保存失败"（把成功误报成失败）。
      clearCardKey(provider.id)
      ElMessage.success(T.saved)
      await refreshProviders().catch((error) => logCaughtError(error, 'ai-settings:providers'))
      // 保存端点可能改写「默认模型」的解析结果：默认参数区必须跟随一次。
      // 脏字段由 fillDefaults 的基线判脏保留；refreshDefaults 内部已吞错并置 defaultsError，
      // 失败只在默认参数区可见可重试，不会把已成功的保存改报为失败。刻意不调用 load()：
      // 那会多请求 health 并重置 loadError，超出本动作范围。
      await refreshDefaults()
    } catch (error) {
      logCaughtError(error, 'ai-settings:request')
      ElMessage.error(describeAiConfigError(error))
    }
  })
}

async function clearKey(provider: AiProviderView): Promise<void> {
  const confirmed = await canConfirm(
    T.clearKeyConfirm,
    t('ai.settings.copy.clearKeyConfirmAction', { name: provider.displayName })
  )
  if (!confirmed) {
    return
  }
  await withBusy(`clear-${provider.id}`, async () => {
    try {
      await aiConfigApi.updateProvider(provider.id, { clearKey: true })
      // 同 saveProvider —— 清除成功后输入框立刻清空，否则脏值保留会让下一次保存
      // 把这把密钥再写回去（"清除"被静默回滚），明文也一直留在表单里。
      // 同 saveProvider 的安全判空 —— 卡片已被并发删除时跳过，不把成功误报成失败。
      clearCardKey(provider.id)
      ElMessage.success(T.saved)
      await refreshProviders().catch((error) => logCaughtError(error, 'ai-settings:providers'))
    } catch (error) {
      logCaughtError(error, 'ai-settings:request')
      ElMessage.error(describeAiConfigError(error))
    }
  })
}

/**
 * N2（R2）：清空某张卡的密钥输入框（卡片已不在 = 无操作）。
 *
 * <p>为什么不用 `cardForms[id]!`：服务端已成功之后，这一拍里他端可能刚把 provider 删掉
 * （`refreshProviders()` 会同步清 `cardForms`），非空断言会抛错并被外层 catch 当成"保存失败"提示用户。
 */
function clearCardKey(providerId: string): void {
  const form = cardForms[providerId]
  if (form) {
    form.key = ''
  }
}

async function toggleEnabled(provider: AiProviderView): Promise<void> {
  if (provider.enabled) {
    const confirmed = await canConfirm(
      T.disableConfirm,
      t('ai.settings.copy.disableConfirmAction', { name: provider.displayName })
    )
    if (!confirmed) {
      return
    }
  }
  await withBusy(`toggle-${provider.id}`, async () => {
    try {
      await aiConfigApi.updateProvider(provider.id, { enabled: !provider.enabled })
      await refreshProviders()
    } catch (error) {
      logCaughtError(error, 'ai-settings:request')
      ElMessage.error(describeAiConfigError(error))
    }
  })
}

/**
 * 删除端点：**先试硬删**（{@code hard=true}），被"仍有模型引用"挡住（409 {@code PROVIDER_IN_USE}）
 * 时回落软删（{@code enabled=false}）并明说走了哪一步。
 *
 * <p>
 * 为什么不是"一律软删"：用户的删除意图是"这个端点不该再出现"；只留一行 disabled 的孤儿配置
 * 会让人以为删失败了。硬删优先 + 明确回落，既尊重意图又不会悄悄丢掉模型清单。
 */
async function removeProvider(provider: AiProviderView): Promise<void> {
  const confirmed = await canConfirm(
    t('ai.settings.copy.removeProviderConfirm', { name: provider.displayName }),
    t('ai.settings.copy.removeProviderConfirmAction', { name: provider.displayName })
  )
  if (!confirmed) {
    return
  }
  await withBusy(`remove-${provider.id}`, async () => {
    try {
      await aiConfigApi.deleteProvider(provider.id, true)
      await refreshProviders()
    } catch (error) {
      if (errorCodeOf(error) !== 'PROVIDER_IN_USE') {
        logCaughtError(error, 'ai-settings:request')
        ElMessage.error(describeAiConfigError(error))
        return
      }
      try {
        await aiConfigApi.deleteProvider(provider.id, false)
        ElMessage.warning(softDeleteHint(size(provider.models)))
        await refreshProviders()
      } catch (fallbackError) {
        logCaughtError(fallbackError, 'ai-settings:delete-fallback')
        ElMessage.error(describeAiConfigError(fallbackError))
      }
    }
  })
}

async function testConnection(provider: AiProviderView): Promise<void> {
  await withBusy(`test-${provider.id}`, async () => {
    try {
      probeResults[provider.id] = await aiConfigApi.testProvider(provider.id)
    } catch (error) {
      logCaughtError(error, 'ai-settings:request')
      probeResults[provider.id] = null
      ElMessage.error(describeAiConfigError(error))
    }
  })
}

function probeText(result: AiProbeResult | null | undefined): string {
  if (!result) {
    return ''
  }
  if (result.ok) {
    return probeOkText(result.modelCount, result.latencyMs)
  }
  return probeFailedText(describeAiConfigError({ code: result.code ?? undefined }))
}

async function createProvider(): Promise<void> {
  await withBusy('create', async () => {
    try {
      const body: Record<string, unknown> = {
        code: trim(createForm.code),
        displayName: trim(createForm.displayName),
        baseUrl: trim(createForm.baseUrl)
      }
      if (!isEmpty(trim(createForm.modelsPath))) {
        body.modelsPath = trim(createForm.modelsPath)
      }
      if (!isEmpty(trim(createForm.apiKey))) {
        body.apiKey = trim(createForm.apiKey)
      }
      const created = await aiConfigApi.createProvider(body)
      selectedProviderId.value = created.id
      createForm.code = ''
      createForm.displayName = ''
      createForm.baseUrl = ''
      createForm.apiKey = ''
      await refreshProviders()
    } catch (error) {
      logCaughtError(error, 'ai-settings:request')
      ElMessage.error(describeAiConfigError(error))
    }
  })
}

// ── 模型清单 ───────────────────────────────────────────────────────────────

/**
 * 拉取模型清单（按 **provider 归属**）。
 *
 * <p>为什么必须钉住归属：`/models` 是慢请求（外网端点），用户点完「拉取」再切到另一个
 * provider 是常态。若把响应无条件写进全局 `fetchedModels` —— A 的模型清单会挂在 B 的
 * 卡片下，用户接着点「添加」就把 A 的模型名加到了 B 上（"provider 切换串模型"）。
 * 现在请求前记住目标 provider，响应回来时该 provider 仍是当前选中的才落地；busy 也按
 * provider 分键（A 在飞不挡 B 的按钮，A 回来也不会替 B 解除 loading）。
 */
async function pullModels(): Promise<void> {
  const provider = selectedProvider.value
  if (!provider) {
    return
  }
  const forProviderId = provider.id
  await withBusy(pullBusyKey(forProviderId), async () => {
    try {
      const result = await aiConfigApi.fetchModels(forProviderId, true)
      if (selectedProvider.value?.id !== forProviderId) {
        return // 已切到别的 provider：这份清单属于旧 provider，不得挂到当前卡片下
      }
      fetchedModels.value = result.models
      fetchedCached.value = result.cached
      if (!result.ok) {
        ElMessage.error(describeAiConfigError({ code: result.code ?? undefined }))
      } else if (isEmpty(result.models)) {
        ElMessage.warning(T.pulledEmpty)
      }
    } catch (error) {
      if (selectedProvider.value?.id !== forProviderId) {
        return // 旧 provider 的失败不弹在当前卡片上
      }
      logCaughtError(error, 'ai-settings:request')
      ElMessage.error(describeAiConfigError(error))
    }
  })
}

/** 「拉取模型」的 busy 键（按 provider 分键，见 {@link pullModels}）。 */
function pullBusyKey(providerId: string): string {
  return `pull-${providerId}`
}

/** 当前选中 provider 是否正在拉取（模板用；选中项为空 = 未在拉取）。 */
const pulling = computed(() => (selectedProvider.value ? isBusy(pullBusyKey(selectedProvider.value.id)) : false))

/**
 * 切换 provider ⇒ 清掉上一个 provider 的「可添加模型」清单。
 *
 * 那份清单是**另一个端点**的事实（`/models` 逐 provider 返回），留在新卡片下再点「添加」
 * 就会把旧 provider 的模型名加到新 provider 上 —— 这正是"切换串模型"的另一半。
 */
watch(selectedProviderId, () => {
  fetchedModels.value = []
  fetchedCached.value = false
})

async function addFetched(modelId: string): Promise<void> {
  const provider = selectedProvider.value
  if (!provider) {
    return
  }
  await withBusy(`add-${modelId}`, async () => {
    try {
      await aiConfigApi.addModel(provider.id, { modelId })
      await refreshProviders()
    } catch (error) {
      logCaughtError(error, 'ai-settings:request')
      ElMessage.error(describeAiConfigError(error))
    }
  })
}

type NumberFieldResult =
  | { kind: 'empty' }
  | { kind: 'valid'; value: number }
  | { kind: 'invalid' }

/** 文本数字入口：空串仍是“未填写”，非空必须是有限数；非法值不得折成 null 静默清空。 */
function parseNumberField(raw: string): NumberFieldResult {
  const trimmed = trim(raw)
  if (isEmpty(trimmed)) {
    return {kind: 'empty'}
  }
  const parsed = Number(trimmed)
  return isFinite(parsed) ? {kind: 'valid', value: parsed} : {kind: 'invalid'}
}

async function addManualModel(): Promise<void> {
  const provider = selectedProvider.value
  if (!provider) {
    return
  }
  const maxContext = parseNumberField(manualForm.maxContext)
  const maxOutput = parseNumberField(manualForm.maxOutput)
  manualNumberErrors.maxContext = maxContext.kind === 'invalid'
  manualNumberErrors.maxOutput = maxOutput.kind === 'invalid'
  if (maxContext.kind === 'invalid' || maxOutput.kind === 'invalid') {
    return
  }
  await withBusy('manual', async () => {
    try {
      const body: Record<string, unknown> = { modelId: trim(manualForm.modelId) }
      if (maxContext.kind === 'valid') {
        body.maxContext = maxContext.value
      }
      if (maxOutput.kind === 'valid') {
        body.maxOutput = maxOutput.value
      }
      await aiConfigApi.addModel(provider.id, body)
      manualForm.modelId = ''
      manualForm.maxContext = ''
      manualForm.maxOutput = ''
      manualNumberErrors.maxContext = false
      manualNumberErrors.maxOutput = false
      await refreshProviders()
    } catch (error) {
      logCaughtError(error, 'ai-settings:request')
      ElMessage.error(describeAiConfigError(error))
    }
  })
}

async function saveModelRow(model: AiModelRow): Promise<void> {
  const provider = selectedProvider.value
  if (!provider) {
    return
  }
  await withBusy(`model-${model.id}`, async () => {
    try {
      await aiConfigApi.updateModel(provider.id, model.modelId, {
        maxContext: model.maxContext,
        maxOutput: model.maxOutput,
        supportsToolCalling: model.supportsToolCalling,
        supportsReasoning: model.supportsReasoning,
        enabled: model.enabled,
        isDefault: model.isDefault
      })
      ElMessage.success(T.saved)
      await refreshProviders().catch((error) => logCaughtError(error, 'ai-settings:providers'))
    } catch (error) {
      logCaughtError(error, 'ai-settings:request')
      ElMessage.error(describeAiConfigError(error))
    }
  })
}

async function removeModelRow(model: AiModelRow): Promise<void> {
  const provider = selectedProvider.value
  if (!provider) {
    return
  }
  const confirmed = await canConfirm(
    t('ai.settings.copy.removeModelConfirm', { modelId: model.modelId }),
    t('ai.settings.copy.removeModelConfirmAction', { modelId: model.modelId })
  )
  if (!confirmed) {
    return
  }
  await withBusy(`model-${model.id}`, async () => {
    try {
      await aiConfigApi.deleteModel(provider.id, model.modelId)
      await refreshProviders()
    } catch (error) {
      logCaughtError(error, 'ai-settings:request')
      ElMessage.error(describeAiConfigError(error))
    }
  })
}

// ── 默认参数 ───────────────────────────────────────────────────────────────

async function saveDefaults(): Promise<void> {
  const temperature = parseNumberField(defaultsForm.temperature)
  const topP = parseNumberField(defaultsForm.topP)
  const maxTokens = parseNumberField(defaultsForm.maxTokens)
  defaultsNumberErrors.temperature = temperature.kind === 'invalid'
  defaultsNumberErrors.topP = topP.kind === 'invalid'
  defaultsNumberErrors.maxTokens = maxTokens.kind === 'invalid'
  if (temperature.kind === 'invalid' || topP.kind === 'invalid' || maxTokens.kind === 'invalid') {
    return
  }
  await withBusy('defaults', async () => {
    try {
      const target = splitDefaultTarget(defaultsForm.target)
      defaults.value = await aiConfigApi.updateDefaults({
        providerId: target.providerId,
        modelId: target.modelId,
        temperature: temperature.kind === 'valid' ? temperature.value : null,
        topP: topP.kind === 'valid' ? topP.value : null,
        maxTokens: maxTokens.kind === 'valid' ? maxTokens.value : null,
        allowUserParams: defaultsForm.allowUserParams
      })
      defaultsNumberErrors.temperature = false
      defaultsNumberErrors.topP = false
      defaultsNumberErrors.maxTokens = false
      fillDefaults()
      ElMessage.success(T.saved)
    } catch (error) {
      logCaughtError(error, 'ai-settings:request')
      ElMessage.error(describeAiConfigError(error))
    }
  })
}

async function canConfirm(message: string, confirmText: string): Promise<boolean> {
  try {
    return await ElMessageBox.confirm(message, T.title, {
      type: 'warning',
      confirmButtonText: confirmText,
      cancelButtonText: t('ai.settings.copy.keepConfiguration')
    }).then(
      () => true,
      (error) => {
        if (error === 'cancel' || error === 'close') {
          return false
        }
        throw error
      }
    )
  } catch (error) {
      logCaughtError(error, 'views/AiSettingsView.vue:803')
    return false
  }
}
</script>

<template>
  <div class="p-4 max-w-5xl" data-testid="ai-settings-view">
    <h3 class="text-base font-semibold mb-1">{{ T.title }}</h3>
    <p class="text-xs text-[#909399] mb-3">{{ T.subtitle }}</p>

    <div v-if="loading && isEmpty(providers)" class="text-sm text-[#909399]" data-testid="ai-settings-loading">{{ T.loading }}</div>
    <div
      v-if="loadError"
      class="text-sm text-[#f56c6c] px-3 py-2 rounded bg-[#fef0f0]"
      data-testid="ai-settings-error"
    >
      {{ T.loadFailed }}：{{ describeAiConfigError(loadError) }}
      <el-button size="small" class="ml-2" data-testid="ai-settings-retry" @click="load">{{ T.retry }}</el-button>
    </div>

    <template v-if="!isEmpty(providers) || (!loading && !loadError)">
      <!-- M5：env 兜底未落库 -->
      <div
        v-if="!isEmpty(syntheticProviders)"
        class="mb-3 px-3 py-2 rounded bg-[#fdf6ec] text-[12px] text-[#b88230]"
        data-testid="env-fallback-hint"
      >
        <div class="font-medium">{{ T.envFallbackTitle }}</div>
        <div>{{ T.envFallbackBody }}</div>
        <div class="mt-1">
          <span v-for="item in syntheticProviders" :key="item.code" class="mr-2">
            {{ item.name }}（{{ T.sourceEnvSeed }} · {{ item.keyRef }}）
          </span>
        </div>
      </div>

      <!-- ① provider 卡片 -->
      <section class="mb-5" data-testid="provider-section">
        <h4 class="text-sm font-medium mb-2">{{ t('views.aiSettings.endpoints') }}</h4>
        <p v-if="isProvidersEmpty" class="text-sm text-[#909399]" data-testid="ai-settings-empty">{{ T.empty }}</p>
        <div
          v-for="provider in providers"
          :key="provider.id"
          class="border border-solid border-[#ebeef5] rounded p-3 mb-3"
          data-testid="provider-card"
        >
          <div class="flex items-center justify-between mb-2">
            <div class="text-sm font-medium">
              {{ provider.displayName }}
              <span class="ml-2 text-[11px] text-[#909399]">{{ provider.code }} · {{ provider.protocol }}</span>
            </div>
            <div class="text-[11px]">
              <span class="mr-2 px-1.5 py-0.5 rounded bg-[#f4f4f5] text-[#909399]" data-testid="provider-source">
                {{ sourceLabel(provider) }}
              </span>
              <span
                class="px-1.5 py-0.5 rounded"
                :class="provider.keyStatus === 'OK' ? 'bg-[#f0f9eb] text-[#67c23a]' : 'bg-[#fef0f0] text-[#f56c6c]'"
                data-testid="provider-key"
              >
                {{ keyLabel(provider) }}
              </span>
            </div>
          </div>

          <div class="grid grid-cols-2 gap-2 text-[12px]">
            <label class="flex items-center gap-2">
              <span class="text-[#909399] w-20 shrink-0">{{ T.displayName }}</span>
              <input v-model="cardForms[provider.id].displayName" data-testid="provider-display-name" class="flex-1 border border-solid border-[#dcdfe6] rounded px-2 py-1" />
            </label>
            <label class="flex items-center gap-2">
              <span class="text-[#909399] w-20 shrink-0">{{ T.baseUrl }}</span>
              <input v-model="cardForms[provider.id].baseUrl" class="flex-1 border border-solid border-[#dcdfe6] rounded px-2 py-1" data-testid="provider-base-url" />
            </label>
            <p class="col-span-2 -mt-1 text-[11px] text-[#909399]">{{ T.baseUrlHint }}</p>
            <label class="flex items-center gap-2">
              <span class="text-[#909399] w-20 shrink-0">{{ T.completionsPath }}</span>
              <input v-model="cardForms[provider.id].completionsPath" class="flex-1 border border-solid border-[#dcdfe6] rounded px-2 py-1" />
            </label>
            <label class="flex items-center gap-2">
              <span class="text-[#909399] w-20 shrink-0">{{ T.modelsPath }}</span>
              <input v-model="cardForms[provider.id].modelsPath" class="flex-1 border border-solid border-[#dcdfe6] rounded px-2 py-1" />
            </label>
            <label class="flex items-center gap-2 col-span-2">
              <span class="text-[#909399] w-20 shrink-0">{{ T.apiKey }}</span>
              <input
                v-model="cardForms[provider.id].key"
                type="password"
                autocomplete="new-password"
                :placeholder="T.keyInputPlaceholder"
                class="flex-1 border border-solid border-[#dcdfe6] rounded px-2 py-1"
                data-testid="key-input"
              />
            </label>
            <p class="col-span-2 -mt-1 text-[11px] text-[#909399]">{{ T.apiKeyHint }}</p>
          </div>

          <div class="mt-2 flex items-center gap-2 text-[12px]">
            <button
              class="px-2 py-1 rounded bg-[#409eff] text-white disabled:opacity-50"
              :disabled="isBusy(`save-${provider.id}`)"
              data-testid="save-provider"
              @click="saveProvider(provider)"
            >
              {{ isBusy(`save-${provider.id}`) ? T.saving : T.save }}
            </button>
            <button class="px-2 py-1 rounded border border-solid border-[#dcdfe6]" :disabled="isBusy(`clear-${provider.id}`)" data-testid="clear-key" @click="clearKey(provider)">
              {{ T.clearKey }}
            </button>
            <button class="px-2 py-1 rounded border border-solid border-[#dcdfe6]" :disabled="isBusy(`test-${provider.id}`)" data-testid="test-provider" @click="testConnection(provider)">
              {{ isBusy(`test-${provider.id}`) ? T.testing : T.testConnection }}
            </button>
            <button class="px-2 py-1 rounded border border-solid border-[#dcdfe6]" :disabled="isBusy(`toggle-${provider.id}`)" data-testid="toggle-provider" @click="toggleEnabled(provider)">
              {{ provider.enabled ? T.disable : T.enable }}
            </button>
            <button class="px-2 py-1 rounded border border-solid border-[#fbc4c4] text-[#f56c6c]" :disabled="isBusy(`remove-${provider.id}`)" data-testid="remove-provider" @click="removeProvider(provider)">
              {{ T.remove }}
            </button>
            <span
              v-if="probeResults[provider.id]"
              class="ml-2"
              :class="probeResults[provider.id]?.ok ? 'text-[#67c23a]' : 'text-[#f56c6c]'"
              data-testid="probe-result"
            >
              {{ probeText(probeResults[provider.id]) }}
            </span>
          </div>
        </div>

        <!-- 新建端点 -->
        <div class="border border-dashed border-[#dcdfe6] rounded p-3" data-testid="create-provider">
          <div class="text-sm font-medium mb-2">{{ T.createTitle }}</div>
          <div class="grid grid-cols-2 gap-2 text-[12px]">
            <label class="flex flex-col gap-1">
              <span class="text-[#909399]">{{ T.code }}</span>
              <input v-model="createForm.code" :placeholder="T.createCodePlaceholder" class="w-full border border-solid border-[#dcdfe6] rounded px-2 py-1" data-testid="create-code" />
            </label>
            <label class="flex flex-col gap-1">
              <span class="text-[#909399]">{{ T.displayName }}</span>
              <input v-model="createForm.displayName" :placeholder="T.createDisplayNamePlaceholder" class="w-full border border-solid border-[#dcdfe6] rounded px-2 py-1" data-testid="create-name" />
            </label>
            <label class="col-span-2 flex flex-col gap-1">
              <span class="text-[#909399]">{{ T.baseUrl }}</span>
              <input v-model="createForm.baseUrl" :placeholder="T.createBaseUrlPlaceholder" class="w-full border border-solid border-[#dcdfe6] rounded px-2 py-1" data-testid="create-base-url" />
              <span class="text-[11px] text-[#909399]">{{ T.baseUrlHint }}</span>
            </label>
            <label class="col-span-2 flex flex-col gap-1">
              <span class="text-[#909399]">{{ T.apiKey }}</span>
              <input
                v-model="createForm.apiKey"
                type="password"
                autocomplete="new-password"
                :placeholder="T.createApiKeyPlaceholder"
                class="w-full border border-solid border-[#dcdfe6] rounded px-2 py-1"
                data-testid="create-key"
              />
              <span class="text-[11px] text-[#909399]">{{ T.apiKeyHint }}</span>
            </label>
          </div>
          <button
            class="mt-2 px-2 py-1 rounded bg-[#409eff] text-white text-[12px] disabled:opacity-50"
            :disabled="isBusy('create')"
            data-testid="create-provider-submit"
            @click="createProvider"
          >
            {{ T.create }}
          </button>
        </div>
      </section>

      <!-- ② 模型清单 -->
      <section class="mb-5" data-testid="model-section">
        <div class="flex items-center gap-2 mb-2">
          <h4 class="text-sm font-medium">{{ T.modelsTitle }}</h4>
          <select v-model="selectedProviderId" class="text-[12px] border border-solid border-[#dcdfe6] rounded px-2 py-1" data-testid="provider-select">
            <option v-for="provider in providers" :key="provider.id" :value="provider.id">{{ provider.displayName }}</option>
          </select>
          <button
            class="px-2 py-1 rounded border border-solid border-[#dcdfe6] text-[12px]"
            :disabled="!selectedProvider || pulling"
            data-testid="pull-models"
            @click="pullModels"
          >
            {{ pulling ? T.pulling : T.pullModels }}
          </button>
          <span v-if="!isEmpty(fetchedModels)" class="text-[11px] text-[#909399]">
            {{ t('views.aiSettings.modelCount', { count: size(fetchedModels) }) }}{{ fetchedCached ? T.pulledCached : '' }}
          </span>
        </div>

        <div v-if="!isEmpty(fetchedModels)" class="mb-2 flex flex-wrap gap-2" data-testid="fetched-models">
          <span v-for="modelId in fetchedModels" :key="modelId" class="text-[12px] px-2 py-1 rounded bg-[#f4f4f5]">
            {{ modelId }}
            <button class="ml-1 text-[#409eff]" :disabled="isBusy(`add-${modelId}`)" data-testid="add-fetched-model" @click="addFetched(modelId)">{{ T.addModel }}</button>
          </span>
        </div>

        <p v-if="!selectedProvider || isEmpty(selectedProvider.models)" class="text-sm text-[#909399]" data-testid="model-empty">
          {{ T.modelsEmpty }}
        </p>
        <table v-else class="w-full text-[12px] border-collapse" data-testid="model-table">
          <thead>
            <tr class="text-left text-[#909399]">
              <th class="py-1 pr-2 font-normal">{{ T.modelId }}</th>
              <th class="py-1 pr-2 font-normal">{{ T.toolCalling }}</th>
              <th class="py-1 pr-2 font-normal">{{ T.reasoning }}</th>
              <th class="py-1 pr-2 font-normal">{{ T.maxContext }}</th>
              <th class="py-1 pr-2 font-normal">{{ T.maxOutput }}</th>
              <th class="py-1 pr-2 font-normal">{{ T.enabled }}</th>
              <th class="py-1 pr-2 font-normal">{{ T.isDefault }}</th>
              <th class="py-1 font-normal"></th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="model in selectedProvider.models" :key="model.id" class="border-t border-solid border-[#ebeef5]" data-testid="model-row">
              <td class="py-1 pr-2">{{ model.modelId }}</td>
              <td class="py-1 pr-2"><input v-model="model.supportsToolCalling" type="checkbox" /></td>
              <td class="py-1 pr-2"><input v-model="model.supportsReasoning" type="checkbox" /></td>
              <td class="py-1 pr-2"><input v-model.number="model.maxContext" type="number" class="w-20 border border-solid border-[#dcdfe6] rounded px-1" /></td>
              <td class="py-1 pr-2"><input v-model.number="model.maxOutput" type="number" class="w-20 border border-solid border-[#dcdfe6] rounded px-1" /></td>
              <td class="py-1 pr-2"><input v-model="model.enabled" type="checkbox" /></td>
              <td class="py-1 pr-2"><input v-model="model.isDefault" type="checkbox" /></td>
              <td class="py-1">
                <button class="text-[#409eff] mr-2" :disabled="isBusy(`model-${model.id}`)" data-testid="save-model-row" @click="saveModelRow(model)">{{ T.save }}</button>
                <button class="text-[#f56c6c]" :disabled="isBusy(`model-${model.id}`)" data-testid="remove-model-row" @click="removeModelRow(model)">{{ T.remove }}</button>
              </td>
            </tr>
          </tbody>
        </table>

        <div class="mt-2 text-[12px]" data-testid="manual-model-form">
          <div class="text-[#909399] mb-1">{{ T.manualAdd }}</div>
          <div class="grid grid-cols-4 gap-2 items-end">
            <label class="flex flex-col gap-1">
              <span class="text-[#909399]">{{ T.modelId }}</span>
              <input v-model="manualForm.modelId" :placeholder="T.manualModelIdPlaceholder" class="w-full border border-solid border-[#dcdfe6] rounded px-2 py-1" data-testid="manual-model-id" />
            </label>
            <label class="flex flex-col gap-1">
              <span class="text-[#909399]">{{ T.maxContext }}</span>
              <input v-model="manualForm.maxContext" :placeholder="T.manualMaxContextPlaceholder" class="w-full border border-solid border-[#dcdfe6] rounded px-2 py-1" data-testid="manual-model-context" />
              <span class="text-[11px] text-[#909399]">{{ T.maxContextHint }}</span>
              <span v-if="manualNumberErrors.maxContext" class="text-[11px] text-[#f56c6c]" data-testid="manual-model-context-error">{{ T.maxContext }}：{{ t('ai.settings.errors.INVALID_PARAM') }}</span>
            </label>
            <label class="flex flex-col gap-1">
              <span class="text-[#909399]">{{ T.maxOutput }}</span>
              <input v-model="manualForm.maxOutput" :placeholder="T.manualMaxOutputPlaceholder" class="w-full border border-solid border-[#dcdfe6] rounded px-2 py-1" data-testid="manual-model-output" />
              <span class="text-[11px] text-[#909399]">{{ T.maxOutputHint }}</span>
              <span v-if="manualNumberErrors.maxOutput" class="text-[11px] text-[#f56c6c]" data-testid="manual-model-output-error">{{ T.maxOutput }}：{{ t('ai.settings.errors.INVALID_PARAM') }}</span>
            </label>
            <button class="px-2 py-1 rounded bg-[#409eff] text-white" :disabled="!selectedProvider || isBusy('manual')" data-testid="manual-model-submit" @click="addManualModel">
              {{ T.addModel }}
            </button>
          </div>
        </div>
      </section>
    </template>

    <!-- ③ 默认参数 -->
    <section data-testid="defaults-section">
      <h4 class="text-sm font-medium mb-2">{{ T.defaultsTitle }}</h4>
      <p class="text-[11px] text-[#909399] mb-2">{{ T.defaultsHint }}</p>
      <div v-if="defaultsLoading && defaults === null" class="text-sm text-[#909399]" data-testid="ai-settings-defaults-loading">{{ T.loading }}</div>
      <div
        v-if="defaultsError"
        class="text-sm text-[#f56c6c] px-3 py-2 rounded bg-[#fef0f0]"
        data-testid="ai-settings-defaults-error"
      >
        {{ T.loadFailed }}：{{ describeAiConfigError(defaultsError) }}
        <el-button size="small" class="ml-2" data-testid="ai-settings-defaults-retry" @click="refreshDefaults">{{ T.retry }}</el-button>
      </div>
      <template v-if="defaults !== null">
        <div class="grid grid-cols-2 gap-2 text-[12px]">
          <label class="flex items-center gap-2">
            <span class="text-[#909399] w-24 shrink-0">{{ T.defaultValueModel }}</span>
            <select v-model="defaultsForm.target" class="flex-1 border border-solid border-[#dcdfe6] rounded px-2 py-1" data-testid="default-model">
              <option value="">{{ T.defaultValueModelNone }}</option>
              <option v-if="legacyDefaultModelId" :value="`${LEGACY_TARGET_PREFIX}${legacyDefaultModelId}`">
                {{ legacyDefaultModelId }}（{{ T.defaultValueModelUnbound }}）
              </option>
              <option v-if="invalidDefaultTarget" :value="invalidDefaultTarget.key">
                {{ invalidDefaultTarget.modelId }}（{{ invalidDefaultTarget.providerName }}·{{ T.defaultValueModelUnavailable }}）
              </option>
              <option
                v-for="item in allModels"
                :key="modelTargetKey(item.provider.id, item.model.modelId)"
                :value="modelTargetKey(item.provider.id, item.model.modelId)"
              >
                {{ item.model.modelId }}（{{ item.provider.displayName }}）
              </option>
            </select>
          </label>
          <label class="flex items-center gap-2">
            <span class="text-[#909399] w-24 shrink-0">{{ T.temperature }}</span>
            <input v-model="defaultsForm.temperature" class="flex-1 border border-solid border-[#dcdfe6] rounded px-2 py-1" data-testid="default-temperature" />
            <span v-if="defaultsNumberErrors.temperature" class="text-[11px] text-[#f56c6c]" data-testid="default-temperature-error">{{ T.temperature }}：{{ t('ai.settings.errors.INVALID_PARAM') }}</span>
          </label>
          <label class="flex items-center gap-2">
            <span class="text-[#909399] w-24 shrink-0">{{ T.topP }}</span>
            <input v-model="defaultsForm.topP" class="flex-1 border border-solid border-[#dcdfe6] rounded px-2 py-1" data-testid="default-top-p" />
            <span v-if="defaultsNumberErrors.topP" class="text-[11px] text-[#f56c6c]" data-testid="default-top-p-error">{{ T.topP }}：{{ t('ai.settings.errors.INVALID_PARAM') }}</span>
          </label>
          <label class="flex items-center gap-2">
            <span class="text-[#909399] w-24 shrink-0">{{ T.maxTokens }}</span>
            <input v-model="defaultsForm.maxTokens" class="flex-1 border border-solid border-[#dcdfe6] rounded px-2 py-1" data-testid="default-max-tokens" />
            <span v-if="defaultsNumberErrors.maxTokens" class="text-[11px] text-[#f56c6c]" data-testid="default-max-tokens-error">{{ T.maxTokens }}：{{ t('ai.settings.errors.INVALID_PARAM') }}</span>
          </label>
          <label class="flex items-center gap-2">
            <input v-model="defaultsForm.allowUserParams" type="checkbox" data-testid="default-allow-user-params" />
            <span class="text-[#606266]">{{ T.allowUserParams }}</span>
          </label>
        </div>
        <button
          class="mt-2 px-2 py-1 rounded bg-[#409eff] text-white text-[12px] disabled:opacity-50"
          :disabled="isBusy('defaults')"
          data-testid="save-defaults"
          @click="saveDefaults"
        >
          {{ isBusy('defaults') ? T.saving : T.save }}
        </button>
      </template>
    </section>
  </div>
</template>

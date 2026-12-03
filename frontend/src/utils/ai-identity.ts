import { logCaughtError } from '@/utils/log-caught-error'
/**
 * AI 对话域与任务业务请求的**租户/用户身份**（Task 4）。
 *
 * <h2>口径</h2>
 * <ul>
 * <li>身份作用于 AI 对话域与任务业务请求：会话、运行态、浏览器镜像、表单草稿、页签所有权与所有
 *   AI/任务请求头（{@code X-Tenant-Id} / {@code X-User-Id}）。业务数据本身与模型配置不纳入。</li>
 * <li>身份存 {@code sessionStorage}（页签级，与其它页签状态同生命周期），键 {@link AI_IDENTITY_KEY}。</li>
 * <li>一旦选定身份，浏览器存储键一律带 {@code tenantId:userId} 指纹，不同身份**不共享**
 *   镜像、草稿、会话 id 与页签锁；无身份（尚未接入目录）时退回旧的单用户键形，避免
 *   "未接租户"的部署出现空身份请求。</li>
 * <li>会话 id 只由后端发号；本模块只负责把 id 落到**当前身份**的键下，不做任何生成。</li>
 * </ul>
 */

/** 当前页签的 AI 身份。 */
export interface AiIdentity {
  /** 后端 Long 输出十进制字符串；允许旧测试夹具的小 number，运行期统一归一到字符串。 */
  tenantId: string | number
  userId: string | number
}

/** 身份（页签级）：`{"tenantId":1,"userId":2}`。 */
export const AI_IDENTITY_KEY = 'ai-identity'
/** 会话 id 的**基础**键；带身份时追加 `:<tenantId>:<userId>`。 */
export const AI_SESSION_ID_KEY = 'ai-session-id'
/** 会话镜像键前缀；带身份时形如 `ai-mirror:<tenantId>:<userId>:<sessionId>`。 */
export const AI_MIRROR_PREFIX = 'ai-mirror:'
/** 页签会话锁名前缀；带身份时形如 `ai-session:<tenantId>:<userId>:<sessionId>`。 */
export const AI_SESSION_LOCK_PREFIX = 'ai-session-'
/** 表单草稿键前缀；带身份时形如 `cm.ai.form.draft.<tenantId>:<userId>.<toolCallId>`。 */
export const AI_FORM_DRAFT_PREFIX = 'cm.ai.form.draft.'

/** 请求头名（后端 HTTP Filter 读取）。 */
export const TENANT_HEADER = 'X-Tenant-Id'
export const USER_HEADER = 'X-User-Id'

/** 目录里的一行（`GET /api/ai/tenants`；`tenantName` / `userName` 为后端字段，前端统一收窄成 displayName）。 */
export interface TenantUsersEntry {
  tenantId: string | number
  tenantName?: string
  users: Array<{ userId: string | number; displayName: string }>
}

/** 正整数 id（目录/身份字段的统一收窄）：保持十进制字符串，不转 Number。 */
export function normalizePositiveId(value: unknown): string | null {
  if (typeof value === 'number') {
    return Number.isSafeInteger(value) && value > 0 ? String(value) : null
  }
  if (typeof value === 'string' && /^[1-9]\d*$/.test(value)) {
    return value
  }
  return null
}

/** 合法身份（缺字段/非正整数/负数一律不收）。 */
export function normalizeIdentity(raw: unknown): AiIdentity | null {
  if (!raw || typeof raw !== 'object') {
    return null
  }
  const candidate = raw as { tenantId?: unknown; userId?: unknown }
  const tenantId = normalizePositiveId(candidate.tenantId)
  const userId = normalizePositiveId(candidate.userId)
  if (tenantId === null || userId === null) {
    return null
  }
  return { tenantId, userId }
}

/** 身份指纹：键与锁的唯一定位段。 */
export function identityFingerprint(identity: AiIdentity): string {
  return `${String(identity.tenantId)}:${String(identity.userId)}`
}

/** 同一身份（缺省双方为 null 时也算相同：无身份）。 */
export function isSameIdentity(
  left: AiIdentity | null | undefined,
  right: AiIdentity | null | undefined
): boolean {
  if (!left || !right) {
    return !left && !right
  }
  return String(left.tenantId) === String(right.tenantId) && String(left.userId) === String(right.userId)
}

/** 读页签身份（畸形/缺失 ⇒ null）。 */
export function readAiIdentity(): AiIdentity | null {
  try {
    const raw = sessionStorage.getItem(AI_IDENTITY_KEY)
    if (!raw) {
      return null
    }
    return normalizeIdentity(JSON.parse(raw))
  } catch (error) {
      logCaughtError(error, 'utils/ai-identity.ts:85')
    return null
  }
}

/**
 * 运行时身份**单一事实源**（Task 4 返修 C1/I7）。
 *
 * <p>为什么不能每次都从 sessionStorage 现读：复制页签判定会对本页签 `sessionStorage.clear()`
 * （继承现场一律不带），若身份只存在存储里，清空后整个页签会静默退化成"无身份"——请求漏头、
 * 镜像/草稿/锁键形退化。身份是**本页签当前选择**，不是继承了谁的数据：内存缓存是权威，
 * storage 只是刷新恢复的副本。`undefined` = 尚未从存储加载（首次访问时惰性读一次）。
 */
let identityCache: AiIdentity | null | undefined

/** 当前身份（内存权威；首次访问从 storage 惰性加载）。所有键形/请求头都从这里取值。 */
export function currentAiIdentity(): AiIdentity | null {
  if (identityCache === undefined) {
    identityCache = readAiIdentity()
  }
  return identityCache
}

/**
 * 落身份（内存 + storage 同步更新）。storage 写失败只影响刷新恢复，不影响本页签身份。
 * `null` = 清除（回到"未选身份"；正常流程不会在会话中途发生）。
 */
export function writeAiIdentity(identity: AiIdentity | null): void {
  identityCache = identity === null ? null : {
    tenantId: String(identity.tenantId),
    userId: String(identity.userId)
  }
  try {
    if (identity) {
      sessionStorage.setItem(AI_IDENTITY_KEY, JSON.stringify(identity))
    } else {
      sessionStorage.removeItem(AI_IDENTITY_KEY)
    }
  } catch (error) {
      logCaughtError(error, 'utils/ai-identity.ts:120')
    // 忽略：本页签内存态照常生效
  }
}

/** 测试用：丢弃内存缓存，下次访问重新从 storage 读（避免用例间串身份）。 */
export function resetAiIdentityCache(): void {
  identityCache = undefined
}

/** 统一身份请求头；无身份时返回空对象（调用方据此不发"空身份"请求）。 */
export function identityHeaders(identity: AiIdentity | null = currentAiIdentity()): Record<string, string> {
  if (!identity) {
    return {}
  }
  return {
    [TENANT_HEADER]: String(identity.tenantId),
    [USER_HEADER]: String(identity.userId)
  }
}

/** 会话 id 存储键：带身份即在基础键后追加指纹。 */
export function sessionIdStorageKey(identity: AiIdentity | null = currentAiIdentity()): string {
  return identity ? `${AI_SESSION_ID_KEY}:${identityFingerprint(identity)}` : AI_SESSION_ID_KEY
}

/** 会话镜像键：带身份即带指纹（不同身份不得复用镜像）。 */
export function mirrorStorageKey(
  sessionId: string,
  identity: AiIdentity | null = currentAiIdentity()
): string {
  return identity
    ? `${AI_MIRROR_PREFIX}${identityFingerprint(identity)}:${sessionId}`
    : `${AI_MIRROR_PREFIX}${sessionId}`
}

/** 表单草稿前缀：带身份即带指纹（不同身份不得复用草稿）。 */
export function formDraftPrefix(identity: AiIdentity | null = currentAiIdentity()): string {
  return identity
    ? `${AI_FORM_DRAFT_PREFIX}${identityFingerprint(identity)}.`
    : AI_FORM_DRAFT_PREFIX
}

/** 表单草稿键（toolCallId 在身份段之后，孤儿清理按前缀扫描即可）。 */
export function formDraftStorageKey(
  toolCallId: string,
  identity: AiIdentity | null = currentAiIdentity()
): string {
  return `${formDraftPrefix(identity)}${toolCallId}`
}

/** 页签会话锁名：带身份即带指纹（不同身份不得互相探活/接管）。 */
export function sessionLockName(
  sessionId: string,
  identity: AiIdentity | null = currentAiIdentity()
): string {
  return identity
    ? `${AI_SESSION_LOCK_PREFIX}${identityFingerprint(identity)}:${sessionId}`
    : `${AI_SESSION_LOCK_PREFIX}${sessionId}`
}

/**
 * 会话号收窄：唯一合法形态 = 十进制正整数字符串
 * （镜像键、锁名、路径参数都按字符串拼；空/非法一律 ''，调用方不得发送）。
 *
 * <p>数值形态不再接受：会话号来自 `sessionIdText`，JSON number 在消费端可能已被舍入，
 * 不能作为会话身份。
 */
export function normalizeSessionId(raw: unknown): string {
  return typeof raw === 'string' && /^[1-9]\d*$/.test(raw) ? raw : ''
}

/**
 * 不纳入身份域的**精确路径**（不做子路径匹配）：健康探针、静态工具清单、身份目录。
 * 与后端 `TenantIdentityFilter.EXCLUDED_EXACT` 同口径 —— 子路径默认仍受保护，
 * 新增的数据接口（如 `/ai/tools/...`）不会静默逃出身份边界。
 */
const IDENTITY_EXCLUDED_EXACT = ['/ai/health', '/ai/tools', '/ai/tenants']

/** 模型配置命名空间：整棵子树不参与租户隔离（与后端 `CONFIG_SUBTREES` 同口径）。 */
const IDENTITY_CONFIG_SUBTREES = ['/ai/providers', '/ai/models', '/ai/settings']

/**
 * 该 AI 或任务业务端点是否属于身份域（需要身份头）。
 *
 * <p>与后端 `TenantIdentityFilter` 的边界逐条对齐：`/tasks` 子树，以及 `/ai` 根路径及其下除
 * {@link IDENTITY_EXCLUDED_EXACT}（仅精确路径）与 {@link IDENTITY_CONFIG_SUBTREES}（整棵子树）
 * 之外的全部入口都带身份头 —— 包括 `startup-resume` 的读取/扫描，以及 `tools/...` 子路径。
 */
export function isAiConversationPath(url: string): boolean {
  let path = url.startsWith('/api/') ? url.slice(4) : url
  const query = path.indexOf('?')
  if (query >= 0) {
    path = path.slice(0, query)
  }
  // 后端只剥一个结尾斜杠再比对（`/api/ai/tools/` 视同精确路径）。
  if (path.length > 1 && path.endsWith('/')) {
    path = path.slice(0, -1)
  }
  if (path === '/tasks' || path.startsWith('/tasks/')) {
    return true
  }
  if (path !== '/ai' && !path.startsWith('/ai/')) {
    return false
  }
  if (IDENTITY_EXCLUDED_EXACT.includes(path)) {
    return false
  }
  return !IDENTITY_CONFIG_SUBTREES.some(
    (prefix) => path === prefix || path.startsWith(`${prefix}/`)
  )
}

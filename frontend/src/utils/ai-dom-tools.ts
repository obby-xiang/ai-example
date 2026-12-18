/**
 * 界面感知与上传交接的内部能力（AI 可视可操作专项的留存部分）。
 *
 * 职责切分：`ai-regions.ts` 只管「谁被注册 / ref 反查 / epoch」，本模块只管
 * 「内部分支 / 闸门 / 高亮 / 上传交接」。两者都不碰 `stores/workspace.ts`（避让表格专项）。
 *
 * <h2>留存范围</h2>
 * <ul>
 * <li>上传交接的入口高亮（{@link aiHighlight} 的内部受信调用）与文件名回显；</li>
 * <li>上传 picker / 入参闸（{@link validateUploadArgs} / {@link requestFilePicker}）；</li>
 * <li>运行时界面版本（{@link currentUiDomVersion}）与轮次中止。</li>
 * </ul>
 * 模型可见的通用原语（快照 / 点击 / 填写 / 选择 / 滚动 / 高亮）已整体删除。
 *
 * <h2>安全性质（不是增强项）</h2>
 * <ol>
 * <li><b>看得见才可操作</b>：ref 只解析已注册区域内带 `data-ai-ref` 的元素；</li>
 * <li><b>不猜</b>：ref 只做属性逐字比对（不拼选择器），入参不接受任何路径/选择器类键。</li>
 * </ol>
 */
import {isEmpty, isNil, last as lastElement, trim} from 'lodash'
import {useWorkspaceStore} from '@/stores/workspace'
import type {FrontendToolOutcome} from '@/types/tools'
import {translate} from '@/composables/useCopy'
import {logCaughtError} from '@/utils/log-caught-error'
import {takeGraphemePrefix} from './graphemes'
import type {AiRisk} from './ai-regions'
import {
    currentAiEpoch,
    resolveAiRef,
    riskOfElement,
    canUseVerb,
    type AiRegionHit,
    type AiVerb
} from './ai-regions'


// ── 常量（与后端 Guard / 工具描述同源） ────────────────────────────────────────

/** 标签截断长度（高亮/围栏里的 "label"）。 */
export const UI_LABEL_MAX_CHARS = 24
/** `ui_highlight` 的 note 上限（内部上传高亮复用）。 */
export const UI_HIGHLIGHT_NOTE_MAX_CHARS = 60
/** 上传文件名回显上限。 */
export const UI_UPLOAD_NAME_MAX_CHARS = 64

/** 原语结局（无 `ok` 字段：由 makeExecution 单点推导，见文件头）。 */
export interface UiToolOutcome {
    outcome: FrontendToolOutcome
    availability: 'available' | 'degraded' | 'unavailable'
    result: string
    /** 卡面用户摘要；缺省时沿用 result。模型回执始终使用 result。 */
    userTextCode?: string
    userTextArgs?: Record<string, string | number>
    /** 机器码（UI_* 闭集；只在前后端/台账流动，不进用户可见文案）。 */
    code?: string
}

// ── 运行时状态（换轮 / 停止 / 高亮 / 播报） ────────────────────────────────────

let turnToken = 'default'
let aborted = false
let announcement: string | null = null
/**
 * 界面版本（FE-33 层①）：新一轮开始推进一格。
 *
 * <p>同参去重把它并进作用域；换轮后旧现场的"已执行"结论不得复用。
 */
let domVersion = 0

/** 当前界面写入版本（`frontend-tools` 的同参去重把它并进作用域，见 FE-33 层②）。 */
export function currentUiDomVersion(): number {
    return domVersion
}

/** 界面已被改写：推进版本。 */
function markUiMutation(): void {
    domVersion += 1
}

let highlights: Array<{ el: HTMLElement; badge: HTMLElement }> = []
/** 高亮自动收起的计时器（F1：保存句柄，替换/清空高亮时取消旧计时器）。 */
let highlightTimer: ReturnType<typeof setTimeout> | null = null

/** 新一轮开始：token 变化即重置停止位（同一轮内多次调用无副作用）。 */
export function beginUiTurn(token: string): void {
    if (token === turnToken) {
        return
    }
    turnToken = token
    aborted = false
    // 换轮 = 新现场：同参去重作用域随版本推进失效
    markUiMutation()
}

/** 用户点「停止」：后续界面操作一律拒绝（已执行的不回滚）。 */
export function abortUiOperations(): void {
    aborted = true
}

/** 最近一次播报（面板的 aria-live 区据此播报）。 */
export function peekUiAnnouncement(): string | null {
    return announcement
}

/** 清空播报（面板消费后调用）。 */
export function clearUiAnnouncement(): void {
    announcement = null
}

/** 测试/页面卸载复位（不进生产语义：真实路径靠区域逐个注销）。 */
export function resetUiRuntime(): void {
    clearUiHighlights()
    turnToken = 'default'
    aborted = false
    announcement = null
    domVersion += 1
}

// ── 小工具 ────────────────────────────────────────────────────────────────────

function ok(result: string, availability: 'available' | 'degraded' = 'available', code?: string): UiToolOutcome {
    return code === undefined
        ? {outcome: 'ok', availability, result}
        : {outcome: 'ok', availability, result, code}
}

function fail(
    result: string,
    availability: 'available' | 'degraded' | 'unavailable' = 'degraded',
    code?: string,
    outcome: FrontendToolOutcome = 'failed'
): UiToolOutcome {
    return code === undefined
        ? {outcome, availability, result}
        : {outcome, availability, result, code}
}

function asString(value: unknown): string | null {
    return typeof value === 'string' && value !== '' ? value : null
}

function normalizeSpace(text: string): string {
    return trim(text.replace(/\s+/g, ' '))
}

function truncate(text: string, max: number): string {
    const prefix = takeGraphemePrefix(text, max)
    return prefix.omitted ? `${prefix.text}…` : prefix.text
}

function shouldReduceMotion(): boolean {
    const media = typeof window !== 'undefined' ? window.matchMedia : undefined
    if (typeof media !== 'function') {
        return false
    }
    try {
        const matches = media.call(window, '(prefers-reduced-motion: reduce)').matches
        return typeof matches === 'boolean' && matches
    } catch (error) {
        logCaughtError(error, 'utils/ai-dom-tools.ts:281')
        return false
    }
}

interface UiContext {
    pageId: string | null
    step: string | null
    taskId: number | string | null
}

/** 当前工作区上下文（无活动 pinia 时退化为"未知页面"，仅测试/工具脚本会走到）。 */
export function currentUiContext(): UiContext {
    try {
        const snapshot = useWorkspaceStore().snapshot()
        return {pageId: snapshot.pageId ?? null, step: snapshot.step ?? null, taskId: snapshot.taskId ?? null}
    } catch (error) {
        logCaughtError(error, 'utils/ai-dom-tools.ts:297')
        return {pageId: null, step: null, taskId: null}
    }
}

// ── label / role / state 推导 ────────────────────────────────────────────────

/** 徽标里的文字不进 label（高亮徽标由本模块生成，不属于控件文案）。 */
function labelTextOf(el: HTMLElement): string {
    const explicit = el.getAttribute('data-ai-label')
    if (explicit) {
        return truncate(normalizeSpace(explicit), UI_LABEL_MAX_CHARS)
    }
    const aria = el.getAttribute('aria-label')
    if (aria && !isEmpty(trim(aria))) {
        return truncate(normalizeSpace(aria), UI_LABEL_MAX_CHARS)
    }
    const title = el.getAttribute('title')
    if (title && !isEmpty(trim(title))) {
        return truncate(normalizeSpace(title), UI_LABEL_MAX_CHARS)
    }
    const text = childTextExcludingBadges(el)
    return truncate(normalizeSpace(text), UI_LABEL_MAX_CHARS)
}

function childTextExcludingBadges(el: HTMLElement): string {
    let out = ''
    for (const node of Array.from(el.childNodes)) {
        if (node.nodeType === Node.TEXT_NODE) {
            out += node.textContent ?? ''
            continue
        }
        if (node.nodeType !== Node.ELEMENT_NODE) {
            continue
        }
        const element = node as HTMLElement
        if (element.hasAttribute('data-ai-highlight-badge')) {
            continue
        }
        out += element.textContent ?? ''
    }
    return out
}

/** 跨 open shadow root 取父元素（closed root 不可达，与区域遍历同口径）。 */
function parentAcrossShadow(node: HTMLElement): HTMLElement | null {
    const parent = node.parentElement
    if (parent) {
        return parent
    }
    const root = node.getRootNode?.()
    if (root && root.nodeType === 11) {
        const host = (root as ShadowRoot).host
        if (host && host.nodeType === 1) {
            return host as HTMLElement
        }
    }
    return null
}

function isWithinRegion(el: HTMLElement, root: HTMLElement): boolean {
    let node: HTMLElement | null = el
    while (node) {
        if (node === root) {
            return true
        }
        node = parentAcrossShadow(node)
    }
    return false
}

// ── 围栏 ─────────────────────────────────────────────────────────────────────

interface FenceResult {
    ok: true
    hit: AiRegionHit
    label: string
    risk: AiRisk
}

type FenceFailure = { ok: false; outcome: UiToolOutcome }

function staleTargetOutcome(verb: AiVerb, ref: string): UiToolOutcome {
    return fail(
        `${verb} 未执行：目标元素已被替换或不再属于当前注册区域，旧元素不会执行。ref=${ref}`,
        'degraded',
        undefined,
        'rejected'
    )
}

/**
 * 闸序：停止 → 区域闸 → 上下文闸 → 元素闸（epoch / detached / deny / verbs）。
 *
 * `trusted` 供上传交接的内部高亮使用：落点来自已注册区域，停止位不拦内部受信高亮。
 */
function checkFences(
    args: Record<string, unknown>,
    verb: AiVerb,
    trusted = false
): FenceResult | FenceFailure {
    // ① 停止：内部受信高亮（上传入口）不拦 —— 新一轮只带上传时也必须能把用户送到入口；
    // 非受信调用仍按停止位拒绝。
    if (aborted && !trusted) {
        return {ok: false, outcome: fail('本轮已停止，后续界面操作一律不执行（已执行的不回滚）。')}
    }
    const ref = asString(args.ref)
    if (!ref) {
        return {ok: false, outcome: fail(`参数不合法，${verb} 未执行：缺少 ref。`, 'unavailable')}
    }
    // ② 区域围栏
    const hit = resolveAiRef(ref)
    if (!hit) {
        return {
            ok: false,
            outcome: fail(`该 ref 不在当前页面（可能已切页或刷新）。ref=${ref}`)
        }
    }
    // ③ 路由与挂载围栏：路由不明或区域根已卸载时，旧 ref 一律不得执行。
    const ctx = currentUiContext()
    if (!ctx.pageId || hit.region.page !== ctx.pageId) {
        return {
            ok: false,
            outcome: fail(`当前页面为「${ctx.pageId ?? '未知'}」，该控件属于「${hit.region.page}」。`
                + `请先导航到「${hit.region.page}」再操作（ref=${ref}）。`)
        }
    }
    if (hit.region.allowSteps && !isEmpty(hit.region.allowSteps)
        && (!ctx.step || !hit.region.allowSteps.includes(ctx.step))) {
        return {
            ok: false,
            outcome: fail(`当前步骤为「${ctx.step ?? '未进入步骤'}」，该控件只在步骤 ${hit.region.allowSteps.join('/')} 可用。`)
        }
    }
    if (hit.region.needsTask && ctx.taskId === null) {
        return {ok: false, outcome: fail('当前没有进行中的任务，该控件需要绑定任务后使用。')}
    }
    if (typeof hit.region.root.isConnected !== 'boolean' || !hit.region.root.isConnected
        || (typeof document !== 'undefined' && hit.region.root.ownerDocument !== document)) {
        return {ok: false, outcome: fail(`控件所在区域已卸载，${verb} 未执行。ref=${ref}`)}
    }
    // ④ UI 代次与元素围栏（epoch / live ref / detached / deny / verbs）
    const epoch = asString(args.epoch)
    if (!epoch) {
        return {ok: false, outcome: fail('缺少 epoch 参数：该 ref 可能已过期。')}
    }
    if (epoch !== currentAiEpoch()) {
        return {
            ok: false,
            outcome: fail(`界面已变化（epoch 不匹配：当前 ${currentAiEpoch()}，调用时 ${epoch}），请核对后再操作。`)
        }
    }
    if (typeof hit.el.isConnected !== 'boolean' || !hit.el.isConnected) {
        return {ok: false, outcome: fail(`元素已不在页面上（可能已被卸载）。ref=${ref}`)}
    }
    if (hit.el.getAttribute('data-ai-ref') !== ref || !isWithinRegion(hit.el, hit.region.root)) {
        return {ok: false, outcome: staleTargetOutcome(verb, ref)}
    }
    if (hit.el.hasAttribute('data-ai-deny')) {
        return {ok: false, outcome: fail(`该元素声明了 data-ai-deny（禁止 AI 操作），本次未执行。ref=${ref}`)}
    }
    if (!canUseVerb(hit.el, hit.region, verb)) {
        return {ok: false, outcome: fail(`该元素不允许「${verb}」动词（data-ai-verbs 收紧了允许集）。ref=${ref}`)}
    }
    return {ok: true, hit, label: labelTextOf(hit.el), risk: riskOfElement(hit.el, hit.region)}
}

/**
 * `ui_highlight` 的内部留存：描边 + 图标 + 文案三重冗余（WCAG 1.4.1），并播报给读屏。
 *
 * `trusted=true` 只供上传交接的内部高亮使用（落点来自已注册区域）。
 */
export function aiHighlight(args: Record<string, unknown> = {}, trusted = false): UiToolOutcome {
    const note = asString(args.note)
    if (note && note.length > UI_HIGHLIGHT_NOTE_MAX_CHARS) {
        return fail(`参数不合法，高亮未执行：note 超过 ${UI_HIGHLIGHT_NOTE_MAX_CHARS} 字符。`, 'unavailable')
    }
    const fenced = checkFences(args, 'highlight', trusted)
    if (!fenced.ok) {
        return fenced.outcome
    }
    const {hit, label} = fenced
    highlightElement(hit.el, label, note ?? undefined)
    return {
        ...ok(`已高亮「${label}」，请用户在左侧工作区查看。`),
        userTextCode: 'UI_HIGHLIGHTED',
        userTextArgs: {target: label}
    }
}

// ── 高亮（三重冗余） ─────────────────────────────────────────────────────────

const HIGHLIGHT_CLASSES = ['ring-2', 'ring-offset-1', 'ring-[#2563eb]']

function highlightElement(el: HTMLElement, label: string, note?: string): void {
    clearUiHighlights()
    const reduce = shouldReduceMotion()
    for (const name of HIGHLIGHT_CLASSES) {
        el.classList.add(name)
    }
    if (!reduce) {
        el.classList.add('transition-shadow')
    }
    el.setAttribute('data-ai-highlighted', 'true')
    if (typeof el.scrollIntoView === 'function') {
        el.scrollIntoView({block: 'nearest', behavior: reduce ? 'auto' : 'smooth'})
    }
    const badge = document.createElement('span')
    badge.setAttribute('data-ai-highlight-badge', '')
    badge.className = 'inline-flex items-center gap-1 ml-1 px-1.5 py-0.5 rounded-[4px] '
        + 'bg-[#eff6ff] text-[#2563eb] text-[11px] leading-[1.4] align-middle'
    const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg')
    svg.setAttribute('viewBox', '0 0 16 16')
    svg.setAttribute('width', '12')
    svg.setAttribute('height', '12')
    svg.setAttribute('aria-hidden', 'true')
    svg.setAttribute('fill', 'currentColor')
    const path = document.createElementNS('http://www.w3.org/2000/svg', 'path')
    // AI 提示图标（四角星）：纯几何，不含 emoji
    path.setAttribute('d', 'M8 1l1.6 4.1L14 7l-4.4 1.9L8 13 6.4 8.9 2 7l4.4-1.9z')
    svg.appendChild(path)
    badge.appendChild(svg)
    const text = translate('ai.panel.highlightBadge', {
        text: note ? truncate(note, UI_HIGHLIGHT_NOTE_MAX_CHARS) : label
    })
    badge.appendChild(document.createTextNode(text))
    const host = el.parentElement ?? el
    host.appendChild(badge)
    highlights.push({el, badge})
    // 播报只存动作文本，前缀由面板用 `ai.panel.uiOperating` 统一组句（F12：避免双前缀）
    announcement = note ?? label
    highlightTimer = setTimeout(() => {
        clearUiHighlights()
    }, 2500)
}

/** 撤掉全部高亮（含徽标），供页面卸载与用例复位。 */
export function clearUiHighlights(): void {
    if (highlightTimer !== null) {
        clearTimeout(highlightTimer)
        highlightTimer = null
    }
    for (const {el, badge} of highlights) {
        for (const name of [...HIGHLIGHT_CLASSES, 'transition-shadow']) {
            el.classList.remove(name)
        }
        el.removeAttribute('data-ai-highlighted')
        badge.remove()
    }
    highlights = []
}

// ── 上传交接（唯一「等人」工具） ──────────────────────────────────────────────

/** `ui_request_upload` 入参闸：**永不接受**路径/选择器类键。 */
const FORBIDDEN_UPLOAD_KEYS = ['path', 'filePath', 'filename', 'file', 'dir', 'directory', 'selector', 'xpath', 'html', 'css']

export interface UploadArgs {
    ref: string | null
    accept: string[] | null
}

export function validateUploadArgs(
    args: Record<string, unknown> = {}
): { ok: true; value: UploadArgs } | { ok: false; outcome: UiToolOutcome } {
    for (const key of FORBIDDEN_UPLOAD_KEYS) {
        if (Object.prototype.hasOwnProperty.call(args, key)) {
            return {
                ok: false,
                outcome: fail(`参数不合法，上传交接未执行：不接受「${key}」参数（本工具永不经手文件路径，`
                    + '文件只能由用户在浏览器手势里选择）。', 'unavailable')
            }
        }
    }
    const ref = asString(args.ref)
    let accept: string[] | null = null
    if (!isNil(args.accept)) {
        if (!Array.isArray(args.accept)) {
            return {
                ok: false,
                outcome: fail('参数不合法，上传交接未执行：accept 必须是扩展名数组（只能收窄页面允许的 .xlsx/.zip）。', 'unavailable')
            }
        }
        const normalized = args.accept
            .map((item) => String(item).replace(/^\./, '').toLowerCase())
            .filter((item) => item !== '')
        const illegal = normalized.filter((item) => item !== 'xlsx' && item !== 'zip')
        if (!isEmpty(illegal)) {
            return {
                ok: false,
                outcome: fail(`参数不合法，上传交接未执行：accept 只能收窄到 xlsx / zip（收到 ${illegal.join('、')}）。`, 'unavailable')
            }
        }
        accept = normalized
    }
    return {ok: true, value: {ref, accept}}
}

/**
 * 唤起系统文件选择器（**必须在用户手势的同步调用栈里**被调用）。
 *
 * 返回 null ⇒ 浏览器不支持（Safari/Firefox/旧 Chromium）；返回 Promise<File[]> ⇒ 用户取消会 reject
 * 一个 `AbortError`。**注意**：本函数体内不得出现任何 `await`（首个 await 会丢掉手势上下文）。
 */
export function requestFilePicker(accept: readonly string[] | null): Promise<File[]> | null {
    if (typeof window === 'undefined') {
        return null
    }
    const picker = (window as unknown as {
        showOpenFilePicker?: (options?: unknown) => Promise<Array<{ getFile: () => Promise<File> }>>
    }).showOpenFilePicker
    if (typeof picker !== 'function') {
        return null
    }
    const extensions = (accept && !isEmpty(accept) ? accept : ['xlsx', 'zip']).map((ext) => `.${ext}`)
    const options = {
        multiple: false,
        types: [{description: '配置数据文件', accept: {'application/octet-stream': extensions}}],
        excludeAcceptAllOption: false
    }
    // 同步调用：手势上下文只在这一帧内有效
    return picker.call(window, options).then(async (handles) => {
        const files: File[] = []
        for (const handle of handles) {
            files.push(await handle.getFile())
        }
        return files
    })
}

/** 上传文件名的回显口径：只回 basename、≤64 字符（超长保留扩展名）、永不含盘符/路径分隔。 */
export function uploadFileNameOf(file: File): string {
    const raw = typeof file.name === 'string' ? file.name : ''
    const base = lastElement(raw.split(/[\\/]/)) ?? ''
    if (base.length <= UI_UPLOAD_NAME_MAX_CHARS) {
        return base
    }
    const dot = base.lastIndexOf('.')
    const ext = dot > 0 ? base.slice(dot) : ''
    const keep = Math.max(1, UI_UPLOAD_NAME_MAX_CHARS - ext.length - 1)
    return `${takeGraphemePrefix(base, keep).text}…${ext}`
}

/** 浏览器是否支持 `showOpenFilePicker`（供 store 提前分流 available/degraded）。 */
export function canUseFilePicker(): boolean {
    return typeof window !== 'undefined'
        && typeof (window as unknown as { showOpenFilePicker?: unknown }).showOpenFilePicker === 'function'
}

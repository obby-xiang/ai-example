/**
 * SpreadJS 17.1.5 原生 SearchCondition 匹配/通配符语义实现。
 *
 * <p>语义对照自真实宿主 `SearchCondition.searchFlags`（ignoreCase=1、exactMatch=2、
 * useWildCards=4）：通配符 `*`/`?`、`~` 转义、整格锚定与大小写规则与原生一致；
 * find 与 replace 共用同一实现，不再使用自定义 `wildcardRegex` 与另一套替换正则。
 */
import { logCaughtError } from '@/utils/log-caught-error'

export interface SpreadSearchOptions {
    matchCase: boolean
    wholeCell: boolean
    useWildcard: boolean
}

const REGEX_SPECIAL = new Set(['.', '+', '$', '^', '[', ']', '(', ')', '{', '}', '|', '/', '\\'])

/** 对应原生 regexhelper.jJ(pattern, false, exact)：把通配符模式翻译为正则片段。 */
function wildcardSource(pattern: string, exact: boolean): string | null {
    if (!/[~?*]+/.test(pattern)) {
        return null
    }
    const chars = pattern.split('')
    const out: string[] = []
    for (let index = 0; index < chars.length; index += 1) {
        let ch = chars[index]
        if (ch === '~' && index < chars.length - 1) {
            index += 1
            ch = chars[index]
            if (ch === '*' || ch === '?') {
                out.push('\\')
            }
            out.push(ch)
        } else if (ch === '?') {
            out.push('.')
        } else if (ch === '*') {
            out.push('[\\s\\S]')
            out.push(exact ? '+' : '*')
        } else {
            if (REGEX_SPECIAL.has(ch)) {
                out.push('\\')
            }
            out.push(ch)
        }
    }
    return out.join('')
}

function literalRegexSource(value: string): string {
    return value.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
}

function compile(source: string, ignoreCase: boolean): RegExp | null {
    try {
        return new RegExp(source, ignoreCase ? 'i' : '')
    } catch (error) {
        logCaughtError(error, 'utils/excel-search.ts:compile')
        return null
    }
}

/** 与真实 SpreadJS Worksheet.search 的文本匹配语义一致。 */
export function spreadSearchMatch(value: string, searchString: string, options: SpreadSearchOptions): boolean {
    if (!value || !searchString) {
        return false
    }
    if (options.useWildcard) {
        const translated = wildcardSource(searchString, options.wholeCell)
        const raw = translated === null
            ? searchString
            : options.wholeCell ? `^${translated}$` : translated
        const regex = compile(raw, !options.matchCase)
        return regex !== null && regex.test(value)
    }
    if (options.wholeCell) {
        return options.matchCase ? value === searchString : value.toLowerCase() === searchString.toLowerCase()
    }
    return options.matchCase
        ? value.includes(searchString)
        : value.toLowerCase().includes(searchString.toLowerCase())
}

/** 与 find 共用同一匹配/通配符语义的替换（全局替换；整格命中时替换整格）。 */
export function replaceSpreadValue(
    value: string,
    searchString: string,
    replacement: string,
    options: SpreadSearchOptions
): string {
    if (!value || !searchString) {
        return value
    }
    if (options.wholeCell) {
        return spreadSearchMatch(value, searchString, options) ? replacement : value
    }
    const translated = options.useWildcard ? wildcardSource(searchString, false) : null
    const source = options.useWildcard
        ? (translated === null ? searchString : translated)
        : literalRegexSource(searchString)
    let regex: RegExp | null
    try {
        regex = new RegExp(source, options.matchCase ? 'g' : 'gi')
    } catch (error) {
        logCaughtError(error, 'utils/excel-search.ts:replaceSpreadValue')
        regex = null
    }
    return regex === null ? value : value.replace(regex, () => replacement)
}

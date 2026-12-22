import { describe, expect, it } from 'vitest'
import { replaceSpreadValue, spreadSearchMatch } from '@/utils/excel-search'

describe('SpreadJS 原生 SearchCondition 语义匹配（无自定义 wildcardRegex）', () => {
    it('普通文本：包含/整格/大小写', () => {
        expect(spreadSearchMatch('Alpha-1', 'alpha', {matchCase: false, wholeCell: false, useWildcard: false})).toBe(true)
        expect(spreadSearchMatch('Alpha-1', 'alpha', {matchCase: true, wholeCell: false, useWildcard: false})).toBe(false)
        expect(spreadSearchMatch('Alpha-1', 'Alpha-1', {matchCase: true, wholeCell: true, useWildcard: false})).toBe(true)
        expect(spreadSearchMatch('Alpha-1', 'Alpha', {matchCase: true, wholeCell: true, useWildcard: false})).toBe(false)
        expect(spreadSearchMatch('', '', {matchCase: false, wholeCell: false, useWildcard: false})).toBe(false)
    })

    it('通配符 * 与 ?：部分匹配非整格、整格匹配锚定', () => {
        const options = {matchCase: false, wholeCell: false, useWildcard: true}
        expect(spreadSearchMatch('abc', 'a*c', options)).toBe(true)
        expect(spreadSearchMatch('axxc', 'a*c', options)).toBe(true)
        expect(spreadSearchMatch('ac', 'a*c', options)).toBe(true)
        expect(spreadSearchMatch('a?c', 'a?c', options)).toBe(true)
        expect(spreadSearchMatch('ac', 'a?c', options)).toBe(false)
        expect(spreadSearchMatch('xabc', 'b', options)).toBe(true)
        expect(spreadSearchMatch('xabc', 'a*c', {matchCase: false, wholeCell: true, useWildcard: true})).toBe(false)
        expect(spreadSearchMatch('abc', 'a*c', {matchCase: false, wholeCell: true, useWildcard: true})).toBe(true)
        expect(spreadSearchMatch('abc', 'a*c', {matchCase: false, wholeCell: true, useWildcard: true})).toBe(true)
        expect(spreadSearchMatch('', '*', {matchCase: false, wholeCell: true, useWildcard: true})).toBe(false)
        expect(spreadSearchMatch('abc', '*', {matchCase: false, wholeCell: true, useWildcard: true})).toBe(true)
    })

    it('~ 转义 * 与 ?；普通非通配符模式按字面量匹配', () => {
        const wildcardOptions = {matchCase: true, wholeCell: false, useWildcard: true}
        expect(spreadSearchMatch('a*b', 'a~*b', wildcardOptions)).toBe(true)
        expect(spreadSearchMatch('a?b', 'a~?b', wildcardOptions)).toBe(true)
        expect(spreadSearchMatch('axb', 'a~*b', wildcardOptions)).toBe(false)
        const plain = {matchCase: true, wholeCell: false, useWildcard: false}
        expect(spreadSearchMatch('a.b', 'a.b', plain)).toBe(true)
        expect(spreadSearchMatch('axb', 'a.b', plain)).toBe(false)
        expect(spreadSearchMatch('a/b', 'a/b', plain)).toBe(true)
        expect(spreadSearchMatch('a+b', 'a+b', plain)).toBe(true)
        expect(spreadSearchMatch('a[b', 'a[b', plain)).toBe(true)
        expect(spreadSearchMatch('a\\b', 'a\\b', plain)).toBe(true)
    })

    it('大小写与通配符组合', () => {
        expect(spreadSearchMatch('ABC', 'a*c', {matchCase: false, wholeCell: false, useWildcard: true})).toBe(true)
        expect(spreadSearchMatch('ABC', 'a*c', {matchCase: true, wholeCell: false, useWildcard: true})).toBe(false)
    })
})

describe('replace 与 find 共用同一匹配语义', () => {
    it('普通文本部分替换全部出现、大小写、整格与空替换', () => {
        expect(replaceSpreadValue('foo foo', 'o', '0', {matchCase: true, wholeCell: false, useWildcard: false})).toBe('f00 f00')
        expect(replaceSpreadValue('Foo foo', 'foo', 'bar', {matchCase: false, wholeCell: false, useWildcard: false})).toBe('bar bar')
        expect(replaceSpreadValue('Foo foo', 'foo', 'bar', {matchCase: true, wholeCell: false, useWildcard: false})).toBe('Foo bar')
        expect(replaceSpreadValue('Alpha', 'Alpha', '', {matchCase: true, wholeCell: false, useWildcard: false})).toBe('')
        expect(replaceSpreadValue('Alpha-1', 'Alpha', 'Beta', {matchCase: true, wholeCell: true, useWildcard: false})).toBe('Alpha-1')
        expect(replaceSpreadValue('Alpha', 'Alpha', 'Beta', {matchCase: true, wholeCell: true, useWildcard: false})).toBe('Beta')
    })

    it('通配符替换遵循同一语义（*、?、~ 转义、整格、大小写）', () => {
        expect(replaceSpreadValue('abc abc', 'a*c', 'X', {matchCase: true, wholeCell: false, useWildcard: true})).toBe('X')
        expect(replaceSpreadValue('a1c a22c', 'a?c', 'X', {matchCase: true, wholeCell: false, useWildcard: true})).toBe('X a22c')
        expect(replaceSpreadValue('a1c a2c', 'a?c', 'X', {matchCase: true, wholeCell: false, useWildcard: true})).toBe('X X')
        expect(replaceSpreadValue('a*b*c', 'a~*b', 'X', {matchCase: true, wholeCell: false, useWildcard: true})).toBe('X*c')
        expect(replaceSpreadValue('ABC', 'a*c', 'x', {matchCase: false, wholeCell: true, useWildcard: true})).toBe('x')
        expect(replaceSpreadValue('XABC', 'a*c', 'x', {matchCase: false, wholeCell: true, useWildcard: true})).toBe('XABC')
        expect(replaceSpreadValue('price $1', '1', '$2', {matchCase: true, wholeCell: false, useWildcard: false})).toBe('price $$2')
    })
})

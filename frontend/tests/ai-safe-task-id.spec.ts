import {describe, expect, it} from 'vitest'
import {toTaskIdText} from '@/utils/task-id'

describe('toTaskIdText', () => {
  it('keeps large decimal ids as strings without Number conversion', () => {
    expect(toTaskIdText('9007199254740993')).toBe('9007199254740993')
    expect(toTaskIdText(9007199254740992)).toBeNull()
    expect(toTaskIdText('42')).toBe('42')
    expect(toTaskIdText(42)).toBe('42')
    expect(toTaskIdText('0')).toBeNull()
    expect(toTaskIdText('01')).toBeNull()
  })
})

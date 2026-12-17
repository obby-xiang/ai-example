import { describe, expect, it } from 'vitest'
import { uploadFileNameOf } from '@/utils/ai-dom-tools'

const FAMILY = '👨‍👩‍👧‍👦'

describe('grapheme-safe DOM text', () => {
  it('truncates upload filenames without cutting the family sequence', () => {
    const name = `${'a'.repeat(57)}${FAMILY}.xlsx`

    const result = uploadFileNameOf(new File(['x'], name))

    expect(result).toBe(`${'a'.repeat(57)}….xlsx`)
    expect(result.length).toBeLessThanOrEqual(64)
  })
})

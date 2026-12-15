import type { Field, RowFilter } from '../data'
import type { Spec } from '../metrics'
import { describe, filterError } from './filter'

export function predicateKeys(s: Spec): string[] {
  const keys = new Set(s.filter ? [s.filter] : [])
  for (const block of s.conditions?.blocks ?? [])
    for (const group of block.groups)
      for (const term of group.terms) keys.add(term.key)
  return [...keys]
}
export function predicateText(s: Spec, fields: Field[] = []) {
  if (s.conditions) {
    const blocks = s.conditions.blocks.map(block => describe(block,fields))
    return blocks.length > 1 ? blocks.map(label => '［' + label + '］').join(s.conditions.mode === 'ALL' ? ' 且 ' : ' 或 ') : blocks[0]
  }
  if (!s.filter) return ''
  const label = fields.find(f => f.key === s.filter)?.name ?? s.filter
  const kind: Record<string, string> = { PAY: '收款', REFUND: '退款' }
  return label + ' = ' + (s.filter === 'kind' ? kind[s.equalsValue ?? ''] ?? s.equalsValue : s.equalsValue)
}
export function counts(blocks: RowFilter[]) {
  const terms = blocks.flatMap(block => block.groups.flatMap(group => group.terms))
  return { terms: terms.length, values: terms.reduce((n,t) => n + t.values.length,0) }
}
export function problem(s: Spec | undefined, fields: Field[]) {
  if (!s?.conditions) return ''
  const blocks = s.conditions.blocks
  const used = counts(blocks)
  if (used.terms > 24 || used.values > 96) return '每个指标最多 24 个条件、96 个常量。请减少条件或缩短列表。'
  for (const [i,block] of blocks.entries()) {
    const error = filterError(block,fields,true)
    if (error) return '条件块 '+(i+1)+' · '+error
  }
  return ''
}

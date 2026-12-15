import type { Asset, Dataset, Definition, Field, Policy } from '../data'
import type { Release } from '../metrics'

export function family(type: string) {
  const t = type.toUpperCase()
  if (['VARCHAR','CHARACTER VARYING','TEXT','NVARCHAR','STRING','VARCHAR2'].includes(t)) return 'text'
  if (['NUMERIC','DECIMAL','INT','INTEGER','INT2','INT4','INT8','BIGINT','TINYINT','SMALLINT',
    'INT16','INT32','INT64','UINT8','UINT16','UINT32','UINT64'].includes(t)) return 'number'
  return t === 'DATE' ? 'date' : ''
}

export interface ColumnStats {
  field: Field
  missing: number
  distinctValues: number
  low: string | null
  high: string | null
}

export interface Profile {
  rows: number
  version: number
  checkedAt: string
  limit: number
  columns: ColumnStats[]
}

export function fieldChanges(old: Definition | undefined, next: Definition) {
  const changes: string[] = []
  if (!old) return [`首次发布，共 ${next.fields.length} 个字段`]
  if (JSON.stringify(old.preparation??null)!==JSON.stringify(next.preparation??null)) changes.push('调整数据准备规则')
  const replaced = old.source !== next.source || old.view !== next.view
  const by = replaced ? 'name' : 'key'
  if (replaced) changes.push(old.view===next.view?'更换主连接':'更换来源视图')
  if (JSON.stringify(old.join?.more ?? []) !== JSON.stringify(next.join?.more ?? []) || old.join?.source !== next.join?.source || JSON.stringify(old.join?.extra) !== JSON.stringify(next.join?.extra) || old.join?.view !== next.join?.view || old.join?.kind !== next.join?.kind
    || old.join?.leftKey !== next.join?.leftKey || old.join?.rightKey !== next.join?.rightKey) changes.push('调整视图关联')
  if (old.name !== next.name) changes.push(`${old.name} → ${next.name}`)
  if ((old.grain ?? '') !== (next.grain ?? '')) changes.push('调整每行代表的数据')
  for (const field of old.fields) {
    const fresh = next.fields.find((f) => f[by] === field[by])
    if (!fresh) changes.push(`移除字段 · ${field.name}`)
    else {
      if (fresh.key !== field.key) changes.push(`${field.name} · 来源列 ${field.key} → ${fresh.key}`)
      if (fresh.name !== field.name) changes.push(`${field.name} → ${fresh.name}`)
      if (fresh.type !== field.type) changes.push(`${field.name} · 类型发生变化`)
      if (fresh.role !== field.role) changes.push(`${field.name} · 角色发生变化`)
      if ((fresh.description ?? '') !== (field.description ?? '')) changes.push(`${field.name} · 说明有更新`)
      if (old.relatedFields?.[field.key] !== next.relatedFields?.[fresh.key]) changes.push(`${field.name} · 来源字段变化`)
    }
  }
  for (const fresh of next.fields) {
    if (!old.fields.some((f) => f[by] === fresh[by])) changes.push(`新增字段 · ${fresh.name}`)
  }
  if (old.fields.length===next.fields.length && old.fields.every(f=>next.fields.some(n=>n[by]===f[by])) && old.fields.some((f, i) => f[by] !== next.fields[i]?.[by])) changes.push('调整字段顺序')
  return changes
}

export function impact(asset: Asset<Dataset>, releases: Release[], policies: Asset<Policy>[]) {
  const version = asset.body.version
  return {
    metrics: releases.filter((r) => r.spec.dataset === asset.id && r.spec.version === version),
    policies: policies.filter((p) => p.body.enabled
      && (p.body.datasets.includes(asset.id + '@' + version) || p.body.modelFields?.[asset.id + '@' + version])),
  }
}

export function hasChanges(asset: Asset<Dataset>) {
  const { draft, published } = asset.body
  return !!draft && fieldChanges(published, draft).length > 0
}

export function completeness(rows: number, missing: number) {
  return rows ? ((1 - missing / rows) * 100).toFixed(2).replace(/\.00$/, '') + '%' : '—'
}

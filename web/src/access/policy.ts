import type { Asset, Directory, Policy, Version } from '../data'

export type PolicyDirectory = Pick<Directory, 'limits' | 'policies'>
export type Key = keyof PolicyDirectory['limits']
export const columns: Record<Key,string> = {
  regions: '区域', channels: '渠道', dimensions: '周报分组与筛选', metrics: '周报指标',
}
const names: Record<string,string> = {
  NET:'净销售额', PAID:'实收金额', REFUND:'退款金额', REGION:'区域', CHANNEL:'渠道',
}
export const label = (key:string, value:string) =>
  ['dimensions','metrics'].includes(key) ? names[value] ?? value : value
export const title = (item: Pick<Policy,'subject'|'member'>) =>
  (item.subject === 'USER' ? '用户' : '主组织')+' · '+item.member
export const modelCount = (item:Policy) =>
  item.datasets.length + Object.values(item.modelFields ?? {}).filter(x => x.length).length

export interface Ticket { id:string; owner:number; revision:number }
export interface Delta {
  category: string; ref: string | null; label: string
  added: string[]; removed: string[]; kept: number
}
export interface Difference { wasEnabled:boolean|null; enabled:boolean; changes:Delta[] }
export interface Snapshot {
  revision:number; actor:number; at:string; difference:Difference|null
}
export interface MetricHint {key:string; metric:string; ref:string; model:string}
export interface Summary {
  id:string; revision:number; proof:string; difference:Difference
  impact:{available:boolean; added:MetricHint[]; removed:MetricHint[]; kept:number}
}

export function editor(asset?:Asset<Policy>, ticket?:Ticket):Policy {
  const body = asset ? JSON.parse(JSON.stringify(asset.body)) as Policy : {
    subject:'USER' as const, member:ticket?.owner ?? 0, enabled:true,
    regions:[], channels:[], dimensions:[], metrics:[], datasets:[], modelFields:{},
  }
  body.modelFields ??= {}
  if (ticket) body.enabled = true
  return body
}

// 失效的字段必须在提交前显示给操作者，服务端再按当时可用版本复核。
export function reconcile(body:Policy, versions:Version[]) {
  const active = new Map(versions.map(v=>[v.ref,v]))
  const removed:string[] = []
  body.datasets = body.datasets.filter(ref => {
    if (active.get(ref)?.legacy) return true
    removed.push(ref)
    return false
  })
  for (const [ref,keys] of Object.entries(body.modelFields)) {
    const version = active.get(ref)
    const visible = new Set(version?.legacy ? [] : version?.fields.map(f=>f.key) ?? [])
    body.modelFields[ref] = keys.filter(key=>{
      if (visible.has(key)) return true
      removed.push(ref+' · '+key)
      return false
    })
  }
  return removed
}

export function normalized(body:Policy):Policy {
  if (!body.enabled)
    return {...body,regions:[],channels:[],dimensions:[],metrics:[],datasets:[],modelFields:{}}
  return {...body,modelFields:Object.fromEntries(Object.entries(body.modelFields).filter(([,v])=>v.length))}
}

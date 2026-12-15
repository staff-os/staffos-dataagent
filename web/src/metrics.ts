import type { Asset, FilterMode, RowFilter } from './data'
export const ops = {
  SUM:'求和', COUNT:'非空计数', DISTINCT:'去重计数', MAX:'最大值', MIN:'最小值', AVG:'平均值',
  ADD:'相加', SUBTRACT:'相减', MULTIPLY:'相乘', DIVIDE:'相除', PERCENT:'百分比',
}
export type Op = keyof typeof ops
export interface MetricConditions { mode: FilterMode; blocks: RowFilter[] }
export interface Spec {
  conditions?: MetricConditions
  name:string; aliases:string[]; meaning:string; unit:string; dataset:string; version:number
  op:Op; field:string|null; filter:string|null; equalsValue:string|null; left:string|null; right:string|null
}
export interface Release { code:string; version:number; spec:Spec; author:number; reviewer:number; evidence:string }
export interface Draft { draft:Spec; author:number; pending:boolean; active?:Release; note:string }
export interface VersionImpact {
  key:string; revision:number; dependentVersions:number; studies:number; boards:number; subscriptions:number; guides:number
}
export interface Isolation {
  reviewer:number; at:string; reason:string; impact:VersionImpact
}
export interface Library {
  retained:Release[]; isolated:Record<string,Isolation>; unavailable:string[]
  trial:boolean; current:Release[]; drafts:Asset<Draft>[]; history:Release[]; edit:boolean; review:boolean; explore:boolean; end:string
}
export interface Query {
  metric:string; groups:string[]; filters:Record<string,string>; time:string|null; start:string|null; end:string|null; compare:string
}
export interface Item {
  labels:(string|null)[]; value:number|null; prior:number|null; change:number|null; growth:number|null; share:number|null; rank:number|null
}
export interface MetricPolicy {
  additive:boolean; rowRatio:boolean; aggregation:string; missing:string
}
export interface Assessment {
  policy:MetricPolicy; grain?:string; nodes:number; equivalent:{key:string;name:string;unit:string}[]
  conflicts:string[]; pinned:string[]; issues:string[]
}
export interface Result {
  policy?:MetricPolicy; query:Query; metric:Release; dataset:string; batch:string|null; total:Item; rows:Item[]; prior?:{start:string;end:string}
}
export const key = (r:Release) => r.code+'@'+r.version
// 默认使用现行口径。编辑已有作品时同时保留它实际引用的已授权旧版。
export function executable(library?:Library|null,pins?:string[]) {
  if(!library)return []
  const retained=library.retained??[]
  return [...library.current,...(pins?retained.filter(r=>pins.includes(key(r))):retained)]
}
export const fmt = (v:number|null, unit='') => v == null ? '—' : v.toLocaleString('zh-CN',{ maximumFractionDigits:6 }) + unit
export function shift(day:string, count:number) {
  const d = new Date(day)
  d.setUTCDate(d.getUTCDate()+count)
  return d.toISOString().slice(0,10)
}
export const combined = (op:Op) => ['ADD','SUBTRACT','MULTIPLY','DIVIDE','PERCENT'].includes(op)

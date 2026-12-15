import type { Definition } from '../data'

export interface QualityRules {
  key:string[]
  coverage:{field:string;maxMissing:number}[]
  freshness:{field:string;maxDays:number}|null
  maxRowChange:number|null
  drift:{field:string;maxChange:number}|null
}
export interface Policy {
  minutes:number; dateField:string|null; days:number; minRows:number
  required:string[]; uniqueField:string|null; quality:QualityRules|null
}
export interface Evidence {
  passed:boolean
  candidate:{rows:number}
  previous?:{batch:string}
  checks:{rule:string;fields:string[];actual:string;expected:string;passed:boolean;initial:boolean}[]
}
export const emptyRules=():QualityRules=>({key:[],coverage:[],freshness:null,maxRowChange:null,drift:null})
export const copyPolicy=(source:Policy):Policy=>JSON.parse(JSON.stringify(source))
const validNumber=(n:number, max:number, integer=false)=>Number.isFinite(n)&&n>=0&&n<=max&&
  (integer?Number.isInteger(n):Math.abs(n*100-Math.round(n*100))<1e-8)
export function validPolicy(p:Policy){
  if(!validNumber(p.minRows,1000000,true)||!validNumber(p.days,31,true)||p.days<1)return false
  const q=p.quality
  if(!q)return true
  if(q.key.length===1||(q.key.length&&p.uniqueField)||q.key.length>6)return false
  if(q.maxRowChange!=null&&!validNumber(q.maxRowChange,10000))return false
  if(q.freshness&&(!q.freshness.field||!validNumber(q.freshness.maxDays,3660,true)))return false
  if(q.drift&&(!q.drift.field||!validNumber(q.drift.maxChange,10000)))return false
  const keys=new Set(p.required)
  for (const c of q.coverage){
    if(!c.field||keys.has(c.field)||!validNumber(c.maxMissing,100))return false
    keys.add(c.field)
  }
  return true
}
export function describe(policy:Policy, model?:Definition){
  const q=policy.quality
  if(!q)return []
  const name=(key:string)=>model?.fields.find(f=>f.key===key)?.name??key
  const result:string[]=[]
  if(q.key.length)result.push('组合唯一键 '+q.key.map(name).join('、'))
  for(const c of q.coverage)result.push(name(c.field)+' 缺失率 ≤ '+c.maxMissing+'%')
  if(q.freshness)result.push(name(q.freshness.field)+' 距今不超过 '+q.freshness.maxDays+' 天且不得晚于今天')
  if(q.maxRowChange!=null)result.push('行数变化 ≤ '+q.maxRowChange+'%')
  if(q.drift)result.push(name(q.drift.field)+' 合计变化 ≤ '+q.drift.maxChange+'%')
  return result
}

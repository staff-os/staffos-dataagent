import { calculationError, resultField } from './calculate'
import { filterError } from './filter'
import type { CleanOp,CleanStep,Definition,Preparation } from '../data'
export function blankPlan():Preparation { return {append:[],steps:[],keys:[]} }
export const operations:Record<CleanOp,string>={
  TRIM:'去首尾空白',UPPER:'转大写',LOWER:'转小写',REPLACE:'替换文本',EMPTY_NULL:'空白转空值',FILL:'填充空值',
  REQUIRE:'过滤空值行',TO_NUMBER:'转为数值',TO_DATE:'转为日期',ABS:'取绝对值',ROUND:'四舍五入',
}
export function stepLabel(s:CleanStep){
  return s.key+' · '+operations[s.op]+(s.value!=null?'「'+s.value+'」':'')+(s.replacement!=null?' → 「'+s.replacement+'」':'')
}
export function inputFields(d:Definition) {
  const names=new Set(d.preparation?.calculations?.map(rule=>rule.key))
  return d.fields.filter(f=>!names.has(f.key)).map(f=>{
    const cast=d.preparation?.steps.find(s=>s.key===f.key&&s.inputType)
    return cast?.inputType?{...f,type:cast.inputType,role:'DIMENSION'}:f
  })
}
export function preparationError(raw:Definition, draft:Definition) {
  const plan=draft.preparation
  if (!plan) return ''
  const keys=new Set(raw.fields.map(f=>f.key).filter(k=>!['tenant_id','channel','region','batch_id'].includes(k)))
  if (plan.append.some(a=>Object.keys(a.mapping).length!==keys.size||Object.keys(a.mapping).some(k=>!keys.has(k)))) return '输出已变化，请删除并重新配置追加映射。'
  if (plan.steps.some(s=>!keys.has(s.key))) return '步骤引用了未选用的字段，请恢复字段或移除该步骤。'
  const issue=calculationError(draft)
  if (issue) return issue
  plan.calculations?.forEach(c=>keys.add(c.key))
  if (plan.keys.some(k=>!keys.has(k)) || plan.orderBy&&!keys.has(plan.orderBy)) return '去重字段不可用，请恢复字段或清空去重设置。'
  return filterError(plan.filter,draft.fields)
}
export function modelWithPlan(d:Definition,p:Preparation):Definition {
  if(!p.keys.length&&!p.steps.length&&!p.append.length&&!p.filter&&!p.calculations?.length)return d
  const fields=d.fields.map(f=>{
    const cast=p.steps.find(s=>s.key===f.key&&s.inputType)
    if(!cast)return f
    return cast.op==='TO_NUMBER'?{...f,type:'DECIMAL',role:'MEASURE'}:{...f,type:'DATE',role:'TIME'}
  })
  const calculations=p.calculations?.length?p.calculations:undefined
  return {...d,preparation:{...p,calculations,orderBy:p.keys.length?p.orderBy||undefined:undefined},
    fields:[...fields,...(calculations??[]).map(resultField)]}
}

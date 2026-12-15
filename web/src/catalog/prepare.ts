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
  return d.fields.map(f=>{
    const cast=d.preparation?.steps.find(s=>s.key===f.key&&s.inputType)
    return cast?.inputType?{...f,type:cast.inputType,role:'DIMENSION'}:f
  })
}
export function modelWithPlan(d:Definition,p:Preparation):Definition {
  if(!p.keys.length&&!p.steps.length&&!p.append.length&&!p.filter)return d
  return {...d,preparation:{...p,orderBy:p.keys.length?p.orderBy||undefined:undefined},fields:d.fields.map(f=>{
    const cast=p.steps.find(s=>s.key===f.key&&s.inputType)
    if(!cast)return f
    return cast.op==='TO_NUMBER'?{...f,type:'DECIMAL',role:'MEASURE'}:{...f,type:'DATE',role:'TIME'}
  })}
}

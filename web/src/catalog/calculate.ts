import { family } from './catalog'
import { describe, filterError } from './filter'
import type { Calculation, CalculationOp, Definition, Field, RowFilter } from '../data'

export const calculationNames: Record<CalculationOp,string> = {
  ADD:'加法', SUBTRACT:'减法', MULTIPLY:'乘法', DIVIDE:'除法', YEAR:'提取年份', QUARTER:'提取季度',
  MONTH:'提取月份', CONCAT:'拼接文本', CASE:'按条件分组',
}
const symbols: Partial<Record<CalculationOp,string>> = { ADD:'+', SUBTRACT:'−', MULTIPLY:'×', DIVIDE:'÷' }
export function numeric(op:CalculationOp) { return !!symbols[op] }

export function resultField(c:Calculation):Field {
  return { key:c.key, name:c.name, role:numeric(c.op)?'MEASURE':'DIMENSION', type:numeric(c.op)?'DECIMAL':'VARCHAR' }
}

export function inputs(d:Definition,c:Calculation) {
  return d.fields.slice(0,d.fields.findIndex(f=>f.key===c.key))
    .filter(f=>!['region','channel','tenant_id','batch_id'].includes(f.key))
}

export function candidates(d:Definition,c:Calculation) {
  const type = numeric(c.op) ? 'number' : c.op==='CONCAT' ? 'text' : 'date'
  return inputs(d,c).filter(f=>family(f.type)===type)
}

export function formulaText(c:Calculation,fields:Field[]) {
  const name=(k?:string)=>fields.find(f=>f.key===k)?.name || '待选字段'
  if (c.op==='CASE') return (c.condition ? describe(c.condition,fields) : '待配置条件')+' 时为「'+(c.yes||'…')+'」，否则「'+(c.no||'…')+'」'
  if (c.op==='CONCAT') return name(c.left)+' ＋「'+(c.constant??'')+'」＋ '+name(c.right)
  if (numeric(c.op)) return name(c.left)+' '+symbols[c.op]+' '+(c.constant!=null ? c.constant||'待填常量' : name(c.right))
  return calculationNames[c.op]+'（'+name(c.left)+'）'
}

function conditionUses(r:RowFilter|undefined,k:string) {
  return r?.groups.some(g=>g.terms.some(t=>t.key===k))
}

export function references(c:Calculation) {
  const keys=new Set<string>()
  if (c.left) keys.add(c.left)
  if (c.right) keys.add(c.right)
  c.condition?.groups.forEach(group=>group.terms.forEach(term=>keys.add(term.key)))
  return [...keys]
}

export function consumers(d:Definition,key:string) {
  const plan=d.preparation
  const refs=(plan?.calculations??[]).filter(c=>c.left===key||c.right===key||conditionUses(c.condition,key))
    .map(c=>c.name||'未命名计算字段')
  if (conditionUses(plan?.filter,key)) refs.push('固定筛选')
  if (plan?.keys.includes(key)||plan?.orderBy===key) refs.push('去重')
  return refs
}

function label(v?:string) {
  return !!v && v.trim()===v && v.length<=64 && !/[\r\n\t]/.test(v)
}

export function ruleError(d:Definition,c:Calculation) {
  if (!label(c.name)) return '请填写字段名称，去掉首尾空白。'
  if (d.fields.some(f=>f.key!==c.key&&f.name===c.name)) return '字段名称已存在，请换一个。'
  if (c.op==='CASE') {
    if (!c.condition) return '请添加分组条件。'
    if (!label(c.yes)||!label(c.no)||c.yes===c.no) return '请填写两个不同的分组名称。'
    return filterError(c.condition,inputs(d,c))
  }
  const keys=new Set(candidates(d,c).map(f=>f.key))
  if (!c.left||!keys.has(c.left)) return '请选择有效的来源字段，或检查上一步的类型转换。'
  if (numeric(c.op)&&c.constant!=null) {
    if (!/^[+-]?[0-9]{1,38}(?:\.[0-9]{1,12})?$/.test(c.constant)) return '常量限整数部分 38 位、小数部分 12 位。'
    if (c.op==='DIVIDE'&&Number(c.constant)===0) return '用于除法的常量不能为零。'
  } else if ((numeric(c.op)||c.op==='CONCAT')&&(!c.right||!keys.has(c.right))) return '请选择第二个有效字段。'
  return ''
}

export function calculationError(d:Definition) {
  if (d.fields.length>64) return '计算后的总字段数不能超过 64 个。'
  for (const [i,c] of (d.preparation?.calculations??[]).entries()) {
    const err=ruleError(d,c)
    if (err) return '第 '+(i+1)+' 个计算字段 · '+err
  }
  return ''
}

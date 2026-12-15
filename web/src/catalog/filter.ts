import { family } from './catalog'
import type { Field, RowFilter, RuleOp } from '../data'

export const names:Record<RuleOp,string> = {
  EQ:'等于', NE:'不等于', GT:'大于', GE:'大于等于', LT:'小于', LE:'小于等于', BETWEEN:'介于（含边界）',
  IN:'在列表中', NOT_IN:'排除列表', STARTS:'开头是', CONTAINS:'包含', IS_NULL:'为空值', NOT_NULL:'非空值',
}
export function options(type: string): RuleOp[] {
  const kind = family(type)
  const entries: RuleOp[] = kind ? ['EQ','NE','IN','NOT_IN'] : []
  if (kind==='number' || kind==='date') entries.push('GT','GE','LT','LE','BETWEEN')
  if (kind==='text') entries.push('CONTAINS','STARTS')
  return [...entries,'IS_NULL','NOT_NULL']
}
export function describe(rule: RowFilter, fields: Field[]) {
  const joiner = (mode:string) => mode==='ALL' ? ' 且 ' : ' 或 '
  return rule.groups.map(group => '（' + group.terms.map(t => {
    const field=fields.find(f=>f.key===t.key)
    return (field?.name ?? t.key) + ' ' + names[t.op] + ' ' + t.values.map(v=>'「'+v+'」').join(t.op==='BETWEEN'?'至':'、')
  }).join(joiner(group.mode)) + '）').join(joiner(rule.mode))
}
export function filterError(rule: RowFilter | undefined, fields: Field[], metric = false) {
  if (!rule) return ''
  for (const [g,group] of rule.groups.entries()) {
    for (const [i,t] of group.terms.entries()) {
      const at = '第 '+(g+1)+' 组第 '+(i+1)+' 项'
      const field = fields.find(f=>f.key===t.key)
      if (!field || (metric ? ['tenant_id','batch_id'] : ['tenant_id','region','channel','batch_id']).includes(t.key)) return at + '请选择有效的业务字段。'
      if (!options(field.type).includes(t.op)) return at + '字段类型已改变，请重选条件。'
      if (t.values.some(v=>!v || v.length>128 || /[\r\n\t]/.test(v)) || t.values.length>20
        || !t.values.length && !['IS_NULL','NOT_NULL'].includes(t.op)) return at + '请核对条件值，每项限 128 字，列表限 20 个。'
      if (family(field.type)==='number' && t.values.some(v=>!/^[+-]?[0-9]{1,38}(?:\.[0-9]{1,12})?$/.test(v))) return at + '请填写十进制数。'
      if (family(field.type)==='date' && t.values.some(v=>!/^[0-9]{4}-[0-9]{2}-[0-9]{2}$/.test(v))) return at + '请使用 YYYY-MM-DD 日期。'
    }
  }
  return ''
}

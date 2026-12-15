<script setup lang="ts">
import { computed } from 'vue'
import type { Field, RowFilter, RuleTerm } from '../data'
import { family } from './catalog'
import { describe, names, options } from './filter'

const props = defineProps<{fields:Field[], hits?:number[], classification?:boolean, metric?:boolean}>()
const rule = defineModel<RowFilter>()
const columns = computed(() => props.fields.filter(f => !(props.metric ? ['tenant_id','batch_id'] : ['tenant_id','region','channel','batch_id']).includes(f.key)))
function type(term:RuleTerm) {
  return columns.value.find(f=>f.key===term.key)?.type ?? ''
}
function allowed(term:RuleTerm) {
  const ops=options(type(term))
  return props.metric && ['region','channel'].includes(term.key)
    ? ops.filter(op=>['EQ','NE','IN','NOT_IN','IS_NULL','NOT_NULL'].includes(op)) : ops
}
function blank():RuleTerm {
  const item = columns.value[0]
  return item && family(item.type) ? {key:item.key, op:'EQ', values:['']}
    : {key:item?.key ?? '', op:'NOT_NULL', values:[]}
}
function addGroup() {
  if (!rule.value) rule.value = {mode:'ALL',groups:[{mode:'ALL',terms:[blank()]}]}
  else if (rule.value.groups.length < 4) rule.value.groups.push({mode:'ALL',terms:[blank()]})
}
function remove(g:number,i:number) {
  const r=rule.value
  if (!r) return
  r.groups[g]!.terms.splice(i,1)
  if (!r.groups[g]!.terms.length) r.groups.splice(g,1)
  if (!r.groups.length) rule.value = undefined
}
function change(t:RuleTerm,field=false) {
  if (field) t.op=allowed(t)[0]!
  t.values = ['IS_NULL','NOT_NULL'].includes(t.op) ? [] : t.op==='BETWEEN' ? ['',''] : ['']
}
function multiline(t:RuleTerm,event:Event) {
  t.values=(event.target as HTMLTextAreaElement).value.split(/\r?\n/)
}
function hint(t:RuleTerm) {
  return family(type(t))==='date' ? 'YYYY-MM-DD' : family(type(t))==='number' ? '十进制数' : props.metric ? '文本值' : '区分大小写'
}
</script>
<template>
  <div class="fixed-filter" :aria-label="metric?'指标条件':classification?'分组条件':'固定筛选'">
    <p v-if="!classification && !metric">在已授权的计算结果中保留匹配行，之后再去重。发布后所有使用者都应用同一组条件。</p>
    <div v-if="rule" class="logic">
      <label v-if="rule.groups.length>1">组之间
        <select v-model="rule.mode" aria-label="筛选组之间"><option value="ALL">全部满足</option><option value="ANY">满足任一组</option></select>
      </label>
      <button type="button" @click="rule=undefined">{{ metric?'删除条件块':classification?'清空分组条件':'清空固定筛选' }}</button>
    </div>
    <section v-for="(group,g) in rule?.groups" :key="g" class="rule-group" :aria-label="'筛选组 '+(g+1)">
      <div class="logic">
        <b>第 {{g+1}} 组 <small v-if="hits">命中 {{hits[g]}} 行</small></b>
        <select v-model="group.mode" :aria-label="'第'+(g+1)+'组条件关系'">
          <option value="ALL">全部满足（且）</option><option value="ANY">满足任一（或）</option>
        </select>
      </div>
      <div v-for="(term,i) in group.terms" :key="i" class="term" :aria-label="'筛选条件 '+(g+1)+'-'+(i+1)">
        <select v-model="term.key" :aria-label="'筛选字段 '+(g+1)+'-'+(i+1)" @change="change(term,true)">
          <option v-for="f in columns" :value="f.key" :key="f.key">{{ metric && f.name===f.key ? f.name : f.name + ' · ' + f.key }}</option>
        </select>
        <select v-model="term.op" :aria-label="'筛选操作 '+(g+1)+'-'+(i+1)" @change="change(term)">
          <option v-for="op in allowed(term)" :key="op" :value="op">{{names[op]}}</option>
        </select>
        <div class="constants">
          <textarea v-if="['IN','NOT_IN'].includes(term.op)" :value="term.values.join('\n')" rows="3" placeholder="每行一个，最多 20 个"
            :aria-label="'筛选列表 '+(g+1)+'-'+(i+1)" @input="multiline(term,$event)" />
          <template v-else>
            <input v-for="(_,v) in term.values" :key="v" v-model="term.values[v]"
              :type="family(type(term))==='date'?'date':'text'" :placeholder="(term.op==='BETWEEN'?(v?'至 ':'从 '):'')+hint(term)"
              maxlength="128" :aria-label="'筛选值 '+(g+1)+'-'+(i+1)+'-'+(v+1)" />
          </template>
        </div>
        <button type="button" @click="remove(g,i)" :aria-label="'移除筛选条件 '+(g+1)+'-'+(i+1)">移除</button>
      </div>
      <button type="button" @click="group.terms.push(blank())" :disabled="group.terms.length>=6 || !columns.length">添加条件</button>
    </section>
    <button type="button" :disabled="!columns.length || (rule?.groups.length ?? 0)>=4" @click="addGroup">{{ rule ? '添加筛选组' : classification?'添加分组条件':'添加固定筛选' }}</button>
    <p v-if="rule && !metric" class="summary">{{describe(rule, fields)}}</p>
    <p v-if="rule && classification">未命中的记录归入「否则」组。空值需要用「为空值」单独判断。</p>
    <p v-else-if="rule && !metric">每组最多 6 个条件，共 4 组。各组命中行可重叠。不等于和排除列表也会剔除空值，保留空值请加「或 为空值」。</p>
  </div>
</template>
<style scoped>
.fixed-filter { min-width:0; color:var(--text); }
p { line-height:1.65; color:var(--muted); margin:8px 0; }
.logic,.term { display:flex; align-items:center; gap:8px; flex-wrap:wrap; margin:8px 0; }
.logic { justify-content:space-between; }
.logic label { display:flex; align-items:center; gap:8px; }
.rule-group { padding:8px 10px 12px; margin-block:10px; border:1px solid var(--border); border-radius:8px; background:var(--wash); }
.term { align-items:flex-start; }
.term select { flex:1; width:0; min-width:115px; max-width:100%; }
.term select:first-child { flex:1.3; }
.constants { flex:1.5; min-width:135px; display:grid; gap:6px; }
.constants:empty { display:none; }
textarea { width:100%; min-width:0; color:inherit; background:transparent; border:1px solid var(--border); border-radius:6px; padding:8px; font:inherit; resize:vertical; }
.summary { overflow-wrap:anywhere; margin:10px 0; color:var(--accent); }
small { color:var(--accent); margin-inline-start:5px; }
</style>

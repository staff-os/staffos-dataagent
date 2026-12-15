<script setup lang="ts">
import { ref } from 'vue'
import type { Calculation, CalculationOp, Definition } from '../data'
import { family } from './catalog'
import { calculationNames, candidates, consumers, formulaText, inputs, numeric, ruleError } from './calculate'
import RowFilterEditor from './RowFilterEditor.vue'

const props = defineProps<{ draft:Definition, zeros?:number[] }>()
const items = defineModel<Calculation[]>()
const active = ref('')

function add() {
  const bytes = crypto.getRandomValues(new Uint8Array(6))
  const key = 'calc_'+Array.from(bytes, v=>v.toString(16).padStart(2,'0')).join('')
  const fields=props.draft.fields.filter(f=>!['region','channel','tenant_id','batch_id'].includes(f.key))
  const amount=fields.find(f=>family(f.type)==='number')
  const date=fields.find(f=>family(f.type)==='date')
  const rule:Calculation = amount ? {key,name:'',op:'ADD',left:amount.key,constant:''}
    : date ? {key,name:'',op:'MONTH',left:date.key} : {key,name:'',op:'CASE'}
  items.value=[...(items.value??[]),rule]
  active.value=key
}

function configure(c:Calculation, op:CalculationOp) {
  for (const k of ['left','right','constant','condition','yes','no'] as const) delete c[k]
  c.op=op
  const fields=candidates(props.draft,c)
  if (op!=='CASE') c.left=fields[0]?.key
  if (op==='CONCAT') {
    c.right=fields[1]?.key
    c.constant='-'
  } else if (numeric(op)) c.constant=''
}

function operand(c:Calculation,event:Event) {
  if ((event.target as HTMLSelectElement).value==='fixed') {
    delete c.right
    c.constant=''
  } else {
    delete c.constant
    c.right=candidates(props.draft,c).find(f=>f.key!==c.left)?.key
  }
}

function remove(key:string) {
  if (consumers(props.draft,key).length) return
  items.value=items.value?.filter(c=>c.key!==key)
  active.value=''
}
</script>
<template>
  <div class="calculations">
    <p>逐行计算，可引用上方的计算结果。整月毛利率请在指标层用总毛利除以总收入。</p>
    <section v-for="(c,i) in items" :key="c.key" class="formula" :class="{editing:active===c.key}" :aria-label="'计算字段 '+(i+1)">
      <button class="summary" type="button" :aria-expanded="active===c.key" @click="active=active===c.key?'':c.key">
        <span class="badge">{{numeric(c.op)?'数值':'文本'}}</span>
        <span class="expression"><b>{{c.name||'新计算字段'}}</b> = {{formulaText(c,draft.fields)}}</span>
        <span class="expand">{{active===c.key?'收起':'编辑'}}</span>
      </button>
      <p v-if="zeros?.[i]" class="warning">筛选前有 {{zeros[i]}} 行除数为 0，结果已设为空值。</p>
      <div v-if="active===c.key" class="form">
        <div class="line">
          <label>字段名称<input v-model="c.name" maxlength="64" placeholder="例如 订单毛利" :aria-label="'计算名称 '+(i+1)" /></label>
          <label>计算方式<select :value="c.op" :aria-label="'计算方式 '+(i+1)" @change="configure(c,($event.target as HTMLSelectElement).value as CalculationOp)">
            <option v-for="(label,op) in calculationNames" :key="op" :value="op">{{label}}</option>
          </select></label>
        </div>
        <template v-if="c.op==='CASE'">
          <RowFilterEditor v-model="c.condition" :fields="inputs(draft,c)" classification />
          <div class="line">
            <label>符合条件<input v-model="c.yes" maxlength="64" placeholder="例如 大额订单" /></label>
            <label>否则<input v-model="c.no" maxlength="64" placeholder="例如 常规订单" /></label>
          </div>
        </template>
        <template v-else>
          <div class="line">
            <label>来源字段<select v-model="c.left" :aria-label="'计算来源 '+(i+1)">
              <option :value="undefined">选择字段</option>
              <option v-for="f in candidates(draft,c)" :key="f.key" :value="f.key">{{f.name}}</option>
            </select></label>
            <label v-if="numeric(c.op)">第二项<select :value="c.constant!=null?'fixed':'field'" :aria-label="'第二项类型 '+(i+1)" @change="operand(c,$event)">
              <option value="fixed">常量</option><option value="field">字段</option>
            </select></label>
            <label v-if="c.op==='CONCAT'">分隔符<input v-model="c.constant" maxlength="16" placeholder="可留空" :aria-label="'分隔符 '+(i+1)" /></label>
            <label v-if="numeric(c.op)&&c.constant!=null">计算常量<input v-model="c.constant" maxlength="52" placeholder="例如 100" :aria-label="'计算常量 '+(i+1)" /></label>
            <label v-else-if="numeric(c.op)||c.op==='CONCAT'">另一字段<select v-model="c.right" :aria-label="'另一字段 '+(i+1)">
              <option :value="undefined">选择字段</option>
              <option v-for="f in candidates(draft,c)" :key="f.key" :value="f.key">{{f.name}}</option>
            </select></label>
          </div>
          <p v-if="!candidates(draft,c).length">没有可选的{{numeric(c.op)?'数值':c.op==='CONCAT'?'文本':'日期'}}列。请先选择业务字段或在清洗步骤中转换类型。</p>
          <p v-else-if="numeric(c.op)">结果保留最多 12 位小数。输入为空{{c.op==='DIVIDE'?'或除数为零':''}}时返回空值。</p>
        </template>
        <div class="footer">
          <small>{{consumers(draft,c.key).length?'被 '+consumers(draft,c.key).join('、')+' 使用，移除前请先解除引用。':c.key}}</small>
          <button type="button" :disabled="consumers(draft,c.key).length>0" @click="remove(c.key)">移除计算字段</button>
        </div>
      </div>
      <p v-if="active!==c.key && ruleError(draft,c)" class="warning">{{ruleError(draft,c)}}</p>
    </section>
    <button type="button" :disabled="(items?.length??0)>=8 || draft.fields.length>=64 || !draft.fields.length" @click="add">添加计算字段</button>
    <p v-if="items?.length">计算结果可单独授权。请先核对结果是否会暴露敏感信息，再提交复核。</p>
  </div>
</template>
<style scoped>
p,small{line-height:1.65;color:var(--muted);font-size:13px;margin:6px 0 10px}
.formula{border:1px solid var(--border);border-radius:8px;margin:8px 0;overflow:hidden}
.editing{border-color:var(--accent)}
.summary{width:100%;display:flex;align-items:center;gap:10px;text-align:left;border:0;border-radius:0;background:var(--wash);padding:10px;white-space:normal;line-height:1.6}
.expression{flex:1;overflow-wrap:anywhere}
.badge,.expand{font-size:12px;color:var(--accent);white-space:nowrap}
.badge{border:1px solid var(--border);border-radius:4px;padding:0 5px}
.form{padding:0 12px 10px}
.line,.footer{display:flex;flex-wrap:wrap;align-items:center;gap:8px;margin-top:10px}
.line label{flex:1;min-width:125px;display:grid;gap:5px;color:var(--muted)}
.line select,.line input{width:100%;min-width:0;box-sizing:border-box}
.footer{justify-content:space-between}
.footer small{margin:0;overflow-wrap:anywhere}
.warning{margin:8px 10px;color:#96420f}
</style>

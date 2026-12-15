<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { api, ApiError } from '../sales'
import type { Field, RowFilter } from '../data'
import { ops, type Spec } from '../metrics'
import { counts, predicateText, problem } from './metricFilters'
import { options } from './filter'
import RowFilterEditor from './RowFilterEditor.vue'

const spec = defineModel<Spec>({required:true})
const props = defineProps<{fields:Field[]; trial:boolean}>()
const emit = defineEmits<{ revoked: [] }>()
const blocks = computed(() => spec.value.conditions?.blocks ?? [])
const used = computed(() => counts(blocks.value))
const status = computed(() => problem(spec.value,props.fields))
const allowed = computed(() => props.fields.filter(f => !['tenant_id','batch_id'].includes(f.key)))
const eligible = computed(() => allowed.value.filter(f=>f.role==='DIMENSION' || f.role==='TIME'))
const timeFields = computed(() => eligible.value.filter(f=>f.role==='TIME'))
const field = computed(() => allowed.value.find(f=>f.key===spec.value.field))
const possible = computed(() => !!field.value && (field.value.role==='MEASURE' || ['DISTINCT','COUNT'].includes(spec.value.op)))
function add() {
  const s = spec.value
  const f = allowed.value.find(f=>f.key===s.filter) ?? field.value ?? allowed.value[0]
  if (!f || blocks.value.length >= 4) return
  const op = options(f.type)[0]!
  const block:RowFilter = {mode:'ALL',groups:[{mode:'ALL',terms:[{key:f.key,op,
    values: op==='IS_NULL' ? [] : [s.filter===f.key ? s.equalsValue ?? '' : '']}]}]}
  spec.value = {...s,filter:null,equalsValue:null,conditions:{mode:s.conditions?.mode ?? 'ALL',blocks:[...blocks.value,block]}}
}
function update(index:number,block:RowFilter|undefined) {
  const all = [...blocks.value]
  all.splice(index,1,...(block ? [block] : []))
  spec.value.conditions = all.length ? {mode:spec.value.conditions!.mode,blocks:all} : undefined
}
interface Row {labels:(string|null)[];before:string|null;after:string|null;delta:string|null;valid:string|null;hits:string|null}
interface Report {total:Row;groups:Row[];blockHits:(string|null)[];batch:string|null}
const report = ref<Report>()
const busy = ref(false)
const warning = ref('')
const group = ref('')
const time = ref('')
const start = ref('')
const end = ref('')
let revision = 0
function invalidate() {
  revision++
  busy.value=false
  report.value=undefined
  warning.value=''
}
watch([spec,group,time,start,end],invalidate,{deep:true})
watch(()=>[spec.value.dataset,spec.value.version].join('@'),()=>{group.value=time.value=start.value=end.value=''})
onBeforeUnmount(invalidate)
async function preview() {
  if (busy.value || !possible.value || status.value || !spec.value.conditions) return
  invalidate()
  busy.value=true
  const id=revision
  const {dataset,version,op,field,conditions}=spec.value
  try {
    const compared=await api<Report>('metrics/trial?filters=true',{
      dataset,version,op,field,conditions,group:group.value||null,time:time.value||null,
      start:time.value?start.value:null,end:time.value?end.value:null,
    })
    if (id===revision) report.value=compared
  } catch(e) {
    if (id!==revision) return
    if (e instanceof ApiError && [401,403].includes(e.status)) emit('revoked')
    else warning.value=e instanceof ApiError && e.status===400 ? '请核对字段、范围和常量类型。分组超过 500 个时，请先缩小范围。'
      : e instanceof ApiError && e.status===409 ? '周期超出可用批次，或模型和批次已变化。请刷新后重试。'
      : '本次试算未完成，请稍后重试。'
  } finally {
    if (id===revision) busy.value=false
  }
}
function format(value:string|null) {
  if (value==null) return '—'
  const [whole,decimal]=value.split('.')
  return whole.replace(/\B(?=(\d{3})+(?!\d))/g,',')+(decimal?'.'+decimal:'')
}
</script>
<template>
  <section class="metric-filters" aria-label="指标组合筛选">
    <div class="toolbar">
      <h3>指标筛选</h3>
      <button type="button" @click="add" :disabled="!allowed.length || blocks.length>=4 || used.terms>=24">
        {{blocks.length ? '添加条件块' : spec.filter ? '转为组合筛选' : '添加组合筛选'}}
      </button>
    </div>
    <p v-if="!spec.conditions">仅统计符合条件的记录。可按金额、日期、文本和空值组合多个条件。</p>
    <template v-else>
      <p>在已授权的数据范围内逐行判断，命中后再{{ ops[spec.op] }}。条件 {{ used.terms }} / 24，常量 {{ used.values }} / 96。</p>
      <label v-if="blocks.length>1">条件块之间
        <select v-model="spec.conditions.mode" aria-label="条件块之间"><option value="ALL">全部满足（且）</option><option value="ANY">满足任一（或）</option></select>
      </label>
      <div v-for="(block,index) in blocks" :key="index" class="block" :aria-label="'条件块 '+(index+1)">
        <strong>条件块 {{index+1}}</strong>
        <RowFilterEditor metric :fields="fields" :model-value="block" @update:model-value="update(index,$event)" />
      </div>
      <p class="rule">{{predicateText(spec,fields)}}</p>
      <p v-if="status" role="alert">{{status}}</p>
      <p>列表每行一个值。不等于和排除列表都不包含空值。文本比较按数据源规则执行。</p>
      <div v-if="trial" class="check">
        <h4>筛选试算</h4>
        <div class="criteria">
          <label>拆分维度<select v-model="group" aria-label="筛选试算维度">
            <option value="">仅合计</option><option v-for="f in eligible" :key="f.key" :value="f.key">{{ f.name }}</option>
          </select></label>
          <label v-if="timeFields.length">日期字段<select v-model="time" aria-label="筛选试算日期字段">
            <option value="">当前可用范围</option><option v-for="f in timeFields" :key="f.key" :value="f.key">{{ f.name }}</option>
          </select></label>
          <template v-if="time"><label>开始日<input type="date" v-model="start"/></label>
            <label>截止日（不含）<input type="date" v-model="end"/></label></template>
          <button type="button" class="primary" :disabled="busy || !!status || !possible || (!!time && (!start || !end || start>=end))" @click="preview">
            {{busy?'计算中…':'试算筛选效果'}}
          </button>
        </div>
        <p v-if="!possible">请选择与运算匹配的计算字段。</p>
        <p v-if="warning" role="alert">{{ warning }}</p>
        <div v-if="report" aria-live="polite" class="compared">
          <p>{{ field?.name }} · {{ ops[spec.op] }} · {{ spec.unit || '未填单位' }} · {{ report.batch ?? '实时视图' }}</p>
          <div class="table">
            <table>
              <thead><tr><th>分组</th><th>命中 / 非空记录</th><th>筛选前</th><th>筛选后</th><th>差额</th></tr></thead>
              <tbody><tr v-for="(r,i) in [report.total,...report.groups]" :key="i">
                <td>{{i===0?'合计':r.labels[0] ?? '空值'}}</td><td>{{ format(r.hits) }} / {{ format(r.valid) }}</td>
                <td>{{ format(r.before) }}</td><td>{{ format(r.after) }}</td><td>{{ format(r.delta) }}</td>
              </tr></tbody>
            </table>
          </div>
          <p v-if="report.blockHits.length>1">各块独立命中，可能重叠。{{ report.blockHits.map((n,i)=>'块 '+(i+1)+' · '+format(n)).join('，') }}</p>
          <p>命中数只统计计算字段非空的记录。空值以「—」表示。试算未保存，修改条件后需重算。</p>
        </div>
      </div>
    </template>
  </section>
</template>
<style scoped>
.metric-filters{min-width:0;border-top:1px solid var(--border);padding-top:14px;font-size:13px;line-height:1.65;overflow-wrap:anywhere}
.toolbar,.criteria{display:flex;justify-content:space-between;align-items:center;gap:10px;flex-wrap:wrap}
h3,h4{font-size:15px;margin:0}
p{font-size:13px;margin:8px 0}
.block{padding-block:10px;border-bottom:1px solid var(--border)}
.block strong{display:block;margin:0 0 6px;font-size:14px}
.metric-filters .rule{color:var(--accent);font-weight:550}
.check{background:var(--wash);border-radius:7px;padding:14px;margin-top:14px}
.criteria{align-items:flex-end;justify-content:start;margin-top:8px}
.criteria label{display:grid;gap:4px;min-width:0;flex:1 1 140px}
.criteria button{min-height:38px}
.table{max-width:100%;max-height:290px;overflow:auto;background:var(--paper)}
.compared tr:first-child td{color:var(--accent);font-weight:650}
.compared th,.compared td{text-align:right;white-space:nowrap;padding:9px 10px}
.compared tr>:first-child{text-align:left}
</style>

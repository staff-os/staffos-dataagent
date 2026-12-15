<script setup lang="ts">
import { computed, ref, onBeforeUnmount, watch } from 'vue'
import { api, ApiError } from '../sales'
import type { Definition } from '../data'

const props = defineProps<{ id:string; version:number; model:Definition }>()
const emit = defineEmits<{ revoked:[] }>()
const modes = {SOURCE:'单表直查',DATABASE:'同库关联',CROSS:'跨源关联',PREPARE:'清洗后筛选'}
type Stage = { input:string; rows:number; columns:number; bytes:number; millis:number; roles:number }
type Report = {
  strategy:keyof typeof modes; ranges:{start:string;end:string}[]; pushed:string[]; residual:string[]
  stages:Stage[]; selected:number; available:number; rows:number; elapsedMillis:number; countMillis:number
}
const dates = computed(()=>props.model.fields.filter(f=>f.role==='TIME' && f.type.toUpperCase()==='DATE'))
const dimensions = computed(()=>props.model.fields.filter(f=>f.role==='DIMENSION'
  && ['VARCHAR','CHARACTER VARYING','TEXT','NVARCHAR','STRING','VARCHAR2'].includes(f.type.toUpperCase())))
const cross = computed(()=>!!props.model.join?.source && !props.model.preparation)
const time = ref(''), start = ref(''), end = ref(''), compare = ref('NONE')
const filter = ref(''), value = ref('')
const selected = ref(props.model.fields.map(f=>f.key))
const report = ref<Report>(), busy = ref(false), error = ref('')
const name = (key:string)=>props.model.fields.find(f=>f.key===key)?.name??key
const count = (n:number)=>n.toLocaleString('zh-CN')
const valid = computed(()=>(!cross.value||selected.value.length>0)
  && (!time.value || (start.value && end.value && start.value<end.value)) && (!filter.value||(value.value.trim().length>0&&value.value.trim()===value.value)))
const total = computed(()=>report.value?.stages.reduce((s,a)=>s+a.bytes,0)??0)
const weight = (n:number)=>n>=1048576?(n/1048576).toFixed(1)+' MiB':n>=1024?(n/1024).toFixed(1)+' KiB':n+' B'
function source(key:string){
  if (key==='prepare') return '清洗输入'
  if (key==='model_main') return '主表 · '+props.model.view
  const index=Number(key.slice(3)), join=props.model.join
  return '维表 '+(index+1)+' · '+(index===0?join?.view:join?.extra?.[index-1]?.view)
}
let turn = 0
watch([time,start,end,compare,filter,value,selected],()=>{report.value=undefined;error.value=''}, {deep:true})
watch(filter,()=>{value.value=''})
onBeforeUnmount(()=>turn++)
async function run(){
  if (busy.value || !valid.value)return
  const request=++turn
  busy.value=true
  error.value=''
  report.value=undefined
  try{
    const plan={
      filters:filter.value?{[filter.value]:value.value}:{},
      ...(cross.value?{columns:selected.value}:{}),
      ...(time.value?{time:time.value,start:start.value,end:end.value,compare:compare.value}:{})
    }
    const result=await api<Report>('data/profile',{id:props.id,version:props.version,plan})
    if (request===turn)report.value=result
  }catch(e){
    if(request!==turn)return
    const status=e instanceof ApiError?e.status:0
    if(status===401||status===403){emit('revoked');return}
    const messages:Record<number,string>={
      400:'请检查日期区间和筛选值，单期最多 366 天。',409:'版本或来源已变化，请重新打开模型。',
      413:'输入超出行数或空间预算。请缩小主表日期范围，或缩小来源视图。',422:'维表存在重复关联键，请先检查模型。',
      429:'计算资源繁忙，请稍后再试。'
    }
    error.value=messages[status]??'未能完成实测。请检查源库连通性及执行超时。'
  }finally{ if(request===turn)busy.value=false }
}
</script>

<template>
  <details class="scan-plan">
    <summary>执行诊断</summary>
    <p>按当前权限直接读取来源并计数。不会使用或更改物化快照。大表请先限定日期。</p>
    <fieldset :disabled="busy">
      <div class="inputs">
        <label v-if="dates.length">日期字段<select v-model="time"><option value="">不限日期</option>
          <option v-for="f in dates" :key="f.key" :value="f.key">{{f.name}}</option></select></label>
        <template v-if="time">
          <label>开始日期<input v-model="start" type="date" /></label>
          <label>截止日期（不含）<input v-model="end" type="date" /></label>
          <label>对比范围<select v-model="compare">
            <option value="NONE">仅本期</option><option value="PREVIOUS">含上一期</option><option value="YEAR">含去年同期</option>
          </select></label>
        </template>
        <label v-if="dimensions.length">文本维度<select v-model="filter"><option value="">全部</option>
          <option v-for="f in dimensions" :key="f.key" :value="f.key">{{f.name}}</option>
        </select></label>
        <label v-if="filter">精确匹配<input v-model="value" maxlength="64" placeholder="输入完整的维度值" /></label>
      </div>
      <details v-if="cross" class="columns">
        <summary>读取字段 · 已选 {{selected.length}} / {{model.fields.length}}</summary>
        <p>自动保留筛选、权限和关联需要的列。</p>
        <div class="picks">
          <button @click="selected=model.fields.map(f=>f.key)">全选</button>
          <button @click="selected=[]">清空</button>
          <label v-for="f in model.fields" :key="f.key"><input type="checkbox" v-model="selected" :value="f.key"/>{{f.name}}</label>
        </div>
      </details>
      <button class="primary" @click="run" :disabled="!valid">{{busy?'正在直读来源…':'实测执行计划'}}</button>
    </fieldset>
    <p v-if="error" role="alert">{{error}}</p>
    <div v-if="report" class="measured" aria-live="polite">
      <div class="scan-summary"><span class="strategy">{{modes[report.strategy]}}</span>
        <span>结果 <b>{{count(report.rows)}} 行</b></span><span>总耗时 <b>{{count(report.elapsedMillis)}} ms</b></span>
        <span v-if="cross">估算搬运量 <b>{{weight(total)}}</b></span>
      </div>
      <p v-if="report.ranges.length">实际取数范围 · {{report.ranges.map(r=>r.start+' 至 '+r.end).join('、')}}，不含截止日，重叠区间只读一次。</p>
      <p>源库执行 · 行权限{{report.pushed.length?'、'+report.pushed.map(name).join('、'):''}}
        <span v-if="report.residual.length">　处理后筛选 · {{report.residual.map(name).join('、')}}</span></p>
      <div v-if="report.stages.length" class="grid-wrap">
        <table>
          <thead><tr><th>步骤</th><th>读入行数</th><th>列数</th><th>估算大小</th><th>耗时</th></tr></thead>
          <tbody><tr v-for="s in report.stages" :key="s.input">
            <td>{{source(s.input)}}<small v-if="s.roles>1">一次读取供 {{s.roles}} 个关联使用</small></td><td>{{count(s.rows)}}</td><td>{{s.columns}}</td><td>{{s.input==='prepare'?'—':weight(s.bytes)}}</td>
            <td><div class="bar" :style="{backgroundSize:Math.min(100,100*s.millis/Math.max(1,report.elapsedMillis))+'% 100%'}">{{count(s.millis)}} ms</div></td>
          </tr></tbody>
        </table>
      </div>
      <small v-if="cross">模型使用 {{report.selected}} / {{report.available}} 列。耗时含读入和临时写入，另有索引与关联开销。估算大小用于检查处理预算。</small>
      <small v-else-if="report.strategy==='PREPARE'">先应用清洗与去重，再执行筛选。取数范围只用于最终计数。</small>
      <small v-else>数据库直接完成计数，实际扫描行数由源库决定。</small>
      <small>最终计数 {{count(report.countMillis)}} ms。多期结果按取数范围合并计数。</small>
    </div>
  </details>
</template>

<style scoped>
.scan-plan{border-block:1px solid var(--border);margin:14px 0;padding:14px 0;color:var(--text);font-size:14px}
summary{font-weight:600;cursor:pointer}
p,small{line-height:1.65;color:var(--muted)}
fieldset{border:0;padding:0;margin:0;min-width:0}
.inputs{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(165px,100%),1fr));gap:10px}
.inputs label{display:grid;gap:5px;font-size:13px;margin-bottom:10px;min-width:0}
input,select{min-width:0;width:100%}
.columns{margin:6px 0 14px}
.columns summary{color:var(--accent);font-size:13px}
.picks,.scan-summary{display:flex;align-items:center;gap:12px;flex-wrap:wrap}
.picks label{display:flex;gap:6px;align-items:center}
.picks input{width:16px;height:16px}
.scan-plan>p{margin:9px 0 14px}
.measured>p{margin:9px 0}
.scan-summary{padding:12px 14px;background:var(--wash);border-left:3px solid #297867;margin-top:15px}
.strategy{color:var(--accent);font-size:15px;font-weight:650;margin-right:auto}
.scan-summary b{font-size:16px;font-variant-numeric:tabular-nums}
.grid-wrap td,.grid-wrap th{padding:8px}
@media(max-width:620px){.scan-summary{align-items:flex-start;flex-direction:column;gap:6px}}
.grid-wrap{overflow:auto}
table{width:100%;min-width:510px;font-size:13px;font-variant-numeric:tabular-nums}
td,th{text-align:right;padding:9px 8px}
td:first-child,th:first-child{text-align:left;overflow-wrap:anywhere;max-width:240px}
.bar{background:linear-gradient(var(--active),var(--active)) no-repeat;padding:4px;min-width:86px}
small{display:block;padding-top:8px}
[role=alert]{color:#963020}
</style>

<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import type { Directory, Definition, Field, Preparation, CleanOp, Preview } from '../data'
import { api, ApiError } from '../sales'
import { family } from './catalog'
import CalculationEditor from './CalculationEditor.vue'
import RowFilterEditor from './RowFilterEditor.vue'
import { operations,stepLabel,preparationError } from './prepare'
const props=defineProps<{directory:Directory;raw:Definition;draft:Definition;valid:boolean}>()
const plan=defineModel<Preparation>({required:true})
const emit=defineEmits<{revoked:[]}>()
const key=ref(''),operation=ref<CleanOp>('TRIM'),value=ref(''),replacement=ref('')
const source=ref(''),view=ref(''),available=ref<Field[]>([]),map=ref<Record<string,string>>({})
const error=ref(''),waiting=ref(false)
type Counts={input:number;appended:number;changed:number;filtered:number;duplicates:number;output:number;affected:number[];excluded:number;groupHits:number[];zeroDivisors:number[]}
const result=ref<{preview:Preview;counts:Counts}>()
const dataFields=computed(()=>props.raw.fields.filter(f=>!['region','channel'].includes(f.key)))
const businessFields=computed(()=>props.draft.fields.filter(f=>!['region','channel','batch_id','tenant_id'].includes(f.key)))
const current=computed(()=>props.draft.fields.find(f=>f.key===key.value))
const allowed=computed<CleanOp[]>(()=>{
  const t=family(current.value?.type??'')
  if(t==='text')return ['TRIM','UPPER','LOWER','EMPTY_NULL','FILL','REPLACE','REQUIRE','TO_NUMBER','TO_DATE']
  return t==='number'?['ABS','ROUND','REQUIRE']:['REQUIRE']
})
watch([allowed,key],()=>{if(!allowed.value.includes(operation.value))operation.value=allowed.value[0]!},{immediate:true})
watch(operation,()=>{value.value=operation.value==='ROUND'?'2':'';replacement.value=''})
const sources=computed(()=>props.directory.sources.filter(s=>s.body.binding!=='ledger'&&!s.body.disabled))
const views=computed(()=>props.directory.bindings.find(b=>b.key===sources.value.find(s=>s.id===source.value)?.body.binding)?.views
  .filter(v=>!(props.raw.source===source.value&&v===props.raw.view)&&!plan.value.append.some(a=>a.source===source.value&&a.view===v))??[])
const name=(id:string)=>sources.value.find(s=>s.id===id)?.body.name??'连接不可用'
const choices=(f:Field)=>available.value.filter(a=>a.type===f.type||family(a.type)&&family(a.type)===family(f.type))
const params=computed(()=>['FILL','REPLACE','ROUND'].includes(operation.value))
const missing=computed(()=>preparationError(props.raw,props.draft))
function addStep(){
  const op=operation.value
  if(!current.value||!allowed.value.includes(op))return
  plan.value.steps.push({key:key.value,op,value:params.value?value.value:undefined,
    replacement:op==='REPLACE'?replacement.value:undefined,
    inputType:['TO_NUMBER','TO_DATE'].includes(op)?current.value.type:undefined})
}
function move(i:number){
  const list=plan.value.steps
  list.splice(i-1,0,...list.splice(i,1))
}
function addSource(){
  plan.value.append.push({source:source.value,view:view.value,mapping:{...map.value}})
  source.value=view.value=''
  available.value=[]
}
function failure(e:unknown){
  const code=e instanceof ApiError?e.status:0
  if(code===403||code===401)emit('revoked')
  else error.value=code===422?'转换或计算超限，或维表键重复。请检查日期、数字精度与拼接长度，逐步预览定位问题。'
    :code===413?'输入超过处理上限，请先缩小来源范围。':code===400?'请检查字段映射、类型及步骤顺序。':'执行未完成，请检查连接并重试。'
}
let serial=0
watch(()=>props.draft,()=>{serial++;result.value=undefined;error.value=''}, {deep:true})
watch(()=>plan.value.keys.slice(),()=>{if(!plan.value.keys.length||plan.value.keys.includes(plan.value.orderBy??''))plan.value.orderBy=undefined})
async function inspect(){
  map.value={}
  available.value=[]
  error.value=''
  if(!view.value)return
  waiting.value=true
  try{
    const fields=await api<Field[]>('data/manage',{action:'inspect',id:source.value,view:view.value,revision:0})
    available.value=fields.filter(f=>!['region','channel'].includes(f.key))
    for (const f of dataFields.value){
      const match=choices(f).find(a=>a.key===f.key)
      if(match)map.value[f.key]=match.key
    }
  }catch(e){failure(e)}finally{waiting.value=false}
}
async function preview(){
  const id=++serial
  waiting.value=true
  result.value=undefined
  error.value=''
  try{
    const next=await api<NonNullable<typeof result.value>>('data/manage',{action:'previewPreparation',revision:0,dataset:props.draft})
    if(id===serial)result.value=next
  }catch(e){if(id===serial)failure(e)}finally{waiting.value=false}
}
</script>
<template>
  <details class="prepare" :open="!!draft.preparation">
    <summary>数据准备 · 追加 {{plan.append.length}} 张表 · 清洗 {{plan.steps.length}} 步 · 计算 {{plan.calculations?.length??0}} 列 · 筛选 {{plan.filter?.groups.length ?? 0}} 组 · {{plan.keys.length?'按 '+plan.keys.length+' 列去重':'保留重复行'}}</summary>
    <fieldset :disabled="waiting">
      <p>按追加、清洗、计算、固定筛选、去重的顺序执行。每份输入先独立应用租户、区域与渠道权限。</p>
      <h4>1　追加行 <small>最多 3 份，按字段映射对齐</small></h4>
      <div v-for="(a,i) in plan.append" :key="a.source+a.view" class="row">
        <div><b>{{name(a.source)}} / {{a.view}}</b><p>{{Object.entries(a.mapping).map(([k,v])=>v+' → '+k).join('、')}}</p></div>
        <button @click="plan.append.splice(i,1)">移除追加</button>
      </div>
      <div v-if="plan.append.length<3" class="pick">
        <select aria-label="追加连接" v-model="source" @change="view='';inspect()">
          <option value="">选择连接</option><option v-for="s in sources" :value="s.id" :key="s.id">{{s.body.name}}</option>
        </select>
        <select aria-label="追加视图" v-model="view" @change="inspect">
          <option value="">选择视图</option><option v-for="v in views" :key="v">{{v}}</option>
        </select>
      </div>
      <template v-if="view&&available.length">
        <div v-for="f in dataFields" :key="f.key" class="row">{{f.name}} · {{f.key}}
          <select v-model="map[f.key]" :aria-label="'映射 '+f.key">
            <option :value="undefined">选择同类字段</option><option v-for="a in choices(f)" :key="a.key" :value="a.key">{{a.name}} · {{a.key}}</option>
          </select>
        </div>
        <button @click="addSource" :disabled="!dataFields.length||dataFields.some(f=>!map[f.key])">加入追加表</button>
      </template>
      <h4>2　清洗与转换 <small>从上到下执行，最多 24 步</small></h4>
      <div v-for="(s,i) in plan.steps" :key="i" class="row">
        <b>{{i+1}}　{{stepLabel(s)}} <small v-if="result">影响 {{result.counts.affected[i]}} 行</small></b><button v-if="i" @click="move(i)">上移</button><button @click="plan.steps.splice(i,1)">删除步骤</button>
      </div>
      <div class="pick">
        <select v-model="key" aria-label="清洗字段">
          <option value="">选择字段</option><option v-for="f in dataFields" :key="f.key" :value="f.key">{{f.name}} · {{f.key}}</option>
        </select>
        <select v-model="operation" aria-label="清洗操作" :disabled="!key"><option v-for="op in allowed" :key="op" :value="op">{{operations[op]}}</option></select>
        <input v-if="params" v-model="value" :placeholder="operation==='ROUND'?'小数位 0–9':operation==='FILL'?'填充值':'原文本'" maxlength="128" aria-label="处理值" />
        <input v-if="operation==='REPLACE'" v-model="replacement" placeholder="新文本，可留空" maxlength="128" aria-label="替换为" />
        <button :disabled="!current||plan.steps.length>=24||params&&!value" @click="addStep">添加步骤</button>
      </div>
      <p v-if="key">当前类型 {{current?.type}}。日期格式为 YYYY-MM-DD，数字支持正负号及最多 12 位小数。无法转换时终止，空白可先转空值。</p>
      <h4>3　计算字段 <small>最多 8 个，模型合计不超过 64 列</small></h4>
      <CalculationEditor v-model="plan.calculations" :draft="draft" :zeros="result?.counts.zeroDivisors" />
      <h4>4　固定筛选</h4>
      <RowFilterEditor v-model="plan.filter" :fields="draft.fields" :hits="result?.counts.groupHits" />
      <h4>5　去重 <small>不选则保留全部，最多 6 个业务键</small></h4>
      <div class="keys">
        <button v-if="plan.keys.length" type="button" @click="plan.keys=[];plan.orderBy=undefined">清空去重设置</button>
        <label v-for="f in businessFields" :key="f.key"><input type="checkbox" v-model="plan.keys" :value="f.key" :aria-label="'去重键 '+f.key" :disabled="plan.keys.length>=6&&!plan.keys.includes(f.key)"/>{{f.name}}</label>
      </div>
      <template v-if="plan.keys.length">
        <label>优先保留<select v-model="plan.orderBy" aria-label="优先保留">
          <option :value="undefined">全字段升序第一条</option>
          <option v-for="f in businessFields.filter(f=>!plan.keys.includes(f.key))" :value="f.key" :key="f.key">{{f.name}} 最大的一条</option>
        </select></label>
        <p>仅合并同一区域、渠道内业务键相同的行，键含空值时单独保留。相同优先值按全字段升序取首行。</p>
      </template>
      <p v-if="missing||error" role="alert">{{missing||error}}</p>
      <button v-if="directory.canProfile" :disabled="!valid||!draft.preparation||!!missing" @click="preview">{{waiting?'计算中…':'预览处理结果'}}</button>
    </fieldset>
    <section v-if="result" aria-label="处理结果">
      <b>输入 {{result.counts.input}} 行（含追加 {{result.counts.appended}}） → 输出 {{result.counts.output}} 行</b>
      <p v-if="result.counts.zeroDivisors.some(Boolean)" role="alert">除数为零，已返回空值。{{result.counts.zeroDivisors.map((n,i)=>n?plan.calculations?.[i]?.name+' '+n+' 行':'').filter(Boolean).join('、')}}，统计范围为固定筛选前。</p>
      <p v-if="plan.filter">固定筛选剔除 {{result.counts.excluded}} 行 · {{result.counts.groupHits.map((n,i)=>'第 '+(i+1)+' 组命中 '+n+' 行').join(' · ')}}</p>
      <p>清洗修改 {{result.counts.changed}} 行 · 过滤 {{result.counts.filtered}} 行 · 去重移除 {{result.counts.duplicates}} 行，最多展示 20 行。</p>
      <div class="table"><table>
        <thead><tr><th v-for="f in result.preview.fields" :key="f.key">{{f.name}}<br/>{{f.type}}</th></tr></thead>
        <tbody><tr v-for="(r,i) in result.preview.rows" :key="i"><td v-for="f in result.preview.fields" :key="f.key">{{r[f.key]??'—'}}</td></tr></tbody>
      </table></div>
    </section>
  </details>
</template>
<style scoped>
.prepare{min-width:0;max-width:100%;border:1px solid var(--border);border-radius:8px;margin:16px 0;color:var(--text);font-size:13px}
summary{padding:14px;cursor:pointer;font-weight:600;background:#f1f7f6}
fieldset,section{max-width:100%;min-width:0;border:0;margin:0;padding:12px}
section .table{max-width:100%;overflow:auto}
small,p{font-size:13px;color:var(--muted);line-height:1.6;font-weight:400}
h4{margin:16px 0 10px;padding-top:12px;border-top:1px solid var(--border)}
.row,.pick,.keys{display:flex;align-items:center;gap:8px;flex-wrap:wrap;margin:8px 0}
.pick select,.pick input{flex:1;min-width:136px}
.row select{width:48%}
.row b,.row div{margin-right:auto;overflow-wrap:anywhere}
.keys label{display:flex;gap:6px;align-items:center;flex-direction:row;margin:4px}
section{background:var(--wash)}
[role=alert]{color:#a33b04}
</style>

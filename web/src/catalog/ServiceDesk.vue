<script setup lang="ts">
import { computed, ref, watch, onMounted, onUnmounted } from 'vue'
import { api, ApiError } from '../sales'
import type { Directory } from '../data'
import QualityEditor from './QualityEditor.vue'
import QualityEvidence from './QualityEvidence.vue'
import { describe, validPolicy, type Policy, type Evidence } from './quality'

const props = defineProps<{ directory:Directory }>()
const emit = defineEmits<{revoked:[]}>()
const labels = {REVIEW:'待复核',READY:'已启用',WAITING:'等待上游',RUNNING:'运行中',RETRY:'等待重试',QUALITY:'质量拦截',BLOCKED:'已阻断',PAUSED:'已撤销'}
type Phase=keyof typeof labels
type Plan={ id:string; version:number; name:string; phase:Phase; policy:Policy; quality?:Evidence; upstream?:string; applicant:number; reviewer?:number;
  regions:string[]; channels:string[]; fields:string[]; next?:string; success?:string; acknowledged?:string; acknowledgedBy?:number; message:string; failures:number }
type Row={ ref:string; revision:number; plan:Plan; approve:boolean; control:boolean }
type Event={ time:string; actor:number; phase:Phase; message:string; quality?:Evidence }
type Health={alerts:number;access:{state:'VALID'|'STALE'|'MISSING'|'DENIED';checked?:string;permitted:boolean;review:boolean;otherReviewer:boolean}}
const health=ref<Health>()
const accessLabels={VALID:'已核验',STALE:'授权信息已过期',MISSING:'未连接授权服务',DENIED:'当前身份不可用于后台调度'}
let runId=0, timer:number|undefined
async function monitor(){
  const request=++runId
  try{
    const status=await api<Health>('data/accelerate',{action:'serviceStatus',version:0})
    if(request===runId)health.value=status
  }catch(e){
    if(request!==runId)return
    health.value=undefined
    if(e instanceof ApiError&&[401,403].includes(e.status))emit('revoked')
  }
}
onMounted(()=>{
  monitor()
  timer=window.setInterval(()=>{if(!busy.value&&!document.hidden)monitor()},30000)
})
onUnmounted(()=>{runId++;window.clearInterval(timer)})
const defaults=():Policy=>({ minutes:30,days:1,dateField:null,minRows:1,uniqueField:null,required:[],quality:null })
const draft=ref(defaults()), target=ref(''), parent=ref<string|null>(null)
const rows=ref<Row[]>([]), history=ref<Event[]>([]), inspected=ref('')
const expanded=ref(false), busy=ref(false), error=ref(''), editing=ref(false)
const available=computed(()=>Object.entries(props.directory.modelDefinitions).filter(([key,m])=>
  m.source!=='ledger' && !rows.value.some(r=>r.ref===key && !['PAUSED','BLOCKED'].includes(r.plan.phase))))
const model=computed(()=>props.directory.modelDefinitions[target.value])
const dates=computed(()=>model.value?.fields.filter(f=>f.role==='TIME' && f.type.toUpperCase()==='DATE' &&
  !model.value.relatedFields?.[f.key] && !model.value.join?.extra?.some(a=>Object.hasOwn(a.outputs,f.key)))??[])
const parents=computed(()=>rows.value.filter(r=>r.ref!==target.value && ['READY','WAITING','RETRY','RUNNING'].includes(r.plan.phase)))
const stamp=(s?:string)=>s?new Date(s).toLocaleString('zh-CN',{hour12:false}):'—'
const title=(key:string)=>rows.value.find(r=>r.ref===key)?.plan.name??key
function reset(){
  draft.value=defaults()
  parent.value=null
}
watch(target,reset)
async function act(action:string,row?:Row) {
  if(busy.value) return
  if(action==='servicePause'&&!window.confirm('撤销后停止使用该服务快照，重新启用需要再次复核。')) return
  if(action==='serviceApprove'&&!window.confirm('已核对字段、数据范围与刷新规则，批准后台持续运行？')) return
  busy.value=true
  error.value=''
  inspected.value=''
  try {
    if(action==='serviceHistory' && row){
      history.value=await api<Event[]>('data/accelerate',{ action,id:row.plan.id,version:row.plan.version,revision:row.revision })
      inspected.value=row.ref
      return
    }
    if(action!=='serviceList'){
      const [id,v]=(row?.ref??target.value).split('@')
      await api('data/accelerate',{action,id,version:Number(v),revision:row?.revision??rows.value.find(r=>r.ref===target.value)?.revision??0,
        ...(action==='serviceSubmit'?{policy:draft.value,upstream:parent.value}:{})})
      editing.value=false
      target.value=''
      reset()
    }
    rows.value=await api<Row[]>('data/accelerate',{ action:'serviceList',version:0 })
    await monitor()
  } catch(e) {
    const code=e instanceof ApiError?e.status:0
    if(code===403||code===401){rows.value=[];emit('revoked');return}
    error.value=code===409?'任务已变化，请刷新任务。':code===400?'请检查时间字段、质量规则和循环依赖。':'未能完成操作，请刷新任务核实状态。'
  } finally {busy.value=false}
}
watch(expanded,v=>{if(v) act('serviceList')})
</script>

<template>
  <section class="service-desk" aria-label="后台调度">
    <div class="toolrow">
      <button :aria-expanded="expanded" @click="expanded=!expanded">{{expanded?'收起后台调度':'后台调度'}}</button>
      <span>双人复核后按版本定时刷新，不依赖在线会话</span>
      <button v-if="health?.alerts" class="warn" aria-live="polite" @click="expanded?act('serviceList'):expanded=true">{{health.alerts}} 项告警待确认</button>
      <span v-if="health&&!health.access.permitted" class="warn">{{accessLabels[health.access.state]}}</span>
      <template v-if="expanded">
        <button :disabled="busy" @click="act('serviceList')">刷新任务</button>
        <button class="primary" :disabled="busy||!available.length" @click="editing=!editing">{{editing?'取消申请':'新建服务任务'}}</button>
      </template>
    </div>
    <template v-if="expanded">
      <div class="authority" aria-label="StaffOS 调度授权">
        <template v-if="health"><b>StaffOS · {{accessLabels[health.access.state]}}</b> · {{stamp(health.access.checked)}}
          <p v-if="!health.access.permitted" class="warn">暂不能提交或批准任务。请核对平台许可、初始化名单和授权同步状态。</p>
          <p v-else-if="!health.access.otherReviewer" class="warn">当前没有另一位可复核的发布人。可查看和填写申请，暂不能提交。</p>
          <p v-else>已具备独立复核条件。调岗、撤权或授权信息超时后会阻止任务取数。</p>
        </template>
        <span v-else>尚未核实调度权限，请刷新任务。</span>
      </div>
      <p v-if="error" role="alert">{{error}}</p>
      <p v-if="busy" role="status">正在处理…</p>
      <fieldset v-if="editing" :disabled="busy">
        <legend>申请后台刷新</legend>
        <div class="options">
          <label>数据集版本<select v-model="target"><option value="">选择已发布模型</option>
            <option v-for="[key,m] in available" :key="key" :value="key">{{m.name}} v{{key.split('@')[1]}}</option></select></label>
          <label>执行间隔<select v-model="draft.minutes"><option v-for="m in [5,15,30]" :key="m" :value="m">每 {{m}} 分钟</option></select></label>
          <label>依赖任务<select v-model="parent"><option :value="null">无上游</option>
            <option v-for="r in parents" :key="r.ref" :value="r.ref">{{r.plan.name}} v{{r.plan.version}}</option></select></label>
          <label>刷新方式<select v-model="draft.dateField"><option :value="null">全量刷新</option>
            <option v-for="f in dates" :key="f.key" :value="f.key">增量 · {{f.name}}</option></select></label>
          <label v-if="draft.dateField">回看天数<input type="number" v-model.number="draft.days" min="1" max="31"/></label>
        </div>
        <QualityEditor v-if="model" v-model="draft" :model="model"/>
        <p>按当前账号的数据范围申请。上游产生新批次后才能执行依赖任务。服务快照仅供版本、行列范围一致且具备预览和加速权限的用户使用。</p>
        <button class="primary" :disabled="!model||!validPolicy(draft)||!health?.access.permitted||!health.access.otherReviewer" @click="act('serviceSubmit')">提交服务任务</button>
      </fieldset>
      <p v-if="!busy&&!rows.length&&!error">暂无可见服务任务。个人计划仍在各模型的物化加速中管理。</p>
      <article v-for="r in rows" :key="r.ref">
        <div class="toolrow"><b>{{r.plan.name}} v{{r.plan.version}}</b>
          <span :class="{warn:['RETRY','BLOCKED','QUALITY'].includes(r.plan.phase)}">{{labels[r.plan.phase]}}</span>
          <span>每 {{r.plan.policy.minutes}} 分钟 · {{r.plan.upstream?'依赖 '+title(r.plan.upstream):'独立执行'}}</span>
          <button :disabled="busy" @click="act('serviceHistory',r)">执行与审批记录</button>
        </div>
        <p>{{r.plan.message}} · 上次成功 {{stamp(r.plan.success)}} · 下次执行 {{stamp(r.plan.next)}}</p>
        <QualityEvidence v-if="r.plan.quality && (r.plan.phase==='QUALITY'||r.plan.phase==='READY')" :report="r.plan.quality" :model="directory.modelDefinitions[r.ref]"/>
        <div v-if="['BLOCKED','RETRY','QUALITY'].includes(r.plan.phase)" class="incident">
          <b>{{r.plan.phase==='BLOCKED'?'需修复并重新复核':r.plan.phase==='QUALITY'?'请修复数据并人工重跑':'系统将自动重试'}} · {{r.plan.failures}} 次异常</b>
          <p v-if="r.plan.acknowledged">由 {{r.plan.acknowledgedBy}} 在 {{stamp(r.plan.acknowledged)}} 确认</p>
          <button v-else-if="r.control" :disabled="busy" @click="act('serviceAcknowledge',r)">确认告警</button>
          <p v-if="r.plan.phase==='QUALITY'">未替换快照。已通过检查的上一批仍受有效期和授权约束。变更规则需撤销后重新申请。</p>
          <p>确认仅记录处理人，不会恢复任务或改变重试时间。</p>
        </div>
        <details :open="r.plan.phase==='REVIEW'">
          <summary>范围与质量规则 · 申请人 {{r.plan.applicant}} · 复核人 {{r.plan.reviewer??'—'}}</summary>
          <p>{{r.plan.regions.join('、')}} / {{r.plan.channels.join('、')}} · {{r.plan.fields.join('、')}}</p>
          <p>{{r.plan.policy.dateField?r.plan.policy.dateField+' 回看 '+r.plan.policy.days+' 天':'全量'}} · 至少 {{r.plan.policy.minRows}} 行 · 唯一键 {{r.plan.policy.uniqueField||'无'}} · 必填 {{r.plan.policy.required.join('、')||'无'}}</p>
          <p v-for="item in describe(r.plan.policy,directory.modelDefinitions[r.ref])" :key="item">{{item}}</p>
        </details>
        <div v-if="inspected===r.ref" class="events">
          <div v-for="(h,i) in history" :key="i">
            <p>{{stamp(h.time)}} · {{h.actor===-1?'服务':h.actor}} · {{labels[h.phase]}} · {{h.message}}</p>
            <QualityEvidence v-if="h.quality" :report="h.quality" :model="directory.modelDefinitions[r.ref]" />
          </div>
        </div>
        <div class="toolrow">
          <button v-if="r.approve&&r.plan.phase==='REVIEW'" class="primary" :disabled="busy||!health?.access.review" @click="act('serviceApprove',r)">复核并启用</button>
          <button v-if="r.control&&['READY','RETRY','WAITING','QUALITY'].includes(r.plan.phase)" :disabled="busy" @click="act('serviceRun',r)">{{r.plan.phase==='QUALITY'?'修复后重跑':'立即执行'}}</button>
          <button v-if="r.control&&r.plan.phase!=='PAUSED'" :disabled="busy" @click="act('servicePause',r)">撤销任务</button>
        </div>
      </article>
    </template>
  </section>
</template>
<style scoped>
.authority,.incident{padding:10px 14px;background:#f0f7f6;border-left:3px solid #368974;margin-block:12px;line-height:1.6}
.incident{background:#fff6e8;border-color:#b15c13;color:#84390a}
.incident button{margin-left:14px}
.service-desk { border:1px solid var(--border); background:var(--paper); padding:14px; margin-block:14px; border-radius:10px; font-size:13px; overflow-wrap:anywhere; color:#435d71 }
.toolrow { display:flex; align-items:center; flex-wrap:wrap; gap:10px }
fieldset,article { margin:14px 0 0; padding:14px 0 0; border:none; border-top:1px solid var(--border); min-width:0 }
.options { display:grid; grid-template-columns:repeat(auto-fit,minmax(180px,1fr)); gap:12px }
.options label { display:grid; gap:5px; min-width:0 }
.options select,.options input { width:100%; min-width:0 }
.toolrow label { display:flex; align-items:center; gap:5px }
summary { cursor:pointer; color:#075e51 }
details { margin-block:12px }
.warn,[role=alert] { color:#a4410c }
.events { max-height:210px; overflow:auto; padding-left:12px; border-left:2px solid #77a993 }
</style>

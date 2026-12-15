<script setup lang="ts">
import {computed,ref,watch} from 'vue'
import {api,ApiError} from '../sales'
import {roles,type Asset,type Dataset,type Directory,type Field,type ModelImpact,type Rollback} from '../data'
type Column={key:string;change:string;before?:Field;after?:Field;metrics:string[]}
type Receipt={version:number;request:Rollback;reviewer:number;at:string}
type Analysis={current:number;target?:number;columns:Column[];changes:string[];impact:ModelImpact;scheduled:boolean;metrics:string[];history:Receipt[]}
type Observed={rows:number;sums:Record<string,string>;missing:Record<string,number>;at:string}
type Trial={before:Observed;after:Observed}
const props=defineProps<{item:Asset<Dataset>;directory:Directory;target?:number;review?:boolean;blocked?:boolean}>()
const emit=defineEmits<{done:[message:string];revoked:[]}>()
const analysis=ref<Analysis>(),trial=ref<Trial>(),reason=ref(''),error=ref(''),busy=ref(false)
const isolate=ref(false),confirm=ref(false),onlyChanged=ref(false)
const current=computed(()=>props.item.body.version)
const title=computed(()=>props.target?'v'+props.target:'待发布草稿')
const columns=computed(()=>analysis.value?.columns.filter(c=>!onlyChanged.value||c.change!=='相同')??[])
const canReturn=computed(()=>props.directory.canManage&&props.directory.canRollback&&!props.review&&props.target&&props.target<current.value&&!props.blocked)
function field(f?:Field){return f?[f.name,roles[f.role],f.type,f.description].filter(Boolean).join(' · '):'无'}
function stats(o:Observed,k?:string){
  if(!k||o.missing[k]===undefined)return '无'
  return '空值 '+o.missing[k]+(o.sums[k]!==undefined?' · 合计 '+o.sums[k]:'')
}
let serial=0
watch(()=>[props.item.id,props.item.revision,props.target],()=>{
  serial++
  busy.value=false
  analysis.value=trial.value=undefined
  reason.value=error.value=''
  isolate.value=confirm.value=onlyChanged.value=false
})
watch([reason,isolate],()=>{confirm.value=false})
async function run(action:'compareVersions'|'trialVersions'|'requestRollback'){
  if(busy.value)return
  const id=++serial
  error.value=''
  busy.value=true
  const base={id:props.item.id,revision:props.item.revision,version:props.target,action}
  const route=props.review?'data/publish':'data/manage'
  try{
    if(action==='requestRollback'){
      if(!canReturn.value||!confirm.value||!reason.value.trim())return
      await api(route,{...base,rollback:{reason:reason.value.trim(),isolate:isolate.value}})
      if(serial===id)emit('done','回滚申请已送审，当前版本继续生效。')
    }else if(action==='compareVersions'){
      trial.value=analysis.value=undefined
      confirm.value=false
      const next=await api<Analysis>(route,base)
      if(serial===id)analysis.value=next
    }else{
      trial.value=undefined
      const next=await api<Trial>(route,base)
      if(serial===id)trial.value=next
    }
  }catch(e){
    if(id!==serial)return
    const code=e instanceof ApiError?e.status:0
    if(code===401)emit('revoked')
    else error.value=code===409?'版本、依赖或草稿有变化，请刷新后重新预演。':code===403?'权限或版本已失效，请刷新确认。':'操作未完成，请检查源数据和处理规则。'
  }finally{if(id===serial)busy.value=false}
}
</script>
<template>
  <section class="gate" aria-label="版本变更预演">
    <div class="bar">
      <button :disabled="busy" @click="run('compareVersions')">{{analysis?'刷新影响':'变更影响预演'}}</button>
      <span>当前 v{{current}} → {{title}}</span>
      <button v-if="analysis&&directory.canProfile" :disabled="busy" @click="run('trialVersions')">两版数据试算</button>
    </div>
    <p v-if="busy" role="status">正在核对版本与依赖…</p>
    <p v-if="error" role="alert">{{error}}</p>
    <template v-if="analysis">
      <p class="notice">当前版本关联 {{analysis.impact.metrics}} 项指标、{{analysis.impact.studies}} 份分析、{{analysis.impact.boards}} 张看板、{{analysis.impact.subscriptions}} 个订阅、{{analysis.impact.policies}} 条授权{{analysis.scheduled?'，另有后台任务':''}}。新发布不会迁移上述引用。</p>
      <p v-if="analysis.metrics.length">关联指标 · {{analysis.metrics.join('、')}}</p>
      <p>{{analysis.changes.join(' / ')||'来源、粒度、关系和处理规则一致'}}</p>
      <p v-if="trial" class="sample">当前 {{trial.before.rows}} 行 → 候选 {{trial.after.rows}} 行。按本人权限先后直读，合计为度量列求和，未还原历史数据。<br/>
        {{new Date(trial.before.at).toLocaleString('zh-CN')}} 至 {{new Date(trial.after.at).toLocaleString('zh-CN')}}</p>
      <label><input type="checkbox" v-model="onlyChanged" /> 只看字段定义变化</label>
      <div class="table">
        <table>
          <thead><tr><th>字段与影响</th><th>当前 v{{current}}</th><th>{{title}}</th></tr></thead>
          <tbody>
            <tr v-for="c in columns" :key="[c.before?.key,c.after?.key].join('/')">
              <td><b :class="{risk:c.change!=='相同'}">{{c.key}}<template v-if="c.before&&c.after&&c.before.key!==c.after.key"> → {{c.after.key}}</template> · {{c.change}}</b><p v-if="c.metrics.length">{{c.metrics.join('、')}}</p></td>
              <td>{{field(c.before)}}<p v-if="trial">{{stats(trial.before,c.before?.key)}}</p></td>
              <td>{{field(c.after)}}<p v-if="trial">{{stats(trial.after,c.after?.key)}}</p></td>
            </tr>
          </tbody>
        </table>
        <p v-if="!columns.length">没有匹配的字段变化。</p>
      </div>
      <details v-if="canReturn" class="request">
        <summary>申请回滚至 {{title}} 的定义</summary>
        <p>复核通过后发布为 v{{current+1}}。新版本需单独授权，旧记录和审计保留。</p>
        <label>回滚原因<input v-model="reason" maxlength="64" placeholder="说明故障、范围及恢复依据" /></label>
        <label><input type="checkbox" v-model="isolate" /> 同时停用当前 v{{current}}</label>
        <p v-if="isolate" class="risk">停用会中断所有仍使用 v{{current}} 的授权、指标、作品和任务，需另行处理。</p>
        <label><input type="checkbox" v-model="confirm" /> 已核对影响，{{isolate?'同时停用':'保留'}} v{{current}}</label>
        <button class="primary" :disabled="busy||!reason.trim()||!confirm" @click="run('requestRollback')">提交回滚复核</button>
      </details>
      <details v-if="analysis.history.length">
        <summary>最近回滚记录</summary>
        <p v-for="r in analysis.history" :key="r.version">{{new Date(r.at).toLocaleString('zh-CN')}} · v{{r.request.from}} 恢复 v{{r.request.target}} 定义为 v{{r.version}}，{{r.request.isolate?'停用':'保留'}}原版。{{r.request.reason}} · {{r.request.applicant}} 申请 / {{r.reviewer}} 复核</p>
      </details>
    </template>
  </section>
</template>
<style scoped>
.gate{font-size:13px;overflow-wrap:anywhere;color:#244553;margin-top:14px}
.bar,label{display:flex;align-items:center;gap:8px;flex-wrap:wrap}
.bar span{margin-right:auto}
.notice,.sample{padding:10px 12px;background:var(--wash);line-height:1.75;border-left:3px solid #61998f}
.gate .sample{display:block;border-radius:4px;background:#e1f3ed}
.gate label{display:flex;flex-direction:row;align-items:center;justify-content:flex-start}
.gate label input[type=checkbox]{width:16px;height:16px;flex:0 0 auto;margin:0;accent-color:#0b715e}
.gate label input:not([type=checkbox]){flex:1;min-width:180px}
.gate .bar{margin-bottom:12px}
.gate p:not(.notice,.sample){margin:7px 0}
.table{max-height:320px;overflow:auto}
.table td,.table th{font-size:13px;padding:10px;white-space:normal;min-width:125px}
th{position:sticky;top:0;background:#eff5f7}
td p{color:#526d77;margin:4px 0}
.risk,[role=alert]{color:#a13b03}
.request{border:1px solid var(--border);border-radius:8px;padding:12px;background:#fff}
label,details{margin:12px 0}
summary{cursor:pointer;font-weight:600}
</style>

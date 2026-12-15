<script setup lang="ts">
import {computed,ref,watch} from 'vue'
import {api,ApiError} from '../sales'
import type {Asset} from '../data'
import {key,type Draft,type Library,type Release,type VersionImpact} from '../metrics'

const props=defineProps<{item:Asset<Draft>; library:Library; busy:boolean; formula:(spec:Release['spec'])=>string}>()
const emit=defineEmits<{restore:[version:number]; isolated:[]; revoked:[]}>()
const history=computed(()=>props.library.history.filter(r=>r.code===props.item.id).sort((a,b)=>b.version-a.version))
const current=computed(()=>props.item.body.active?.version)
const version=ref(0),reason=ref(''),notice=ref(''),pending=ref(false),confirmed=ref(false)
const selected=computed(()=>history.value.find(r=>r.version===version.value))
interface Preview {impact:VersionImpact; proof?:string}
const preview=ref<Preview>()
const cause=computed(()=>selected.value?props.library.isolated?.[key(selected.value)]:undefined)
function state(r:Release){
  const k=key(r)
  if(props.library.isolated?.[k])return '已隔离'
  if(props.library.unavailable?.includes(k))return '依赖不可用'
  if(current.value===r.version)return '当前版本'
  if(props.library.retained?.some(x=>key(x)===k))return '保留供旧作品使用'
  return '历史记录'
}
let serial=0
function clear(){
  serial++
  version.value=0
  preview.value=undefined
  notice.value=reason.value=''
  confirmed.value=pending.value=false
}
watch(()=>[props.item.id,props.item.revision],clear)
watch(reason,()=>confirmed.value=false)
async function inspect(r:Release){
  clear()
  const n=serial
  version.value=r.version
  pending.value=true
  try{
    const request={id:props.item.id,revision:props.item.revision,action:'versionImpact',target:{version:r.version}}
    const result=await api<Preview>(props.library.review?'metrics/review':'metrics/edit',request)
    if(serial===n)preview.value=result
  }catch(e){if(serial===n)failed(e)}
  finally{if(serial===n)pending.value=false}
}
function failed(e:unknown){
  const s=e instanceof ApiError?e.status:0
  if(s===401||s===403)emit('revoked')
  else notice.value=s===409?'引用、修订或试算时效发生变化，请重新核对。':'操作失败，请刷新后核对版本状态。'
}
async function isolate(){
  const proof=preview.value?.proof
  if(!proof||!confirmed.value||!reason.value.trim()||pending.value||props.busy)return
  pending.value=true
  try{
    await api('metrics/review',{id:props.item.id,revision:props.item.revision,action:'isolateVersion',
      target:{version:version.value,proof},evidence:reason.value.trim()})
    emit('isolated')
  }catch(e){
    preview.value=undefined
    failed(e)
  }finally{pending.value=false}
}
</script>
<template>
  <section class="history" aria-label="发布版本与影响" v-if="history.length">
    <h3>发布版本与影响</h3>
    <p>新版本获批后，原口径仍可由旧作品按原授权使用。恢复会提交新版本复核，不会解除隔离。</p>
    <article v-for="r in history" :key="key(r)">
      <div class="heading">
        <b>{{r.spec.name}} · v{{r.version}}</b>
        <span :class="{warning:library.unavailable?.includes(key(r))||library.isolated?.[key(r)]}">{{state(r)}}</span>
      </div>
      <p>{{formula(r.spec)}} · {{r.spec.unit}} · 模型 v{{r.spec.version}}</p>
      <p>复核人 {{r.reviewer}} · {{r.evidence}}</p>
      <div class="line-actions">
        <button type="button" :disabled="pending||busy" @click="inspect(r)">
          {{version===r.version?'刷新影响':'查看影响'}} · v{{r.version}}
        </button>
        <button type="button" v-if="library.edit&&!item.body.pending" :disabled="pending||busy" @click="emit('restore',r.version)">申请恢复</button>
      </div>
      <div v-if="r.version===version" class="effect" aria-live="polite">
        <p v-if="notice" role="alert">{{notice}}</p>
        <p v-if="pending">正在检查版本与引用…</p>
        <p v-if="cause" class="warning">隔离人 {{cause.reviewer}} · {{new Date(cause.at).toLocaleString('zh-CN')}} · {{cause.reason}}</p>
        <template v-if="preview">
          <dl>
            <div><dt>上层版本</dt><dd>{{preview.impact.dependentVersions}}</dd></div>
            <div><dt>分析</dt><dd>{{preview.impact.studies}}</dd></div>
            <div><dt>看板</dt><dd>{{preview.impact.boards}}</dd></div>
            <div><dt>订阅</dt><dd>{{preview.impact.subscriptions}}</dd></div>
            <div><dt>指引</dt><dd>{{preview.impact.guides}}</dd></div>
          </dl>
          <p>包括直接和间接引用，按登记对象去重。含历史定义，不含临时查询和会话记录。</p>
          <details v-if="library.review&&preview.proof&&!cause">
            <summary>隔离故障版本 v{{version}}</summary>
            <p class="warning">这个版本及依赖它的公式、作品和追问将停止取数。即使重新发布，也需要逐项迁移引用。当前表单未保存的修改会丢失。</p>
            <label>隔离原因<textarea v-model="reason" maxlength="300" rows="2" :disabled="pending||busy" /></label>
            <label><input type="checkbox" v-model="confirmed" :disabled="pending||busy"/> 已核实影响，停止 v{{version}} 的取数</label>
            <button type="button" class="warning" :disabled="pending||busy||!confirmed||!reason.trim()" @click="isolate">确认隔离 v{{version}}</button>
          </details>
        </template>
      </div>
    </article>
  </section>
</template>
<style scoped>
.history{margin-top:22px;font-size:14px;line-height:1.6;min-width:0;overflow-wrap:anywhere}
h3{font-size:16px;margin:0}
p{margin:6px 0;line-height:1.6}
article{border-top:1px solid var(--border);padding:14px 0}
.heading,.line-actions{display:flex;align-items:center;gap:8px;flex-wrap:wrap}
.heading{justify-content:space-between}
.heading span{color:var(--accent);font-size:13px}
.line-actions{margin-top:12px}
.effect{margin-top:10px;padding:12px 14px;border-radius:6px;background:var(--wash)}
dl{display:grid;grid-template-columns:repeat(auto-fit,minmax(70px,1fr));gap:8px;margin:0}
dt{font-size:12px;color:var(--muted)}
dd{font-size:19px;font-weight:650;margin:0;font-variant-numeric:tabular-nums}
label,textarea{display:block;margin-block:10px}
textarea{width:100%;resize:vertical;min-height:60px;background:transparent;color:inherit;border:1px solid var(--border);padding:8px}
details{padding-top:8px}
summary{cursor:pointer}
.history .warning,[role=alert],summary{color:#9c391c}
:global(.dark) .history .warning,:global(.dark) summary{color:#ffbe9d}
</style>

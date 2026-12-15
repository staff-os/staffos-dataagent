<script setup lang="ts">
import {ref,watch} from 'vue'
import {api,ApiError} from '../sales'
import {key,type Assessment,type Library,type Spec} from '../metrics'

const props=defineProps<{spec:Spec; id?:string; revision:number; review:boolean; library:Library}>()
const emit=defineEmits<{checked:[result?:Assessment]; revoked:[]}>()
const result=ref<Assessment>(),error=ref(''),busy=ref(false)
const section=ref<HTMLElement>()
let serial=0
function definition(code:string){
  return props.library.current.find(r=>key(r)===code)?.spec
}
async function inspect(){
  const request=++serial
  error.value=''
  busy.value=true
  result.value=undefined
  emit('checked')
  const body={id:props.id,revision:props.revision,action:'diagnose'}
  try{
    const report=props.review
      ? await api<Assessment>('metrics/review',body)
      : await api<Assessment>('metrics/edit',{...body,spec:props.spec})
    if(request!==serial)return
    result.value=report
    emit('checked',report)
    return report
  }catch(e){
    if(request!==serial)return
    const status=e instanceof ApiError?e.status:0
    if(status===401||status===403)emit('revoked')
    else error.value=status===400?'请填全名称、口径和单位，核对字段、公式及两侧单位。'
      :status===409?'版本或草稿已变化，请重新进入指标中心。':'诊断暂时不可用，请重试。'
  }finally{
    if(request===serial)busy.value=false
  }
}
watch(()=>[props.id,props.revision,props.spec,props.review],()=>{
  serial++
  result.value=undefined
  error.value=''
  busy.value=false
  emit('checked')
  if(props.review&&props.library.review)void inspect()
},{deep:true,immediate:true})
async function beforeSubmit(){
  const r=await inspect()
  if(!r||r.conflicts.length||r.equivalent.length) {
    section.value?.scrollIntoView({block:'nearest'})
    return false
  }
  return true
}
defineExpose({beforeSubmit,inspect})
</script>
<template>
  <section ref="section" class="diagnosis" aria-label="指标口径诊断" :aria-busy="busy">
    <div class="assess-head">
      <b>口径诊断</b>
      <button type="button" :disabled="busy" @click="inspect">{{busy?'正在核对…':result?'重新诊断':'检查计算口径'}}</button>
    </div>
    <p v-if="error" role="alert">{{error}}</p>
    <div v-else-if="result" aria-live="polite">
      <p>{{result.grain||'模型未标注粒度'}} · 含自身共 {{result.nodes}} 个指标版本</p>
      <dl>
        <dt>{{result.policy.additive?'分组可加':'独立汇总'}}</dt><dd>{{result.policy.aggregation}}</dd>
        <dt>空值规则</dt><dd>{{result.policy.missing}}整个区间无记录时留空。</dd>
      </dl>
      <p v-for="message in result.conflicts" :key="message" class="risk">{{message}}</p>
      <template v-if="result.equivalent.length">
        <p class="risk">已有相同计算口径，请复用下列指标。可保留草稿试算，重复口径无法批准发布。</p>
        <details v-for="m in result.equivalent" :key="m.key">
          <summary>{{m.name}} · v{{m.key.split('@').at(-1)}} · {{m.unit}}</summary>
          <p>{{definition(m.key)?.meaning}}</p>
          <p v-if="definition(m.key)?.aliases.length">同义词 · {{definition(m.key)?.aliases.join('、')}}</p>
        </details>
      </template>
      <p v-for="pin in result.pinned" :key="pin" class="risk">沿用历史版本 · {{pin}}</p>
      <p v-for="issue in result.issues" :key="issue" class="risk">{{issue}}</p>
      <p v-if="!result.equivalent.length&&!result.conflicts.length" class="ok">同一模型版本内未发现名称或直接公式重复。</p>
    </div>
    <p v-else>检查名称、已发布口径、引用版本和汇总规则。诊断不查询业务明细。</p>
  </section>
</template>
<style scoped>
.diagnosis{background:var(--wash);border:1px solid var(--border);border-radius:8px;padding:14px 16px;margin:16px 0;overflow-wrap:anywhere;font-size:14px;line-height:1.65}
.assess-head{display:flex;align-items:center;justify-content:space-between;gap:8px;flex-wrap:wrap}
.assess-head b{font-size:15px}
p{margin:8px 0 0;line-height:1.65}
dl{display:grid;grid-template-columns:5em minmax(0,1fr);gap:8px 10px;margin:12px 0}
dd{margin:0}
dt{font-weight:600}
summary{cursor:pointer;color:var(--accent)}
details{margin-top:8px;padding:6px 10px;background:var(--paper,white);border:1px solid var(--border);border-radius:5px}
.diagnosis p.risk,.diagnosis p[role=alert]{color:#8a3d0b;border-left:3px solid #d48b51;padding:5px 10px;background:#fff6e9}
.diagnosis p.ok{color:var(--accent)}
:global(.dark) .diagnosis p.risk,:global(.dark) .diagnosis p[role=alert]{color:#ffd5ac;background:#433120}
:global(.dark) .diagnosis details{background:#202822}
</style>

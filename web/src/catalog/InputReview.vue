<script setup lang="ts">
import {computed, onMounted, ref} from 'vue'
import {api, ApiError} from '../sales'

interface Input {
  kind:'MAIN'|'JOIN'|'APPEND'; position:number; sourceId:string; sourceName:string; view:string
  columns:{key:string;header?:string;uses:string[]}[]
}
interface Comparison { before:Input[]; after:Input[] }
const props=defineProps<{id:string;revision:number}>()
const emit=defineEmits<{revoked:[]}>()
const result=ref<Comparison>(), error=ref('')
const names={MAIN:'主表',JOIN:'维表',APPEND:'追加表'}
const differences=computed(()=>{
  const old=result.value?.before??[], fresh=result.value?.after??[]
  const pos=(p:Input)=>p.kind+'-'+p.position
  const slots=new Set([...old,...fresh].map(pos))
  return [...slots].map(k=>({key:k,before:old.find(x=>pos(x)===k),after:fresh.find(x=>pos(x)===k)}))
    .filter(r=>JSON.stringify(r.before)!==JSON.stringify(r.after))
})
function name(p:Input) { return names[p.kind]+(p.position||'')+' · '+p.sourceName+' / '+p.view }
async function load() {
  error.value=''
  try {
    result.value=await api<Comparison>('data/publish',{action:'reviewInputs',...props})
  } catch(e) {
    if (e instanceof ApiError && [401,403].includes(e.status)) emit('revoked')
    else error.value='当前无法核对来源，请刷新草稿后重试。'
  }
}
onMounted(load)
</script>
<template>
  <section aria-label="来源对照" class="input-review">
    <b>来源对照</b>
    <p v-if="error" role="alert">{{error}}</p>
    <p v-else-if="!result">正在核对来源…</p>
    <p v-else-if="!differences.length">与上一发布版的连接、视图和输入列一致。</p>
    <div v-for="item in differences" :key="item.key" class="compare">
      <div v-for="(side,i) in [item.before,item.after]" :key="i">
        <small>{{i?'拟发布':'原版本'}}</small>
        <template v-if="side">
          <b>{{name(side)}}</b>
          <small v-if="item.before&&item.after&&item.before.sourceName===item.after.sourceName&&item.before.sourceId!==item.after.sourceId">连接标识 {{side.sourceId}}</small>
          <p v-for="c in side.columns" :key="c.key">{{c.header?c.header+' · ':''}}{{c.key}} → {{c.uses.join('、')}}</p>
        </template>
        <p v-else>{{i?'已移除':'未使用'}}</p>
      </div>
    </div>
  </section>
</template>
<style scoped>
.input-review{min-width:0;font-size:14px}
.compare{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:10px;margin-top:8px}
.compare div{padding:10px;border:1px solid var(--border);border-radius:6px;overflow-wrap:anywhere;max-height:280px;overflow:auto}
.compare div:last-child{background:var(--wash)}
small,b{display:block;margin-bottom:5px}
small{color:var(--muted)}
p{line-height:1.6;margin-block:4px}
@media(max-width:520px){.compare{grid-template-columns:1fr}}
</style>

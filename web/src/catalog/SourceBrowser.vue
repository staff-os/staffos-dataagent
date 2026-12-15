<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { api, ApiError } from '../sales'
import type { Directory, ModelStart, Asset, Source } from '../data'

type Column = { name:string; type?:string; previous?:string; change:string
  uses:{ model:string; version:string; purpose:string; metrics:string[] }[] }
type View = { source:string; view:string; synced?:string; stale:boolean; columns:Column[] }
type Inventory = { views:View[]; metricsVisible:boolean }
const props = defineProps<{ directory:Directory; items:Asset<Source>[]; busy:boolean }>()
const emit = defineEmits<{ open:[item:Asset<Source>]; create:[model:ModelStart]; revoked:[] }>()
const expanded=ref(false), waiting=ref(false), issue=ref('')
const search=ref(''), mode=ref(''), page=ref(0), selected=ref('')
const data=ref<Inventory>()
const sources=computed(()=>new Map(props.items.map(s=>[s.id,s])))
const schema=(id:string)=>props.directory.bindings.find(b=>b.key===sources.value.get(id)?.body.binding)?.schema
const term=computed(()=>search.value.trim().toLowerCase())
const results=computed(()=>(data.value?.views??[]).flatMap(v=>{
  const src=sources.value.get(v.source)
  if (!src) return []
  const match=[src.body.name,schema(v.source),v.view].join(' ').toLowerCase().includes(term.value)
  const fields=v.columns.filter(c=>(mode.value!=='changed'||c.change) && (mode.value!=='used'||c.uses.length)
    && (match||[c.name,c.type,...c.uses.flatMap(u=>[u.model,u.purpose,...u.metrics])].join(' ').toLowerCase().includes(term.value)))
  if ((!match||mode.value)&&!fields.length) return []
  return [{...v, src,fields, key:v.source+'/'+v.view}]
}))
const current=computed(()=>results.value.find(v=>v.key===selected.value)??results.value[page.value*8])
const chunk=computed(()=>results.value.slice(page.value*8,page.value*8+8))
watch(results,()=>{page.value=0;selected.value=''})
let serial=0
async function load() {
  const id=++serial
  waiting.value=true
  issue.value=''
  data.value=undefined
  try {
    const response=await api<Inventory>('data/manage',{action:'inventory',revision:0})
    if (serial===id) data.value=response
  } catch(e) {
    if (e instanceof ApiError && [401,403].includes(e.status)) emit('revoked')
    else issue.value='无法加载目录，请刷新重试。'
  } finally {
    if (serial===id) waiting.value=false
  }
}
watch([expanded,()=>props.directory],()=>{if(expanded.value) load()})
</script>

<template>
  <section class="browser" aria-label="视图目录">
    <div class="tools">
      <button :aria-expanded="expanded" @click="expanded=!expanded">{{ expanded ? '收起视图目录' : '浏览视图与字段' }}</button>
      <span>使用巡检清单查看字段和下游影响</span>
      <button v-if="expanded" :disabled="busy||waiting" @click="load">刷新目录</button>
    </div>
    <p v-if="expanded && (waiting||issue)">{{issue||'正在读取目录…'}}</p>
    <template v-if="expanded && data">
      <div class="tools">
        <input type="search" v-model="search" placeholder="搜索视图、字段、模型或指标" aria-label="搜索目录" />
        <select v-model="mode" aria-label="字段范围">
          <option value="">全部字段</option><option value="changed">只看变化</option><option value="used">已有引用</option>
        </select>
        <span>{{results.length}} 个视图</span>
      </div>
      <div v-if="current" class="split">
        <div>
          <button v-for="v in chunk" :key="v.key" class="object" :aria-pressed="v.key===current.key" @click="selected=v.key">
            <small>{{ v.src.body.name }} {{schema(v.source)}}</small>
            <b>{{v.view}}</b>{{v.stale?'巡检异常':!v.synced?'待同步':v.fields.length+' 个字段'}}
          </button>
          <div v-if="results.length>8" class="tools">
            <button :disabled="!page" @click="page--;selected=''">上一页</button>
            {{page+1}} / {{Math.ceil(results.length/8)}}
            <button :disabled="(page+1)*8>=results.length" @click="page++;selected=''">下一页</button>
          </div>
        </div>
        <div class="body">
          <div class="tools">
            <b>{{current.view}}</b>
            <button :disabled="busy" @click="emit('open',current.src)">连接详情</button>
            <button :disabled="busy || current.stale" @click="emit('create',{source:current.source,view:current.view})">以此视图新建模型</button>
          </div>
          <p v-if="current.stale" class="warning">上次检查失败，以下为历史结果。</p>
          <p v-if="!current.synced">请在连接详情立即同步，或用上方巡检批量采集。</p>
          <p v-else>同步于 {{new Date(current.synced).toLocaleString('zh-CN')}} · {{data.metricsVisible?'含可见模型及指标':'当前仅可查看模型'}}</p>
          <article v-for="c in current.fields" :key="c.name">
            <b>{{c.name}}</b>　{{c.previous?c.previous+' → ':''}}{{c.type||'—'}}　<span class="warning">{{c.change}}</span>
            <p v-if="!c.uses.length">暂无可见引用</p>
            <div v-for="(u,i) in c.uses" :key="i" class="use">
              {{u.model}} {{u.version}} · {{u.purpose}}
              <p v-if="u.metrics.length">影响 {{u.metrics.length}} 项指标 · {{u.metrics.join('、')}}</p>
            </div>
          </article>
        </div>
      </div>
      <p v-else>当前筛选下没有匹配的视图或字段。</p>
    </template>
  </section>
</template>

<style scoped>
.browser { border:1px solid var(--border); border-radius:10px; margin:14px 0; padding:12px 16px; font-size:13px; color:#466171; background:var(--paper) }
.tools { display:flex; align-items:center; gap:10px; flex-wrap:wrap }
.tools+.tools { margin-top:12px }
.tools input { width:min(290px,100%) }
.tools select { width:auto }
.split { margin-top:14px; display:grid; grid-template-columns:minmax(180px,30%) minmax(0,1fr); gap:18px; overflow-wrap:anywhere }
button.object { display:block; width:100%; text-align:left; white-space:normal; padding:10px; line-height:1.6; border:none }
.object b { display:block }
.object[aria-pressed=true] { background:#e0f1eb; color:#075d4e }
.body { max-height:450px; overflow:auto; padding:0 12px 8px 0 }
article { border-top:1px solid var(--border); padding:12px 0 }
article b,.tools b { color:#183347 }
p { margin:6px 0 }
.use { margin-top:8px; padding-left:10px; border-left:2px solid #5ba99a }
.warning { color:#9c420c }
@media(max-width:720px){ .split { grid-template-columns:1fr } }
</style>

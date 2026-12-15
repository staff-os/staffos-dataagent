<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { api, ApiError } from '../sales'
import { checkLabels, engineLabels, type Directory, type ConnectionCheck, type Field } from '../data'

type Pick = { binding:string; name:string; drafts:string[]; existing?:string; revision:number }
type Probe = { results:{ binding:string; name:string; views:{name:string; state:ConnectionCheck['state']; fields:Field[]; draft:boolean}[] }[]; proof?:string }
const props = defineProps<{ directory:Directory; disabled:boolean }>()
const emit = defineEmits<{ done:[message:string]; revoked:[] }>()
const dialog = ref<HTMLDialogElement>(), term=ref(''), key=ref('')
const selection=ref<Pick[]>([]), waiting=ref(false), message=ref(''), preview=ref<Probe>()
const choices=computed(()=>props.directory.bindings.map(b=>{
  const all=props.directory.sources.filter(s=>s.body.binding===b.key)
  const saved=all.find(a=>!a.body.disabled)??all[0]
  const registry=b.key!=='ledger'&&!/^(direct_|file_)/.test(b.key)&&['MYSQL','POSTGRESQL','HIVE','CLICKHOUSE'].includes(b.engine)
  const used=new Set(props.directory.datasets.flatMap(m=>[m.body.draft,m.body.published])
    .filter(m=>m&&m.source===saved?.id).map(m=>m!.view))
  return {...b,all,saved,registry,used,available:registry&&(!saved||(!saved.body.disabled&&b.views.some(v=>!used.has(v))))}
}).sort((a,b)=>Number(b.available)-Number(a.available)||a.key.localeCompare(b.key)))
const filtered=computed(()=>choices.value.filter(b=>[b.key,b.schema,...b.views,...b.all.map(s=>s.body.name)].join(' ').toLowerCase().includes(term.value.trim().toLowerCase())))
const focus=computed(()=>filtered.value.find(b=>b.key===key.value)??filtered.value[0])
const picked=computed(()=>selection.value.find(p=>p.binding===focus.value?.key))
const total=computed(()=>selection.value.reduce((n,p)=>n+(choices.value.find(b=>b.key===p.binding)?.views.length??0),0))
const drafts=computed(()=>selection.value.reduce((n,p)=>n+p.drafts.length,0))
const canCheck=computed(()=>selection.value.length>0&&selection.value.length<=8&&total.value<=40&&
  selection.value.every(p=>p.name.trim()&&(!p.existing||p.drafts.length)))
const uses=computed(()=>{
  const b=focus.value
  if (!b) return []
  const ids=new Set(b.all.map(s=>s.id))
  return Object.entries(props.directory.modelDefinitions).filter(([,m])=>ids.has(m.source)||m.join?.source&&ids.has(m.join.source)
    ||m.join?.extra?.some(a=>ids.has(a.source))||m.preparation?.append.some(a=>ids.has(a.source))).map(([ref,m])=>({
    ref,model:m,policies:props.directory.policies.filter(p=>p.body.enabled&&(p.body.datasets.includes(ref)||p.body.modelFields?.[ref]))
  }))
})
function open(){
  term.value=key.value=message.value=''
  selection.value=[]
  preview.value=undefined
  dialog.value?.showModal()
}
function toggle(b:typeof choices.value[number]){
  key.value=b.key
  if(selection.value.some(p=>p.binding===b.key)) selection.value=selection.value.filter(p=>p.binding!==b.key)
  else if (b.available) selection.value.push({binding:b.key,name:b.saved?.body.name??b.key,drafts:[],existing:b.saved?.id,revision:b.saved?.revision??0})
}
watch(selection,()=>{preview.value=undefined;message.value=''}, {deep:true})
watch(()=>props.directory,()=>dialog.value?.close())
async function run(commit:boolean){
  if(waiting.value||!canCheck.value||commit&&!preview.value?.proof) return
  waiting.value=true
  message.value=''
  const batch={ entries:selection.value.map(p=>({...p,name:p.name.trim()})),proof:commit?preview.value?.proof:undefined }
  try {
    if(!commit) {
      preview.value=await api<Probe>('data/manage',{action:'previewIntake',revision:0,batch})
      if(!preview.value.proof) message.value='有视图无法接入，未写入。请返回调整选择或修复授权。'
    } else {
      const done=await api<{connections:number;drafts:number}>('data/manage',{action:'applyIntake',revision:0,batch})
      dialog.value?.close()
      emit('done','已登记 '+done.connections+' 个连接，创建 '+done.drafts+' 个模型草稿。请在数据模型中核对业务粒度。')
    }
  } catch(e) {
    preview.value=undefined
    const status=e instanceof ApiError?e.status:0
    if ([401,403].includes(status)){dialog.value?.close();emit('revoked')}
    else message.value=status===409?'连接名称、已有模型或字段发生变化，请刷新并重新预检。':'无法完成接入，请刷新核对结果后再试。'
  } finally { waiting.value=false }
}
</script>
<template>
  <button :disabled="disabled" @click="open">授权范围与批量接入</button>
  <dialog ref="dialog" class="intake" aria-label="授权范围与批量接入" @cancel="waiting&&$event.preventDefault()">
    <header><h2>{{preview?'确认接入清单':'授权范围与批量接入'}}</h2><button :disabled="waiting" @click="dialog?.close()">关闭</button></header>
    <p v-if="message" role="alert">{{message}}</p>
    <div v-if="!preview" class="layout" :inert="waiting">
      <aside>
        <input v-model="term" type="search" aria-label="检索服务器连接" placeholder="搜索库、视图或连接" />
        <div v-for="b in filtered" :key="b.key" class="item" :class="{active:b===focus}">
          <input v-if="b.available" type="checkbox" :aria-label="'选择连接 '+b.key" :checked="selection.some(p=>p.binding===b.key)" @change="toggle(b)" />
          <button :aria-pressed="b===focus" @click="key=b.key">
            <b>{{b.saved?.body.name??b.key}}</b><small>{{engineLabels[b.engine]}} · {{b.views.length}} 个视图 · {{b.saved?(b.saved.body.disabled?'已停用':'已登记'):'可接入'}}</small>
          </button>
        </div>
        <p v-if="!filtered.length">未找到已授权的连接。</p>
      </aside>
      <main v-if="focus">
        <h3>{{focus.schema||'内置数据'}} <small>{{focus.key}}</small></h3>
        <p>仅显示本租户登记的只读视图。勾选左侧连接后可指定模型草稿，发布仍需复核。</p>
        <label v-if="picked&&!picked.existing">连接名称<input v-model="picked.name" maxlength="64" /></label>
        <h4>只读视图 <small>按租户、区域、渠道过滤</small></h4>
        <div class="line" v-for="v in focus.views" :key="v">
          <code>{{v}}</code>
          <span v-if="focus.used.has(v)">已有主表模型</span>
          <label v-else-if="picked"><input type="checkbox" v-model="picked.drafts" :value="v" :aria-label="'创建草稿 '+v" /> 创建草稿</label>
          <span v-else>{{focus.registry?'服务器授权':'单独管理'}}</span>
        </div>
        <p v-if="picked?.existing&&!picked.drafts.length">连接已登记，请至少选择一个新草稿。</p>
        <h4>已发布模型与扩展授权</h4>
        <p v-if="!uses.length">没有可见的已发布模型。</p>
        <details v-for="m in uses" :key="m.ref">
          <summary>{{m.model.name}} v{{m.ref.split('@')[1]}} · {{m.model.fields.length}} 字段 · {{directory.canAuthorize?m.policies.length+' 项策略':'无策略查看权限'}}</summary>
          <p v-for="p in m.policies" :key="p.id">{{p.body.subject==='USER'?'用户':'组织'}} {{p.body.member}} · {{p.body.regions.join('、')}} / {{p.body.channels.join('、')}} · {{p.body.modelFields?.[m.ref]?.join('、')||'整版'}}</p>
        </details>
        <small>扩展策略按模型版本统计，不含初始化账号，实际可见范围还受平台许可限制。</small>
      </main>
    </div>
    <main v-else class="review">
      <p>重读字段后整批保存。已有连接不改动，不会自动发布模型或授予访问权限。</p>
      <section v-for="b in preview.results" :key="b.binding">
        <h3>{{b.name}} <small>{{b.binding}}</small></h3>
        <details v-for="v in b.views" :key="v.name">
          <summary :class="{bad:v.state!=='READY'}">{{v.name}} · {{v.state==='READY'?v.fields.length+' 个字段':checkLabels[v.state]}} {{v.draft?' · 生成草稿':''}}</summary>
          <div class="line" v-for="f in v.fields" :key="f.key"><code>{{f.key}}</code><span>{{f.name}} · {{f.type}}</span></div>
        </details>
      </section>
    </main>
    <footer>
      <span :class="{bad:selection.length>8||total>40}">已选 {{selection.length}} / 8 个连接 · {{total}} / 40 个视图 · {{drafts}} 个草稿</span>
      <button v-if="preview" :disabled="waiting" @click="preview=undefined;message=''">返回调整</button>
      <button class="primary" :disabled="waiting||!canCheck||!!preview&&!preview.proof" @click="run(!!preview)">{{waiting?'正在校验…':preview?'确认接入':'预检所选连接'}}</button>
    </footer>
  </dialog>
</template>
<style scoped>
.intake{padding:0;border:1px solid var(--border);border-radius:12px;width:min(960px,96vw);max-height:94dvh;color:#193745;background:var(--paper);font-size:14px}
.intake::backdrop{background:rgb(17 40 51 / 34%)}
header,footer,.line,.item{display:flex;align-items:center;gap:10px;justify-content:space-between}
header,footer{padding:15px 22px;flex-wrap:wrap;border-bottom:1px solid var(--border)}
footer{border-top:1px solid var(--border);border-bottom:none}
footer span{margin-right:auto;font-size:13px}
h2,h3{margin:0;font-size:18px}
h4{font-size:14px;margin:20px 0 8px}
small,p,span{font-size:13px;color:#4c6673;line-height:1.65}
.layout{display:grid;grid-template-columns:minmax(230px,32%) minmax(0,1fr)}
aside,main{padding:20px;overflow:auto;overflow-wrap:anywhere;height:min(57dvh,540px)}
aside{border-right:1px solid var(--border);background:#f7fafb}
aside>input{width:100%;margin-bottom:10px}
.item{padding-left:9px;border-radius:6px;gap:0}
.item.active{background:#dceee8;color:#095949}
.item button{flex:1;min-width:0;text-align:left;white-space:normal;border:none;background:transparent;padding:10px}
.item b,.item small{display:block}
.line,details{padding:10px 0;border-top:1px solid var(--border)}
summary{cursor:pointer}
section{margin-top:20px}
section h3{margin-bottom:10px}
.line label{display:flex;align-items:center;gap:6px;font-size:13px}
.bad,[role=alert]{color:#973606}
[role=alert]{margin:10px 20px}
@media(max-width:700px){.layout{grid-template-columns:1fr}aside{height:25dvh}main{height:37dvh}}
</style>

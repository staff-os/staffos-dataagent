<script setup lang="ts">
import { computed, nextTick, onMounted, onBeforeUnmount, ref, watch } from 'vue'
import { api, ApiError } from '../sales'
import type { Asset, Policy, Version } from '../data'
import { columns, editor, label, modelCount, normalized, reconcile, title,
  type Key, type MetricHint, type PolicyDirectory, type Snapshot, type Summary, type Ticket } from './policy'
import GrantFields from './GrantFields.vue'
import PermissionDelta from './PermissionDelta.vue'

const props = defineProps<{ticket?:Ticket}>()
const emit = defineEmits<{reviewed:[]}>()
const directory = ref<PolicyDirectory>()
const state = ref('all')
const term = ref('')
const subject = ref('')
const working = ref(false)
const error = ref('')
const feedback = ref('')
const edit = ref<Policy>()
const original = ref<Asset<Policy>>()
const ticket = ref<Ticket>()
const versions = ref<Version[]>()
const missing = ref<string[]>([])
const history = ref<Snapshot[]>()
const report = ref<Summary>()
const accepted = ref(false)
const dialog = ref<HTMLDialogElement>()
const scroll = ref<HTMLElement>()
const heading = ref<HTMLElement>()
const active = computed(()=>directory.value?.policies.filter(a=>a.body.enabled).length ?? 0)
const rows = computed(()=>{
  const keyword = term.value.trim().toLowerCase()
  return directory.value?.policies.filter(({body,id})=>
    (!subject.value || body.subject===subject.value)
    && (state.value==='all'||body.enabled===(state.value==='enabled'))
    && [id,...body.regions,...body.channels,...body.datasets,...Object.keys(body.modelFields ?? {})]
      .some(value=>value.toLowerCase().includes(keyword)),
  ) ?? []
})
function groupHints(items:MetricHint[]) {
  const groups = new Map<string,{title:string;metrics:string[]}>()
  for (const item of items) {
    const group = groups.get(item.ref) ?? {title:item.model,metrics:[]}
    group.metrics.push(item.metric)
    groups.set(item.ref,group)
  }
  return [...groups.entries()]
}
const problem = computed(()=>{
  const body = edit.value
  if (!body) return ''
  if (!Number.isSafeInteger(body.member) || body.member <= 0) return '请填写有效的 StaffOS 数字编号。'
  if (!body.enabled) return ''
  if (!versions.value) return '暂时无法加载模型版本。可停用已有策略，或关闭后重试。'
  for (const key of Object.keys(columns) as Key[]) {
    if (!body[key].length) return '请至少选择一项'+columns[key]+'。'
    if (body[key].some(value=>!directory.value?.limits[key].includes(value))) return '存在超出当前可分配范围的选项，请联系有完整权限的管理员。'
  }
  if (body.datasets.length && (body.metrics.length!==3 || body.dimensions.length!==2))
    return '开放旧版明细需同时选择全部周报指标和分组。'
  return ''
})

let generation = 0
onBeforeUnmount(()=>{generation++;dialog.value?.close()})
watch(edit,()=>{report.value=undefined;accepted.value=false},{deep:true,flush:'sync'})

function close() {
  if (working.value) return
  reset()
}
function reset() {
  dialog.value?.close()
  edit.value=original.value=report.value=history.value=versions.value=ticket.value=undefined
  missing.value=[]
  accepted.value=false
  error.value=''
}
async function focus() {
  await nextTick()
  if (!dialog.value) return
  if (!dialog.value.open) dialog.value.showModal()
  if (scroll.value) scroll.value.scrollTop=0
  heading.value?.focus({preventScroll:true})
}
async function run(operation:()=>Promise<void>) {
  if (working.value) return
  const attempt=++generation
  working.value=true
  error.value=feedback.value=''
  try {
    await operation()
  } catch (e) {
    if (generation!==attempt) return
    const status = e instanceof ApiError ? e.status : 0
    if (status===401 || status===403) {
      reset()
      directory.value=undefined
    }
    report.value=undefined
    accepted.value=false
    error.value=status===409 ? '策略、申请或预览已变化。请关闭窗口并刷新，再核对当前修订。'
      :status===400 ? '请检查授权对象与范围，不能修改本人或初始化账号。'
      :e instanceof ApiError ? e.message : '请求未完成。请刷新确认当前策略，再决定是否重试。'
    if (edit.value) await focus()
  } finally {
    if (generation===attempt) working.value=false
  }
}
async function list() {
  directory.value=await api<PolicyDirectory>('data?policies=list')
}
async function start(item?:Asset<Policy>, request?:Ticket) {
  reset()
  original.value=item
  ticket.value=request
  edit.value=editor(item,request)
  await focus()
  try {
    versions.value=await api<Version[]>('data?policies=versions')
    missing.value=reconcile(edit.value,versions.value)
  } catch (e) {
    if (!(e instanceof ApiError) || ![409,502,503,429].includes(e.status)) throw e
    versions.value=undefined
  }
}
function openHistory(item:Asset<Policy>) {
  run(async()=>{
    reset()
    const snapshots = await api<Snapshot[]>('data?policies='+encodeURIComponent(item.id))
    original.value=item
    history.value=snapshots
    await focus()
  })
}
function refresh() {
  run(async()=>{
    await list()
    if (props.ticket) await start(directory.value?.policies.find(a=>a.id==='USER-'+props.ticket?.owner),props.ticket)
  })
}
onMounted(refresh)

function submit() {
  if (!edit.value || problem.value || working.value) return
  const summary=report.value
  if (summary && !accepted.value) return
  const payload={
    revision:original.value?.revision ?? 0, policy:normalized(edit.value),
    requestId:ticket.value?.id,requestRevision:ticket.value?.revision,
  }
  run(async()=>{
    if (!summary) {
      report.value=await api<Summary>('data/access?preview=true',payload)
      await focus()
      return
    }
    const applied=await api<Asset<Policy>>('data/access',{...payload,proof:summary.proof})
    const reviewed=!!ticket.value
    reset()
    if (reviewed) { emit('reviewed'); return }
    feedback.value=title(applied.body)+' 已'+(applied.body.enabled?'保存':'停用')+'，当前修订 '+applied.revision
    await list()
  })
}
function revise() {
  report.value=undefined
  accepted.value=false
  focus()
}
</script>

<template>
  <main class="wrap policy-desk" :aria-busy="working">
    <div class="head">
      <div>
        <h1>数据权限</h1>
        <p>初始化账号由部署配置维护。个人策略优先于主组织，停用个人策略会阻止组织授权。</p>
      </div>
      <div class="actions">
        <button :disabled="working" @click="refresh">刷新</button>
        <button v-if="directory" class="primary" :disabled="working" @click="run(()=>start())">新增数据权限</button>
      </div>
    </div>
    <p v-if="error&&!edit" role="alert">{{error}}</p>
    <p v-if="feedback" class="note" role="status">{{feedback}}</p>
    <section v-if="directory" class="sheet">
      <div class="filters">
        <div class="states">
          <button v-for="item in [{key:'all',name:'全部',count:directory.policies.length},{key:'enabled',name:'启用',count:active},{key:'off',name:'停用',count:directory.policies.length-active}]"
            :key="item.key" :aria-pressed="state===item.key" @click="state=item.key">{{item.name}} {{item.count}}</button>
        </div>
        <select v-model="subject" aria-label="筛选授权对象">
          <option value="">全部对象</option><option value="USER">用户</option><option value="ORG">主组织</option>
        </select>
        <input v-model="term" type="search" aria-label="查找策略" placeholder="编号、区域、渠道或模型标识" />
      </div>
      <div class="table" v-if="rows.length">
        <table>
          <thead><tr><th>授权对象</th><th>区域与渠道</th><th>周报指标</th><th>模型版本</th><th>状态</th><th>操作</th></tr></thead>
          <tbody>
            <tr v-for="p of rows" :key="p.id">
              <td><b>{{title(p.body)}}</b><small>修订 {{p.revision}}</small></td>
              <td>{{p.body.regions.join('、') || '—'}}<small>{{p.body.channels.join('、')}}</small></td>
              <td>{{p.body.metrics.map(m=>label('metrics',m)).join('、') || '—'}}</td>
              <td>{{modelCount(p.body)}}</td>
              <td><span class="tag" :class="{on:p.body.enabled}">{{p.body.enabled?'已启用':'已停用'}}</span></td>
              <td><div class="actions">
                <button :disabled="working" @click="run(()=>start(p))">编辑</button>
                <button :disabled="working" @click="openHistory(p)">历史</button>
              </div></td>
            </tr>
          </tbody>
        </table>
      </div>
      <div v-else class="empty">
        <h2>{{directory.policies.length?'没有匹配的策略':'尚未配置扩展授权'}}</h2>
        <p>{{directory.policies.length?'调整筛选条件或清空搜索词。':'先确定区域、渠道和周报范围，再按模型版本选择字段。保存前可核对变化。'}}</p>
      </div>
      <p class="footnote">本页管理数据范围。进入应用、执行查询和导出仍需 StaffOS 对应许可。</p>
    </section>
    <dialog ref="dialog" aria-labelledby="permissions-title" @cancel.prevent="close">
      <div class="form" v-if="edit || history">
        <div class="topline">
          <div>
            <p v-if="original">修订 {{original.revision}} · {{title(original.body)}}</p>
            <p v-else-if="ticket">申请人 · {{ticket.owner}}</p>
            <h2 tabindex="-1" ref="heading" id="permissions-title">{{history?'授权变更历史':report?'核对授权变更':ticket?'审批数据申请':original?'编辑数据权限':'新增数据权限'}}</h2>
          </div>
          <button type="button" :disabled="working" @click="close">关闭</button>
        </div>
        <section class="body" ref="scroll">
          <p v-if="error" role="alert">{{error}}</p>
          <template v-if="history">
            <p>最近 20 次保存。历史按当时的字段标识核对，已停用的版本不会自动恢复。</p>
            <details v-for="(h,i) in history" :key="h.revision" :open="i===0">
              <summary>修订 {{h.revision}}　{{new Date(h.at).toLocaleString('zh-CN',{hour12:false})}} · 操作人 {{h.actor}}</summary>
              <PermissionDelta v-if="h.difference" :difference="h.difference" />
              <p v-else>上一修订不在当前窗口内，无法计算差异。</p>
            </details>
            <p v-if="!history.length">暂无变更记录。</p>
          </template>
          <template v-else-if="edit && report">
            <h3>{{title(edit)}} · {{report.revision?'更新策略':'首次配置'}}</h3>
            <p>{{edit.subject==='USER'?'本次配置会覆盖该用户的主组织策略。停用后不会恢复组织授权。':'仅作用于以此为主组织且没有个人策略的成员。'}}</p>
            <PermissionDelta :difference="report.difference" />
            <section v-if="report.impact.available" class="impact">
              <h3>指标可用范围</h3>
              <p>按当前可见的指标版本、字段和条件估算。未计入平台许可与其他策略。保留 {{ report.impact.kept }} 项。</p>
              <div v-if="report.impact.added.length" class="gain"><b>增加 {{report.impact.added.length}} 项</b><p v-for="[ref,group] of groupHints(report.impact.added)" :key="ref"><b>{{group.title}}</b> {{group.metrics.join('、')}}</p></div>
              <div v-if="report.impact.removed.length" class="loss"><b>移除 {{report.impact.removed.length}} 项</b><p v-for="[ref,group] of groupHints(report.impact.removed)" :key="ref"><b>{{group.title}}</b> {{group.metrics.join('、')}}</p></div>
              <p v-if="!report.impact.removed.length&&!report.impact.added.length">可用指标没有变化。</p>
            </section>
            <p v-else class="note">{{edit.enabled?'当前账号无法核对指标变化，以实际许可为准。':'停用会清空全部选择，后续访问重新校验。停用操作不依赖业务库。'}}</p>
            <p>预览 10 分钟内有效。更改选择、申请或修订后必须重新核对。</p>
          </template>
          <fieldset v-else-if="edit && directory" :disabled="working">
            <div class="identity">
              <label>授权对象<select v-model="edit.subject" :disabled="!!original||!!ticket">
                <option value="USER">用户</option><option value="ORG">主组织</option>
              </select></label>
              <label>StaffOS 编号<input type="number" min="1" step="1" v-model.number="edit.member" :disabled="!!original||!!ticket" /></label>
              <label class="pick"><input type="checkbox" v-model="edit.enabled" :disabled="!!ticket" />启用访问</label>
            </div>
            <p v-if="ticket" class="note">核对授权后，系统将同时批准这份申请。取消或返回不会保存。</p>
            <p v-if="!edit.enabled" class="warning">停用将清空已选范围。个人策略停用后，主组织授权也不再生效。</p>
            <template v-else>
              <p v-if="missing.length" class="warning">已不可分配，保存时将移除 {{missing.join('、')}}</p>
              <GrantFields v-if="versions" v-model="edit" :limits="directory.limits" :versions="versions" />
              <p v-else-if="working" role="status">正在读取模型版本…</p>
            </template>
          </fieldset>
        </section>
        <div class="foot" v-if="edit">
          <template v-if="report">
            <label class="pick"><input type="checkbox" v-model="accepted" :disabled="working" />已核对对象和范围</label>
            <div class="actions">
              <button type="button" :disabled="working" @click="revise">返回修改</button>
              <button class="primary" :disabled="working||!accepted" @click="submit">{{ticket?'批准并保存授权':edit.enabled?'确认保存授权':'确认停用'}}</button>
            </div>
          </template>
          <template v-else>
            <p role="status">{{working?'请稍候…':problem||'预览后才能保存。'}}</p>
            <button type="button" :disabled="working||!!problem" class="primary" @click="submit">预览授权变更</button>
          </template>
        </div>
      </div>
    </dialog>
  </main>
</template>

<style scoped>
.policy-desk {color:var(--text);font-size:14px}
.head,.actions,.filters,.states,.foot,.topline,.identity {display:flex;align-items:center;flex-wrap:wrap;gap:.65rem}
.head,.foot,.topline {justify-content:space-between}
.filters input[type=search] {min-width:min(230px,100%);max-width:340px;margin-left:auto}
input[type=search],input[type=number],select {padding:8px 11px;border-radius:6px;border:1px solid #d5dde3;background:white;box-sizing:border-box}
input:focus-visible,select:focus-visible {box-shadow:0 0 0 3px #16725726;border-color:#157158}
.states {gap:3px;background:#f1f4f6;padding:3px;border-radius:7px}
.states button {background:none;border:0;padding:6px 12px}
.states [aria-pressed=true] {background:white;color:#135c46;box-shadow:0 1px 3px #1526351c;font-weight:600}
.sheet {background:white;border-radius:10px;border:1px solid #dde4ea;padding:20px}
td,th {text-align:left;white-space:normal;overflow-wrap:anywhere}
table {min-width:710px}
td:last-child,th:last-child {width:135px}
small {display:block;color:#657581;font-size:12px;margin-top:.3rem}
.tag {display:inline-block;border-radius:5px;background:#eef1f3;font-size:12px;color:#526470;padding:3px 9px;white-space:nowrap}
.on {color:#126346;background:#e2f5ec}
.footnote {margin:1rem 0 0}
.empty {padding:4rem 1rem;text-align:center}
.empty h2 {margin-bottom:.4rem}
dialog {border:1px solid #dce4e9;border-radius:12px;width:min(820px,94vw);max-width:94vw;max-height:94dvh;padding:0;box-shadow:0 12px 66px #1730432b;color:inherit}
dialog::backdrop {background:#142d4052}
.form {display:grid;grid-template-rows:auto minmax(0,1fr) auto;max-height:92dvh;overflow-wrap:anywhere}
.topline,.foot,.body {padding:16px 22px}
.topline {border-bottom:1px solid #dce4e9}
.foot {border-top:1px solid #dce4e9;gap:.9rem}
.foot p {flex:1 1 270px}
.body {overflow-y:auto;overscroll-behavior:contain}
fieldset {border:0;padding:0;margin:0;min-width:0}
.identity label:not(.pick) {display:grid;gap:.35rem;flex:1;min-width:135px}
.identity input {max-width:100%;width:100%}
.pick {display:flex;align-items:center;gap:.4rem;cursor:pointer}
input[type=checkbox] {flex:none;width:16px;height:16px;accent-color:#176853}
.identity .pick {margin-top:1.75rem}
h2 {font-size:19px}
h2:focus {outline:none}
h3 {margin:0 0 .35rem;font-size:16px}
.note,.warning,.impact {border-radius:7px;background:#eef7f3;color:#185a44;padding:12px 15px;margin:1rem 0}
.warning {color:#8f4d10;background:#fff4e2}
.impact {background:#f3f6f8;color:inherit}
.impact div,.impact p + p {margin-top:.6rem}
.impact b {display:block;margin-bottom:.2rem}
.loss b {color:#983a2d}
.gain b {color:#11654b}
.impact p b {color:#314d60;display:inline;margin-right:8px}
.impact div p {line-height:1.8;color:#253e50}
details {border-bottom:1px solid #dce4e9;padding:.85rem 0}
summary {cursor:pointer;font-weight:600}
button:disabled {opacity:.6}
@media(max-width:640px){
  .sheet,.foot,.topline,.body {padding:12px}
  .filters input[type=search] {max-width:none}
  .states button {padding:5px 8px}
  .identity .pick {margin-top:.15rem;width:100%}
  .foot .actions {width:100%;justify-content:space-between}
  .primary {padding:9px 14px}
}
</style>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { api, ApiError } from '../sales'

type Kind = 'BOARD' | 'STUDY' | 'SUBSCRIPTION'
const names = { BOARD: '看板', STUDY: '分析', SUBSCRIPTION: '报告订阅' }
const paths = { BOARD: 'boards/save', STUDY: 'studies/save', SUBSCRIPTION: 'reports/subscribe' }
interface Change {
  part: string; from: string; oldVersion: number; oldModel: number; to: string | null
  version: number | null; model: number | null; unit: string; changed: boolean
  stopped: boolean; problem: string; fields: string[]; meaning: string | null
}
interface Work {
  kind: Kind; id: string; revision: number; title: string; projects: number
  ready: boolean; stopped: boolean; changes: Change[]
}
interface Page { items: Work[]; next: boolean; page: number; allowed: Kind[] }
interface Reading {
  part: string; original: string | null; value: string | null; delta: string | null; unit: string
  groups: number; batch: string | null; reason: string; start: string | null; end: string | null
}
interface Trial { work: Work; readings: Reading[]; proof?: string; savedRevision?: number }
const emit = defineEmits<{ close: []; revoked: [] }>()
const modal = ref<HTMLDialogElement>()
const data = ref<Page>()
const active = ref<Work>()
const checked = ref(false)
const share = ref(false)
const trial = ref<Trial>()
const loading = ref('')
const alert = ref('')
const note = ref('')
const search = ref('')
const choice = ref<Kind | ''>('')
const matches = computed(() => (data.value?.items ?? []).filter(item =>
  (!choice.value || choice.value === item.kind)
  && [item.title, ...item.changes.map(c => c.from)].join(' ').includes(search.value.trim())))
const current = computed(() => matches.value.find(x => x.id === active.value?.id && x.kind === active.value?.kind))
const ready = computed(() => current.value?.ready && trial.value?.proof && checked.value && (!current.value.projects || share.value))
const view = ref<HTMLElement>()
let serial = 0
onMounted(() => {
  modal.value?.showModal()
  load(0)
})
onBeforeUnmount(() => {
  serial++
  modal.value?.close()
})
function close() {
  if (loading.value !== 'apply') emit('close')
}
function select(work?: Work) {
  serial++
  alert.value = ''
  active.value = work
  checked.value = share.value = false
  trial.value = undefined
  view.value?.scrollTo(0, 0)
}
function error(e: unknown) {
  trial.value = undefined
  if (e instanceof ApiError) {
    if ([401, 403].includes(e.status)) return emit('revoked')
    if (e.status === 409) {
      alert.value = '作品、授权、版本、数据或凭证已变化，请刷新清单后重新试算。'
      return
    }
    alert.value = e.message
    return
  }
  alert.value = '暂未收到操作结果，请刷新清单确认作品修订。'
}
async function load(page: number, message = '') {
  select()
  const id = serial
  loading.value = 'list'
  note.value = message
  data.value = undefined
  search.value = choice.value = ''
  try {
    const result = await api<Page>('metrics?upgrades=true&page=' + page)
    if (id !== serial) return
    data.value = result
    active.value = result.items[0]
  } catch (e) {
    if (id === serial) error(e)
  } finally {
    if (id === serial) loading.value = ''
  }
}
async function submit(action: 'trial' | 'apply') {
  const item = current.value
  if (loading.value || !item?.ready || (action === 'apply' && !ready.value)) return
  const id = ++serial
  loading.value = action
  note.value = alert.value = ''
  const body = { action, id: item.id, revision: item.revision,
    ...(action === 'apply' ? { proof: trial.value?.proof, acknowledgeSharing: share.value } : {}) }
  trial.value = undefined
  checked.value = share.value = false
  try {
    const result = await api<Trial>(paths[item.kind] + '?upgrade=true', body)
    if (id !== serial) return
    if (action === 'apply') {
      await load(data.value!.page, '「' + item.title + '」已保存为修订 ' + result.savedRevision + '。'
        + (item.projects ? '请在项目空间重新提交共享审批。' : ''))
    } else {
      const row = data.value!.items.indexOf(item)
      if (row >= 0) data.value!.items[row] = result.work
      active.value = result.work
      trial.value = result
    }
  } catch (e) {
    if (id === serial) error(e)
  } finally {
    if (id === serial) loading.value = ''
  }
}
function filter() {
  select(matches.value[0])
}
function display(n: string | null) {
  if (n == null) return '—'
  const [whole, decimal] = n.split('.')
  return whole.replace(/\B(?=(\d{3})+(?!\d))/g, ',') + (decimal ? '.' + decimal : '')
}
</script>
<template>
  <dialog ref="modal" aria-label="我的作品升级" @cancel.prevent="close">
    <div class="topline">
      <div><h2>我的作品升级</h2><p>只检查自己可编辑的作品。每次确认一件，其他作品继续使用原版本。</p></div>
      <div class="actions">
        <button :disabled="!!loading" @click="load(data?.page ?? 0)">刷新清单</button>
        <button :disabled="loading==='apply'" @click="close">关闭</button>
      </div>
    </div>
    <p v-if="note" role="status">{{ note }}</p>
    <p v-if="alert" role="alert">{{ alert }}</p>
    <p v-if="loading" aria-live="polite" class="working">{{ loading==='list' ? '正在核对作品和版本…'
      : loading==='trial' ? '按当前权限试算全部组件…' : '正在复算并核对作品修订…' }}</p>
    <div v-if="data && (data.items.length || data.page || data.next)" class="split">
      <aside aria-label="待处理作品">
        <label>本页共 {{ data.items.length }} 件 · {{ data.items.filter(w=>w.stopped).length }} 件取数受阻</label>
        <input type="search" placeholder="搜索作品或指标" aria-label="搜索作品或指标" v-model="search" :disabled="!!loading" @input="filter" />
        <select aria-label="作品类型" v-model="choice" @change="filter" :disabled="!!loading">
          <option value="">全部类型</option><option v-for="k in data.allowed" :value="k" :key="k">{{ names[k] }}</option>
        </select>
        <div class="works">
          <button v-for="item in matches" :key="item.kind+item.id" :disabled="!!loading" @click="select(item)"
            :aria-pressed="current===item" class="work">
            <span>{{ names[item.kind] }} · <span :class="{ warn: item.stopped }">{{ item.stopped ? '取数受阻' : '可选更新' }}</span></span>
            <b>{{ item.title }}</b>
          </button>
          <p v-if="!matches.length">本页没有匹配的作品。</p>
        </div>
        <div v-if="data.next || data.page" class="paging">
          <button @click="load(data.page-1)" :disabled="!data.page || !!loading">上一页</button>
          <span>{{ data.page+1 }}</span>
          <button @click="load(data.page+1)" :disabled="!data.next || !!loading">下一页</button>
        </div>
      </aside>
      <section v-if="current" aria-label="核对变更" ref="view">
        <div class="row">
          <div><h3>{{ current.title }}</h3><p>{{ names[current.kind] }} · 修订 {{ current.revision }} · {{ current.changes.length }} 项</p></div>
          <button v-if="current.ready" :disabled="!!loading" @click="submit('trial')" :class="{ primary: !trial }">
            {{ trial ? '重新试算' : '试算新版' }}
          </button>
        </div>
        <p class="warn" v-if="current.projects">涉及 {{ current.projects }} 个共享或待审项目。升级后，原共享失效，新版须重新提交审批。</p>
        <p v-if="current.kind==='SUBSCRIPTION'">保留原周期、阈值、启停状态和推送时间。旧修订的通知将不再显示。</p>
        <p v-if="!current.ready" class="warn">存在无法自动替换的引用。所有组件都可用后，才能更新整件作品。</p>
        <article v-for="(c, i) in current.changes" :key="i">
          <h4>{{ c.part }}<span v-if="c.stopped" class="warn">原版不可用</span></h4>
          <div class="chain">
            <span>{{ c.from }} v{{ c.oldVersion }} · 模型 v{{ c.oldModel }}</span>
            <b v-if="c.changed">→ {{ c.to }} v{{ c.version }} · 模型 v{{ c.model }}</b>
            <span v-else-if="!c.problem">沿用原版</span>
          </div>
          <p v-if="c.meaning && c.changed">{{ c.meaning }}（{{ c.unit }}）</p>
          <p v-for="mapping in c.fields" :key="mapping">{{ mapping }}</p>
          <p v-if="c.problem" class="warn">{{ c.problem }}</p>
          <template v-if="trial">
            <dl>
              <div><dt>原值</dt><dd>{{ display(trial.readings[i].original) }}</dd></div>
              <div><dt>试算值 · {{ c.unit }}</dt><dd>{{ display(trial.readings[i].value) }}</dd></div>
              <div><dt>差额{{ c.unit==='%' ? ' · 百分点' : '' }}</dt><dd>{{ display(trial.readings[i].delta) }}</dd></div>
            </dl>
            <p class="scope"><template v-if="trial.readings[i].start">{{ trial.readings[i].start }} 至 {{ trial.readings[i].end }}（不含） · </template>
              {{ trial.readings[i].groups }} 组 · {{ trial.readings[i].batch ?? '实时视图' }}</p>
            <p v-if="trial.readings[i].reason">{{ trial.readings[i].reason }}</p>
          </template>
        </article>
        <footer v-if="trial">
          <p>试算有效期 10 分钟。确认时会重新取数并检查授权，空值以「—」表示。</p>
          <label v-if="current.projects"><input type="checkbox" v-model="share" />我会为新版重新提交共享审批</label>
          <label><input type="checkbox" v-model="checked" />已核对全部组件，更新这件作品</label>
          <button :disabled="!!loading || !ready" @click="submit('apply')" class="primary">确认升级</button>
        </footer>
      </section>
    </div>
    <div v-else-if="data" class="nothing">
      <h3>{{ data.allowed.length ? '暂无需要升级的作品' : '当前没有可编辑的作品类型' }}</h3>
      <p v-if="data.allowed.length">已检查{{ data.allowed.map(k=>names[k]).join('、') }}。出现新版本或原口径停止取数时，可在这里核对。</p>
      <p>回收站、他人共享及失去字段权限的作品不会在这里显示。</p>
    </div>
  </dialog>
</template>
<style scoped>
dialog{width:min(970px,calc(100% - 32px));padding:0;max-height:92dvh;color:var(--text);background:var(--paper);border:1px solid var(--border);border-radius:12px;box-shadow:0 16px 65px #13261e24;overscroll-behavior:contain;font-size:14px;line-height:1.6;overflow-wrap:anywhere}
dialog::backdrop{background:#13261e55}
.topline,.row,.paging,.actions,.chain,h4{display:flex;align-items:center;gap:10px;flex-wrap:wrap}
.topline,.row,.paging,h4{justify-content:space-between}
.topline{padding:20px 24px;border-bottom:1px solid var(--border)}
.topline h2,h3{font-size:18px;font-weight:650;margin:0}
p{font-size:13px;margin:5px 0}
[role=alert],.working{padding:10px 24px;margin:0}
.split{display:grid;grid-template-columns:255px minmax(0,1fr);min-height:min(480px,60dvh);max-height:min(73dvh,calc(92dvh - 125px))}
aside{padding:20px 14px;display:flex;flex-direction:column;gap:10px;border-right:1px solid var(--border);min-height:0;min-width:0}
aside input[type=search]{flex:0 0 38px;max-height:40px}
aside input[type=search]:focus-visible{outline:2px solid var(--accent)!important;outline-offset:1px}
dialog p.warn{background:var(--wash);border-inline-start:3px solid #ca854b;padding:7px 12px;margin:6px 0 12px}
aside label,.work span,.paging,.scope{color:var(--muted);font-size:12px}
.works,section{min-height:0;min-width:0;overflow:auto;overscroll-behavior:contain}
.works{flex:1}
.work{display:block;text-align:left;border-color:transparent;background:transparent;margin-bottom:3px;width:100%;padding:10px 12px}
.work b{display:block;font-size:14px;margin-top:4px;font-weight:600}
.work[aria-pressed=true]{background:var(--active);color:var(--accent)}
section{padding:20px 24px 24px}
article{border-top:1px solid var(--border);padding:14px 0}
article:last-of-type{padding-bottom:0}
h4{font-size:14px;margin:0 0 6px}
.chain{color:var(--muted);font-size:13px}
.chain b,dd{color:var(--accent)}
dl{display:grid;grid-template-columns:repeat(3,minmax(0,1fr));background:var(--wash);border-radius:6px;margin:10px 0 6px;padding:10px 16px;gap:12px}
dt{color:var(--muted);font-size:12px}
dd{font-size:17px;font-weight:650;margin:0}
footer{margin-top:14px;border-top:1px solid var(--border);padding-top:10px}
footer label{display:block;margin:8px 0}
footer button{margin-top:6px}
.nothing{padding:46px 20px 52px;text-align:center}
.nothing h3{margin-bottom:10px;font-size:16px}
dialog .warn,dialog [role=alert],h4 span{color:#99431e;font-weight:500;font-size:13px}
:global(.dark) dialog .warn,:global(.dark) dialog [role=alert]{color:#ffbf96}
@media(max-width:740px){
  dialog{width:calc(100% - 18px);max-height:93dvh}
  .split{display:block;max-height:none}
  .topline,aside,section{padding:14px 16px}
  aside{border-bottom:1px solid var(--border);border-right:0;display:grid;grid-template-columns:minmax(0,1fr) 105px;gap:8px}
  aside label,.works,.paging{grid-column:1/-1}
  .works{max-height:140px}
  .work{padding:6px 10px}
  .paging{justify-content:center}
  .chain{gap:3px}
  .chain b{width:100%}
  dl{grid-template-columns:1fr;gap:4px}
  dl div{display:flex;align-items:center;justify-content:space-between;gap:12px}
  dd{font-size:15px}
}
</style>

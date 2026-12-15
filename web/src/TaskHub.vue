<script setup lang="ts">
import Guides from './Guides.vue'
import { computed, ref, watch } from 'vue'
import { api, type Catalog } from './sales'
import type { Asset, Directory } from './data'
import type { Boards, Board } from './boards'
import { executable, key, type Library, type Query } from './metrics'
import { period, states, type RunNode, type Shelf } from './studio/study'

type Ticket = Asset<{
  purpose: string
  state: 'PENDING' | 'APPROVED' | 'CANCELLED' | 'REJECTED'
  changed: string
}>
type Type = 'tasks' | 'works' | 'todo' | 'data'
type Target =
  | 'sources'
  | 'metrics'
  | 'datasets'
  | 'spaces'
  | 'reports'
  | 'operations'
  | 'studio'
  | 'access'
  | 'boards'
  | 'dialog'
const props = defineProps<{ view: Type; info?: Catalog; reviewId?: string }>()
const emit = defineEmits<{
  open: [page: Target, id?: string, kind?: string]
  approve: [request: Ticket]
  study: [query: Query]
}>()
const titles = { tasks: '继续分析', works: '作品', todo: '待办', data: '数据目录' }
const descriptions = {
  tasks: '选择一个步骤，按当前权限重算。',
  works: '查找保存的分析、项目看板和周期报告。',
  todo: '处理数据申请、待复核作品与未完成的分析。',
  data: '按业务名查找指标、口径和数据来源。',
}
const ticketState = { PENDING: '待授权', APPROVED: '已批准', CANCELLED: '已撤销', REJECTED: '已退回' }
const cycles = { WEEK: '周报', MONTH: '月报', DAY: '日报' }
interface Group {
  title: string
  items: Entry[]
}
interface Entry {
  name: string
  detail: string
  page: Target
  id?: string
  kind?: string
  scope?: string
  favorite?: boolean
}
const guideLibrary = ref<Library>()
const paths = ref<Shelf>()
const groups = ref<Group[]>([])
const tickets = ref<Ticket[]>([])
const inbox = ref<Ticket[]>([])
const canSubmit = ref(false)
const search = ref('')
const scope = ref('')
const purpose = ref('')
const busy = ref(false)
const error = ref('')
const usage = ref<{ limit: number; spent: number; pending: number; resets: string }>()
const has = (code: string) => props.info?.actions.includes(code)
const shown = computed(() =>
  groups.value
    .map((g) => ({
      ...g,
      items: g.items.filter(
        (i) =>
          (!scope.value || i.scope === scope.value || (scope.value === '收藏' && i.favorite)) &&
          (i.name + i.detail).toLowerCase().includes(search.value.trim().toLowerCase()),
      ),
    }))
    .filter((g) => g.items.length),
)
let epoch = 0
async function load() {
  const seq = ++epoch
  const view = props.view
  const info = props.info
  const todo = view === 'todo'
  const works = view === 'works'
  groups.value = []
  tickets.value = []
  inbox.value = []
  usage.value = undefined
  error.value = ''
  busy.value = true
  canSubmit.value = false
  const rows: Group[] = []
  function group(title: string, items: Entry[]) {
    if (items.length) rows.push({ title, items })
  }
  try {
    const [mine, review, balance, lib, dir, runs, books, boards, projects, reports] = await Promise.all([
      todo && (!info || has('request:read')) ? api<{ items: Ticket[]; submit: boolean }>('requests') : null,
      todo && info?.manageAccess && has('request:review') ? api<Ticket[]>('requests/inbox') : null,
      todo && has('usage:read') ? api<typeof usage.value>('usage') : null,
      info?.metricsCenter ? api<Library>('metrics') : null,
      info?.dataCenter && (todo || view === 'data') ? api<Directory>('data') : null,
      !works && view !== 'data' && info?.studies && has('task:read') && has('task:run')
        ? api<RunNode[]>('tasks')
        : null,
      (works || view === 'data') && info?.studies ? api<Shelf>('studies') : null,
      works && info?.boards ? api<Boards>('boards') : null,
      (works || todo) && info?.spaces
        ? api<{
            personal: Asset<Board>[]
            shared: Asset<Board>[]
            pending: Asset<Board>[]
            favorites: string[]
          }>('spaces')
        : null,
      (works || todo) && info?.reports
        ? api<{
            subscriptions: Asset<{
              template: { title: string; cycle: keyof typeof cycles }
              enabled: boolean
              hour: number
            }>[]
            notices: { id: string; due: string }[]
          }>('reports')
        : null,
    ])
    if (seq !== epoch) return
    guideLibrary.value = lib ?? undefined
    paths.value = books ?? undefined
    tickets.value = mine?.items ?? []
    canSubmit.value = !!mine?.submit
    inbox.value = review ?? []
    if (props.reviewId) {
      const match = inbox.value.find((t) => t.id === props.reviewId)
      if (match) {
        emit('approve', match)
        return
      }
      error.value = '申请已处理或不可用。'
    }
    usage.value = balance ?? undefined
    const metric = (id: string) => executable(lib).find((m) => key(m) === id)?.spec.name ?? id
    if (runs)
      group(
        todo ? '等待处理' : '最近的步骤',
        runs
          .filter(
            (n) =>
              !todo ||
              (['AVAILABLE', 'WAITING', 'FAILED', 'CHANGED', 'CLARIFY', 'INTERRUPTED'].includes(n.state) &&
                !runs.some((child) => child.parent === n.id)),
          )
          .map((n) => ({
            name:
              metric(n.query.metric) + ' · ' + (Object.values(n.query.filters).join(' / ') || '授权范围合计'),
            detail: [
              states[n.state],
              n.rating ? '反馈 ' + n.rating : '',
              period(n.query),
              n.batch,
              new Date(n.changed).toLocaleString('zh-CN'),
            ]
              .filter(Boolean)
              .join(' · '),
            page: 'studio',
            id: n.id,
            kind: 'resume',
          })),
      )
    if (works && books)
      group(
        '分析路径',
        books.items.map((a) => ({
          name: a.body.title,
          detail: a.body.steps.length + ' 步 · ' + new Date(a.body.changed).toLocaleString('zh-CN'),
          page: 'studio',
          kind: 'saved',
          id: a.id,
          scope: '本人',
        })),
      )
    if (boards) {
      const all = [...boards.boards, ...(projects?.shared ?? [])]
      group(
        '仪表板',
        all
          .filter((a, i) => all.findIndex((b) => b.id === a.id) === i)
          .map((a) => {
            const origin = projects?.shared.some((b) => b.id === a.id)
              ? '项目'
              : boards.editable.includes(a.id)
                ? '本人'
                : '内置'
            const star = projects?.favorites.includes(a.id)
            return {
              name: a.body.title,
              detail:
                (star ? '已收藏 · ' : '') + origin + ' · ' + a.body.tiles.length + ' 个组件 · v' + a.revision,
              page: 'boards',
              id: a.id,
              scope: origin,
              favorite: star,
            }
          }),
      )
    }
    if (reports)
      group(
        todo ? '到期提醒' : '周期报告',
        reports.subscriptions
          .filter((s) => !todo || reports.notices.some((n) => n.id === s.id))
          .map((s) => ({
            name: s.body.template.title,
            detail:
              cycles[s.body.template.cycle] +
              ' · ' +
              s.body.hour +
              ' 时 · ' +
              (s.body.enabled ? '站内提醒' : '已暂停'),
            page: 'reports',
            id: s.id,
            kind: todo ? 'notice' : 'template',
            scope: '本人',
          })),
      )
    if (todo) {
      if (projects)
        group(
          '项目复核',
          projects.pending.map((a) => ({
            name: a.body.title,
            detail: '项目空间 · v' + a.revision,
            page: 'spaces',
          })),
        )
      if (lib?.review)
        group(
          '指标复核',
          lib.drafts
            .filter((a) => a.body.pending)
            .map((a) => ({ name: a.body.draft.name, detail: '在指标中心核对口径', page: 'metrics' })),
        )
      if (dir?.canPublish)
        group(
          '数据模型复核',
          dir.datasets
            .filter((a) => a.body.submittedBy)
            .map((a) => ({
              name: a.body.draft?.name ?? a.id,
              detail: '检查模型版本与字段',
              page: 'datasets',
            })),
        )
    }
    if (view === 'data' && dir) {
      if (lib)
        group(
          '可用指标',
          lib.current.map((m) => ({
            name: m.spec.name + ' · v' + m.version,
            detail: [
              m.spec.meaning,
              m.spec.unit,
              dir.modelDefinitions[m.spec.dataset + '@' + m.spec.version]?.name,
              ...m.spec.aliases,
            ].join(' · '),
            page: info?.studies ? 'studio' : 'metrics',
            kind: 'metric',
            id: info?.studies ? key(m) : m.spec.dataset,
          })),
        )
      group(
        '已授权模型',
        Object.entries(dir.modelDefinitions).map(([id, d]) => ({
          name: d.name,
          detail: id + ' · ' + d.fields.map((f) => f.name).join('、'),
          page: info?.metricsCenter ? 'metrics' : 'datasets',
          id: id.split('@')[0],
        })),
      )
    }
    groups.value = rows
  } catch (e) {
    if (seq === epoch) error.value = e instanceof Error ? e.message : '加载失败'
  } finally {
    if (seq === epoch) busy.value = false
  }
}
async function change(ticket?: Ticket, reject = false) {
  if (busy.value) return
  busy.value = true
  try {
    await api(
      reject ? 'requests/reject' : 'requests',
      ticket ? { id: ticket.id, revision: ticket.revision } : { purpose: purpose.value.trim(), revision: 0 },
    )
    purpose.value = ''
    await load()
  } catch (e) {
    error.value = e instanceof Error ? e.message : '申请处理失败'
    busy.value = false
  }
}
watch(
  () => props.view,
  () => {
    search.value = scope.value = ''
    load()
  },
  { immediate: true },
)
</script>
<template>
  <main class="center wrap hub" :aria-busy="busy">
    <div class="head">
      <div>
        <h1>{{ titles[view] }}</h1>
        <p>{{ descriptions[view] }}</p>
      </div>
      <div class="controls">
        <button v-if="view === 'data' && info?.manageData" @click="emit('open', 'sources')">接入数据</button>
        <button v-if="view === 'works' && info?.spaces" @click="emit('open', 'spaces')">项目协作</button>
        <button v-if="info" :disabled="busy" @click="load">刷新列表</button>
        <button v-else @click="$emit('open', 'studio')">重新检查权限</button>
      </div>
    </div>
    <p v-if="error" role="alert">{{ error }}</p>
    <div class="controls" v-if="view !== 'todo'">
      <input type="search" v-model="search" :placeholder="'搜索' + titles[view]" />
      <select v-if="view === 'works'" v-model="scope" aria-label="作品范围">
        <option value="">全部作品</option>
        <option>本人</option>
        <option>项目</option>
        <option>收藏</option>
      </select>
    </div>
    <section class="sheet" v-if="canSubmit || tickets.length">
      <h2>申请数据</h2>
      <p v-if="canSubmit">说明业务用途即可。请勿填写敏感信息或账号凭据。</p>
      <form v-if="canSubmit" @submit.prevent="change()" class="controls">
        <input
          v-model="purpose"
          required
          maxlength="64"
          aria-label="申请用途"
          placeholder="例如，核对每周渠道退款"
        />
        <button class="primary" :disabled="busy || !purpose.trim()">提交申请</button>
      </form>
      <div v-for="t in tickets" :key="t.id" class="row">
        <span>{{ t.body.purpose }} · {{ ticketState[t.body.state] }}</span>
        <button v-if="canSubmit && t.body.state === 'PENDING'" :disabled="busy" @click="change(t)">
          撤销申请
        </button>
        <button v-if="t.body.state === 'APPROVED'" @click="emit('open', 'studio')">重新检查并继续</button>
      </div>
    </section>
    <section v-if="inbox.length" class="sheet">
      <h2>待复核的数据申请</h2>
      <div v-for="t in inbox" :key="t.id" class="row">
        <span>成员 {{ t.owner }} · {{ t.body.purpose }}</span>
        <button v-if="has('request:reject')" :disabled="busy" @click="change(t, true)">退回</button>
        <button class="primary" @click="emit('approve', t)">核对并授权</button>
      </div>
    </section>
    <Guides
      v-if="info && (view === 'todo' || view === 'data') && info.metricsCenter && has('guide:read')"
      :key="view"
      :info="info"
      :library="guideLibrary"
      :shelf="paths"
      :review="view === 'todo'"
      @open="emit('study', $event)"
    />
    <section class="sheet" v-for="g in shown" :key="g.title">
      <h2>
        {{ g.title }} <small>{{ g.items.length }}</small>
      </h2>
      <button
        class="entry"
        v-for="(item, i) in g.items"
        :key="i"
        @click="emit('open', item.page, item.id, item.kind)"
      >
        <span
          >{{ item.name }}<small>{{ item.detail }}</small></span
        ><span aria-hidden="true">→</span>
      </button>
    </section>
    <p v-if="!busy && !error && !shown.length && !inbox.length" class="empty">
      {{ view === 'todo' ? '当前没有其他待办' : '没有匹配的记录。' }}
    </p>
    <section v-if="usage" class="sheet">
      <h2>本月模型用量</h2>
      <p>
        剩余 {{ Math.max(0, usage.limit - usage.spent - usage.pending).toLocaleString() }} /
        {{ usage.limit.toLocaleString() }} Token · 已用 {{ usage.spent }} · 预留及待核对 {{ usage.pending }} ·
        {{ usage.resets }} 重置
      </p>
    </section>
  </main>
</template>
<style scoped>
.hub section {
  margin: 16px 0;
  padding: 18px 22px;
}
.hub h2 {
  margin-bottom: 10px;
}
.hub form {
  margin: 12px 0;
}
.hub form input {
  flex: 1;
  min-width: 130px;
}
.hub .row,
.entry {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  border: 0;
  border-top: 1px solid var(--border);
  padding: 14px 0;
  width: 100%;
  background: transparent;
  text-align: left;
  font-size: 14px;
  white-space: normal;
}
.hub .row span,
.entry span:first-child {
  flex: 1;
  overflow-wrap: anywhere;
}
.entry small {
  display: block;
  margin-top: 6px;
  font-size: 13px;
  font-weight: 400;
}
.hub small {
  color: var(--muted);
}
.hub .entry:hover {
  background: var(--wash);
  color: var(--accent);
}
</style>

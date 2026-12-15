<script setup lang="ts">
import { computed, defineAsyncComponent, ref, onBeforeUnmount } from 'vue'
import {
  ApiError,
  bridge,
  catalog,
  notifyPortal,
  type Catalog,
  change,
  money,
  query,
  rate,
  value,
  type Analysis,
  type Plan,
} from './sales'
const Hub = defineAsyncComponent(() => import('./TaskHub.vue'))
const selectedId = ref('')
const kind = ref('')
const cycle = ref('')
const requesting = ref(false)
const ticket = ref<{ id: string; owner: number; revision: number }>()
function openItem(page: keyof typeof sections, id = '', type = '') {
  if (!info.value || (page === 'studio' && !id)) {
    requesting.value = false
    info.value = data.value = undefined
    init()
    return
  }
  if (page === 'boards' && id) return showBoard(id)
  if (page === 'metrics' && id) return relatedMetrics(id)
  navigate(page)
  selectedId.value = id
  kind.value = type
}
function review(item: { id: string; owner: number; revision: number }) {
  navigate('access')
  ticket.value = item
}
const Operations = defineAsyncComponent(() => import('./Operations.vue'))
const Reports = defineAsyncComponent(() => import('./Reports.vue'))
const Spaces = defineAsyncComponent(() => import('./Spaces.vue'))
import type { Query, Result } from './metrics'
const Studio = defineAsyncComponent(() => import('./studio/AnalysisStudio.vue'))
const seed = ref<Pick<Result, 'batch' | 'query'>>()
const origin = ref<string>()
const expectedBatch = ref<string | null>()
function askFromResult(r: Result, parent?: string) {
  navigate('dialog')
  origin.value = parent
  seed.value = { batch: r.batch, query: r.query }
}
const incoming = ref<Query>()
function report(query: Query, schedule = '', batch?: string | null, parent?: string) {
  navigate('reports')
  cycle.value = schedule
  expectedBatch.value = batch
  origin.value = parent
  incoming.value = query
}
function study(query: Query, batch?: string | null, parent?: string) {
  navigate('studio')
  expectedBatch.value = batch
  if (parent) {
    kind.value = 'resume'
    selectedId.value = parent
  }
  incoming.value = query
}
const sourceDataset = ref('')
function relatedMetrics(id: string) {
  navigate('metrics')
  sourceDataset.value = id
}
const boardId = ref('')
function showBoard(id: string) {
  navigate('boards')
  boardId.value = id
}
const Boards = defineAsyncComponent(() => import('./Boards.vue'))
const Dialog = defineAsyncComponent(() => import('./Dialog.vue'))
const Metrics = defineAsyncComponent(() => import('./Metrics.vue'))
const DataCenter = defineAsyncComponent(() => import('./DataCenter.vue'))
const ComparisonChart = defineAsyncComponent(() => import('./ComparisonChart.vue'))

const info = ref<Catalog>()
const initial = computed<Plan>(() => ({
  metric: info.value?.metrics[0].code ?? 'NET',
  groupBy: info.value?.dimensions[0] ?? 'REGION',
  region: null,
  channel: null,
}))
const embedded = ref(false)
function portal(event: MessageEvent) {
  if (
    window.parent === window ||
    event.source !== window.parent ||
    event.origin !== location.origin ||
    event.data?.channel !== bridge
  )
    return
  const { type, payload } = event.data
  if (type === 'PORTAL_INIT' && payload?.productKey === 'analytics')
    embedded.value = payload.hideChrome === true
  else if (type !== 'THEME_CHANGE') return
  document.documentElement.classList.toggle('dark', payload?.theme === 'dark')
}
window.addEventListener('message', portal)
onBeforeUnmount(() => window.removeEventListener('message', portal))
notifyPortal('ROUTE_SYNC', { path: '/', title: '销售周报' })
const section = ref('sales')
const sections = {
  studio: '深度分析',
  tasks: '继续分析',
  works: '作品',
  data: '数据',
  todo: '待办',
  sales: '销售周报',
  dialog: '智能问数',
  boards: '仪表板',
  reports: '智能报告',
  spaces: '项目空间',
  sources: '数据连接',
  datasets: '数据模型',
  metrics: '指标中心',
  access: '数据权限',
  operations: '运行管理',
}
const visible = computed(() => ({
  studio: info.value?.studies,
  tasks:
    info.value?.studies &&
    info.value.actions.includes('task:read') &&
    info.value.actions.includes('task:run'),
  works: info.value?.studies || info.value?.boards || info.value?.reports,
  todo:
    info.value?.actions.includes('request:read') ||
    info.value?.spaces ||
    info.value?.reports ||
    info.value?.manageAccess ||
    info.value?.studies,
  data: info.value?.dataCenter,
  sales: true,
  dialog: info.value?.dialog,
  boards: info.value?.boards,
  reports: info.value?.reports,
  spaces: info.value?.spaces,
  metrics: info.value?.metricsCenter,
  datasets: info.value?.dataCenter,
  sources: info.value?.manageData,
  access: info.value?.manageAccess,
  operations: info.value?.operations,
}))
type Page = keyof typeof sections
const shortcuts = ['sources', 'operations'] as const
const pinKey = 'analytics.shortcuts'
function readPins(): Page[] {
  try {
    const saved = localStorage.getItem(pinKey)?.split(',')
    return shortcuts.filter((key) => saved?.includes(key))
  } catch {
    return []
  }
}
const pins = ref(readPins())
const ordered = computed(() => {
  const keys = Object.keys(sections) as Page[]
  const active = pins.value.filter((key) => visible.value[key])
  return [...active, ...keys.filter((key) => !active.includes(key))]
})
function togglePin(key: Page) {
  pins.value = pins.value.includes(key) ? pins.value.filter((p) => p !== key) : [key, ...pins.value]
  try {
    localStorage.setItem(pinKey, pins.value.join(','))
  } catch {
    // 浏览器禁用本地存储时，仅在当前页面调整快捷入口。
  }
}
function navigate(key: keyof typeof sections) {
  selectedId.value = kind.value = cycle.value = ''
  origin.value = expectedBatch.value = undefined
  ticket.value = undefined
  modelStart.value = undefined
  sourceDataset.value = ''
  boardId.value = ''
  seed.value = undefined
  incoming.value = undefined
  section.value = key
  if (key === 'sales') load({}, undefined, 'reset')
  notifyPortal('ROUTE_SYNC', { path: '/' + key, title: sections[key] })
}
const modelStart = ref<import('./data').ModelStart>()
function createModel(input: import('./data').ModelStart) {
  navigate('datasets')
  modelStart.value = input
}
const data = ref<Analysis>()
const plan = computed(() => data.value?.plan ?? initial.value)
const total = computed(() => data.value?.total)
const metric = computed(() => plan.value.metric)
const dimension = computed(() => (plan.value.groupBy === 'REGION' ? '区域' : '渠道'))
const impact = computed(
  () => data.value?.rows.slice().sort((a, b) => Math.abs(b.delta) - Math.abs(a.delta))[0],
)
const pending = ref(false)
const error = ref('')
const question = ref('')
const lastQuestion = ref('')
const history = ref<Plan[]>([])
const selected = computed(() => info.value?.metrics.find((m) => m.code === metric.value))
const canDrill = computed(() => info.value?.canQuery && info.value.dimensions.length > 1)
const options = computed(() => {
  if (!info.value) return []
  const { metrics, dimensions, channels } = info.value
  const group = (i: number) => (dimensions[i] === 'CHANNEL' ? '渠道' : '区域')
  return [
    '上周' + metrics[0].name + '按' + group(0) + '拆分',
    ...(channels.length ? ['只看' + channels[0]] : []),
    ...(metrics.length > 1 ? [metrics.at(-1)!.name + '按' + group(dimensions.length - 1) + '拆分'] : []),
  ]
})
const range = computed(() => {
  if (!data.value) return ''
  const end = new Date(data.value.snapshot.endExclusive)
  end.setUTCDate(end.getUTCDate() - 1)
  return (
    data.value.snapshot.currentStart.replaceAll('-', '.') +
    ' — ' +
    end.toISOString().slice(5, 10).replace('-', '.')
  )
})
async function load(update: Partial<Plan> = {}, text?: string, action: 'push' | 'undo' | 'reset' = 'push') {
  if (pending.value) return
  pending.value = true
  error.value = ''
  try {
    if (action === 'reset') {
      data.value = undefined
      lastQuestion.value = ''
    }
    if (!info.value?.snapshot || action === 'reset') info.value = await catalog()
    const next = await query(
      info.value,
      action === 'reset' ? initial.value : { ...plan.value, ...update },
      text,
    )
    if (next.total && info.value.metrics.some((m) => next.total?.current[m.code] == null))
      throw new ApiError(409)
    if (action === 'reset') history.value = []
    else if (action === 'undo') history.value.pop()
    else if (data.value && JSON.stringify(next.plan) !== JSON.stringify(plan.value)) {
      history.value = [...history.value.slice(-19), plan.value]
    }
    data.value = next
    lastQuestion.value = text ?? ''
    question.value = ''
  } catch (e) {
    if (!(e instanceof ApiError) || ![400, 502].includes(e.status)) {
      info.value = undefined
      data.value = undefined
      history.value = []
      lastQuestion.value = ''
      question.value = ''
    }
    if (e instanceof ApiError && [409, 503].includes(e.status)) {
      try {
        info.value = await catalog(true)
      } catch {
        info.value = undefined
      }
    }
    error.value =
      e instanceof Error && !(e instanceof TypeError || e instanceof DOMException)
        ? e.message
        : '暂时无法连接分析服务，请稍后重试。'
  } finally {
    pending.value = false
  }
}
function drill(label: string) {
  if (!canDrill.value) return
  if (plan.value.groupBy === 'REGION') load({ region: label, groupBy: 'CHANNEL' })
  else load({ channel: label, groupBy: 'REGION' })
}
function filter(event: Event, key: 'channel' | 'region') {
  const el = event.target as HTMLSelectElement
  const selected = el.value || null
  el.value = plan.value[key] ?? ''
  load({ [key]: selected })
}
function expire() {
  requesting.value = false
  ticket.value = undefined
  origin.value = expectedBatch.value = undefined
  seed.value = undefined
  incoming.value = undefined
  section.value = 'sales'
  info.value = data.value = undefined
  lastQuestion.value = question.value = ''
  history.value = []
  error.value = new ApiError(401).message
}
window.addEventListener('analytics-expired', expire)
onBeforeUnmount(() => window.removeEventListener('analytics-expired', expire))
async function init() {
  try {
    info.value = await catalog(true)
    const linked = new URLSearchParams(location.hash.slice(1))
    const board = linked.get('board')
    const task = linked.get('task')
    const notice = linked.get('notice')
    const reviewId = linked.get('review')
    if (reviewId && info.value.manageAccess && info.value.actions.includes('request:review'))
      openItem('todo', reviewId, 'review')
    else if (board && info.value.boards) showBoard(board)
    else if (notice && info.value.reports) openItem('reports', notice, 'notice')
    else if (task && visible.value.tasks) openItem('studio', task, 'resume')
    else if (info.value.studies) navigate('studio')
    else if (info.value.dialog) navigate('dialog')
    else if (info.value.boards) navigate('boards')
    else {
      section.value = 'sales'
      await load()
    }
  } catch (e) {
    if (e instanceof ApiError && e.status === 403) requesting.value = true
    else await load()
  }
}
init()
</script>

<template>
  <header v-if="!embedded">
    <div class="wrap top">
      <div class="logo" aria-hidden="true"><i></i><i></i><i></i></div>
      <b>StaffOS</b><span class="product">DataAgent</span
      ><small v-if="info">{{ info.source === 'demo' ? '本地演示 · 模拟数据' : 'StaffOS · 已认证' }}</small>
    </div>
  </header>
  <div class="workspace" :class="{ framed: embedded }">
    <nav
      v-if="
        info &&
        (info.dataCenter ||
          info.dialog ||
          info.boards ||
          info.reports ||
          info.spaces ||
          info.metricsCenter ||
          visible.todo ||
          info.operations)
      "
      class="side"
      aria-label="分析工作台"
    >
      <div><b>DataAgent</b><span>分析工作台</span></div>
      <template v-for="key in ordered" :key="key">
        <span class="nav-heading" v-if="key === 'studio'">分析</span>
        <span class="nav-heading" v-if="key === 'sales'">常用工具</span>
        <span
          class="nav-heading"
          v-if="
            key ===
            (['sources', 'datasets', 'metrics', 'access', 'operations'] as Page[]).find(
              (p) => visible[p] && !pins.includes(p),
            )
          "
          >数据与运行</span
        >
        <span class="nav-row" v-if="visible[key]">
          <button :aria-current="section === key ? 'page' : undefined" @click="navigate(key)">
            <svg viewBox="0 0 24 24" aria-hidden="true" fill="none" stroke="currentColor" stroke-width="1.6">
              <path v-if="key === 'tasks'" d="M4 7a9 9 0 1 1-1 8M4 2v6h6m2-1v5l4 2" />
              <path v-if="key === 'works'" d="M3 5h7l2 3h9v12H3zM7 12h10m-10 4h6" />
              <path
                v-if="key === 'data'"
                d="M3 6a9 3 0 1 0 18 0a9 3 0 1 0-18 0v12a9 3 0 0 0 18 0V6M3 12a9 3 0 0 0 18 0"
              />
              <path v-if="key === 'todo'" d="M9 5H4v16h16V5h-5M9 3h6v4H9zM8 14l3 3 5-6" />
              <path v-if="key === 'studio'" d="M3 16l6-7 4 4 7-9M14 4h6v6M3 21h18" />
              <path v-if="key === 'sales'" d="M4 4v16h16M8 16v-5m5 5V5m5 11V8" />
              <path v-if="key === 'datasets'" d="M3 4h18v16H3zM3 9h18M3 14h18M10 9v11" />
              <g v-if="key === 'sources'">
                <ellipse cx="12" cy="6" rx="8" ry="3" />
                <path d="M4 6v12a8 3 0 0 0 16 0V6M4 12a8 3 0 0 0 16 0" />
              </g>
              <path v-if="key === 'operations'" d="M3 12h4l3-8 4 16 3-8h4M4 20h3M17 4h3" />
              <path v-if="key === 'reports'" d="M5 3h10l4 4v14H5zM8 10h8M8 14h8M8 18h5" />
              <path v-if="key === 'spaces'" d="M3 5h7l3 3h8v12H3zM3 11h18" />
              <path v-if="key === 'boards'" d="M3 4h8v8H3zM14 4h7v5h-7zM3 15h8v5H3zM14 12h7v8h-7z" />
              <path v-if="key === 'dialog'" d="M3 4h18v13H10l-5 4v-4H3zM7 9h10M7 13h6" />
              <path v-if="key === 'metrics'" d="M4 5h16M6 12h12M8 19h8M9 2v6M15 9v6M11 16v6" />
              <path v-if="key === 'access'" d="M12 2l8 3v7q0 6-8 10-8-4-8-10V5zM8 12l3 3 5-6" /></svg
            >{{ sections[key] }}
          </button>
          <button
            v-if="key === 'sources' || key === 'operations'"
            class="pin"
            :aria-pressed="pins.includes(key)"
            :aria-label="(pins.includes(key) ? '取消置顶' : '置顶') + sections[key]"
            :title="pins.includes(key) ? '取消置顶' : '置顶'"
            @click="togglePin(key)"
          >
            {{ pins.includes(key) ? '★' : '☆' }}
          </button>
        </span>
      </template>
    </nav>
    <Hub v-if="requesting" view="todo" @open="openItem" />
    <Hub
      v-else-if="
        info && (section === 'works' || section === 'todo' || section === 'data' || section === 'tasks')
      "
      :review-id="kind === 'review' ? selectedId : undefined"
      :view="section"
      :info="info"
      @open="openItem"
      @approve="review"
      @study="study"
    />
    <Studio
      :expected-batch="expectedBatch"
      :resume="kind === 'resume' ? selectedId : undefined"
      :saved="kind === 'saved' ? selectedId : undefined"
      :metric-key="kind === 'metric' ? selectedId : undefined"
      @go="navigate"
      v-else-if="section === 'studio' && info?.studies"
      :info="info"
      :initial="incoming"
      @ask="askFromResult"
      @board="showBoard"
      @report="report"
    />
    <Operations v-else-if="section === 'operations' && info?.operations" />
    <Reports
      :expected-batch="expectedBatch"
      :origin="origin"
      :cycle="cycle"
      :selected-id="selectedId"
      :notice="kind === 'notice'"
      :initial="incoming"
      :studies="!!info?.studies"
      @study="study"
      v-else-if="section === 'reports' && info?.reports"
    />
    <Spaces v-else-if="section === 'spaces' && info?.spaces" @open="showBoard" />
    <Boards
      @study="study"
      @report="report"
      :initial="boardId"
      v-else-if="section === 'boards' && info?.boards"
      :catalog="info"
    />
    <Dialog
      :channels="info?.channels ?? []"
      :seed="seed"
      :origin="origin"
      :studies="!!info?.studies"
      @study="study"
      v-else-if="section === 'dialog' && info?.dialog"
    />
    <Metrics
      :dataset="sourceDataset"
      :studies="!!info?.studies"
      @study="study"
      :jobs="!!info?.jobs"
      :suggest="!!info?.actions.includes('metric:suggest') && info?.planner === 'llm'"
      v-else-if="section === 'metrics' && info?.metricsCenter"
    />
    <DataCenter
      :ticket="ticket"
      @reviewed="navigate('todo')"
      :metrics="!!info?.metricsCenter"
      :model-start="modelStart"
      @metrics="relatedMetrics"
      @create-model="createModel"
      v-else-if="section !== 'sales' && info?.dataCenter"
      :key="section"
      :section="section"
    />
    <main v-else class="wrap" :aria-busy="pending">
      <div class="head">
        <div>
          <h1>
            销售周报
            <small v-if="info?.snapshot?.batch.startsWith('acceptance-')" class="sample">验收样本</small>
          </h1>
          <p>{{ range }} <span v-if="range"> · 与前一自然周对比</span></p>
        </div>
        <div class="controls" v-if="info?.snapshot">
          <select
            v-if="info.regions.length"
            aria-label="区域"
            :disabled="pending"
            :value="plan.region ?? ''"
            @change="filter($event, 'region')"
          >
            <option value="">全部区域</option>
            <option v-for="r in info.regions" :key="r">{{ r }}</option>
          </select>
          <select
            v-if="info.channels.length"
            aria-label="渠道"
            :disabled="pending"
            :value="plan.channel ?? ''"
            @change="filter($event, 'channel')"
          >
            <option value="">全部渠道</option>
            <option v-for="c in info.channels" :key="c">{{ c }}</option>
          </select>
          <button
            :disabled="pending || !history.length"
            @click="load(history[history.length - 1], undefined, 'undo')"
          >
            撤销
          </button>
          <button :disabled="pending" @click="load(initial, undefined, 'reset')">重置</button>
        </div>
      </div>
      <form
        v-if="info?.canAsk && info?.snapshot"
        @submit.prevent="question.trim() && load({}, question.trim())"
      >
        <div class="input">
          <svg width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
            <circle cx="10" cy="10" r="7" />
            <path d="m15 15 6 6" />
          </svg>
          <input
            aria-label="问数"
            v-model="question"
            :disabled="pending"
            maxlength="120"
            :placeholder="options[0]"
          />
          <button class="primary" :disabled="pending || !question.trim()">
            {{ pending ? '查询中' : '问数 ↵' }}
          </button>
        </div>
        <div class="examples">
          {{ info.planner === 'llm' ? '大模型问数 · 请勿输入敏感信息' : '规则问数 · 试试' }}
          <button type="button" v-for="q in options" :key="q" :disabled="pending" @click="load({}, q)">
            {{ q }}
          </button>
        </div>
      </form>
      <p role="alert" v-if="error">
        {{ error }}{{ data ? ' 下方保留上次结果。' : '' }}
        <button v-if="!info?.snapshot" @click="load()">重新加载</button>
      </p>
      <p v-if="lastQuestion" class="last">已应用问法「{{ lastQuestion }}」</p>
      <template v-if="data && total && info && selected">
        <div class="stats">
          <button
            v-for="{ code: k, name } in info.metrics"
            :key="k"
            class="card stat"
            :aria-pressed="metric === k"
            :disabled="pending || !info.canQuery"
            @click="load({ metric: k })"
          >
            <span>{{ name }}</span
            ><strong>{{ money(value(total.current, k)) }} <em>万元</em></strong>
            <span class="sub"
              >前一周 {{ money(value(total.previous, k)) }}
              <b :class="{ down: value(total.current, k) < value(total.previous, k) }">{{
                rate(value(total.current, k), value(total.previous, k))
              }}</b>
            </span>
          </button>
        </div>
        <div class="split">
          <section class="card">
            <div class="line">
              <h2>{{ selected.name }}对比</h2>
              <div class="tabs" v-if="canDrill">
                <button
                  v-for="g in info.dimensions"
                  :key="g"
                  :aria-pressed="plan.groupBy === g"
                  :disabled="pending"
                  @click="load({ groupBy: g })"
                >
                  {{ g === 'REGION' ? '区域' : '渠道' }}
                </button>
              </div>
            </div>
            <p class="legend"><i></i>上周<i></i>前一周<span>单位 · 万元</span></p>
            <ComparisonChart :data="data" @drill="drill" />
          </section>
          <section class="card explanation" aria-live="polite">
            <h2>变化解读</h2>
            <strong>{{ change(total.delta) }}</strong>
            <div>
              上周{{ selected.name }}为 {{ money(value(total.current, metric)) }} 万元，前一周为
              {{ money(value(total.previous, metric)) }} 万元。
            </div>
            <div v-if="impact && data.rows.length > 1">
              {{ dimension }}中，{{ impact.label }}的金额变动最大，较前一周{{ change(impact.delta) }}。
            </div>
            <p>计算口径 · v{{ selected.version }}<br />{{ selected.formula }}</p>
          </section>
        </div>
        <section class="card detail">
          <div class="line">
            <h2>{{ dimension }}明细</h2>
            <p>{{ canDrill ? '点击名称下钻 · ' : '' }}单位为万元</p>
          </div>
          <div class="table">
            <table>
              <thead>
                <tr>
                  <th>{{ dimension }}</th>
                  <th>前一周</th>
                  <th>上周</th>
                  <th>差额</th>
                  <th>环比</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="(r, i) in [...data.rows, total]" :key="r.label">
                  <td>
                    <button
                      v-if="canDrill && i < data.rows.length"
                      :disabled="pending"
                      @click="drill(r.label)"
                    >
                      {{ r.label }} ↗</button
                    ><template v-else>{{ r.label }}</template>
                  </td>
                  <td>{{ money(value(r.previous, metric)) }}</td>
                  <td>{{ money(value(r.current, metric)) }}</td>
                  <td>{{ r.delta > 0 ? '+' : '' }}{{ money(r.delta) }}</td>
                  <td>{{ rate(value(r.current, metric), value(r.previous, metric)) }}</td>
                </tr>
              </tbody>
            </table>
          </div>
        </section>
        <details class="dictionary card">
          <summary>指标口径与别名</summary>
          <div v-for="m in info.metrics" :key="m.code">
            <b>{{ m.name }} · v{{ m.version }}</b>
            <span>{{ m.formula }}</span>
            <p>也可问「{{ m.aliases.join('」「') }}」</p>
          </div>
        </details>
        <p class="foot">
          {{ info.source === 'demo' ? '模拟账本' : 'PostgreSQL 只读视图' }} · {{ info.topic }} · 批次
          {{ data.snapshot.batch
          }}<br />按入账日统计成功流水，退款计入退款发生周。前一周金额非正时不计算环比。
        </p>
      </template>
      <section v-else-if="data" class="card empty">
        当前条件下没有流水。<button @click="load(initial, undefined, 'reset')">清空筛选</button>
      </section>
      <p v-else-if="pending">正在加载销售数据…</p>
    </main>
  </div>
</template>
